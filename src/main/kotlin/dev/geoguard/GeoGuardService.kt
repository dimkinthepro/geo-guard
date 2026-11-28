package dev.geoguard

import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@Service(Service.Level.APP)
class GeoGuardService : Disposable {

    private val log = GeoGuardLogger(GeoGuardService::class.java)
    private val settings: GeoGuardSettings get() = GeoGuardSettings.getInstance()

    val checker: GeoChecker by lazy { GeoChecker(settings) }
    private val blockingProxy = lazy { BlockingProxyServer() }
    private val forwardProxy = lazy { ForwardProxyServer(this) }

    @Volatile private var watchdog: ScheduledFuture<*>? = null
    @Volatile private var lastNotificationAt = 0L

    /**
     * Ставит наш ProxySelector поверх текущего. Вызывается при старте и затем раз в 5 секунд:
     * IDE может переустановить свой селектор (например, при смене настроек прокси),
     * тогда мы снова оборачиваем его.
     */
    @Synchronized
    fun ensureInstalled() {
        val current = ProxySelector.getDefault()
        if (current !is GeoGuardProxySelector) {
            ProxySelector.setDefault(GeoGuardProxySelector(current ?: DirectSelector, this))
            log.info("[GeoGuard] перехватчик установлен поверх ${current?.javaClass?.name}")
        }
        if (watchdog == null) {
            watchdog = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
                { runCatching { ensureInstalled() }.onFailure { log.warn("[GeoGuard] watchdog", it) } },
                5, 5, TimeUnit.SECONDS,
            )
        }
    }

    fun isWatched(host: String): Boolean {
        if (host in GeoChecker.PROBE_HOSTS) return false
        return settings.domainList().any { host == it || host.endsWith(".$it") }
    }

    fun isBlockingProxyAddress(sa: SocketAddress): Boolean =
        blockingProxy.isInitialized() && blockingProxy.value.address == sa

    /** Порт локального прокси для внешних процессов; прокси запускается при первом обращении. */
    fun forwardProxyPort(): Int = forwardProxy.value.port

    /** Прокси, через который IDE сама отправила бы запрос на [uri]. */
    fun upstreamProxyFor(uri: URI): Proxy = baseSelector().select(uri).firstOrNull() ?: Proxy.NO_PROXY

    /** Вызывается синхронно из ProxySelector.select — запрос стоит, пока идёт проверка. */
    fun decide(uri: URI, host: String, original: List<Proxy>): List<Proxy> {
        val decision = evaluate(uri, host, original.first(), "плагин: ${callerPluginName()}")
        return if (decision.allowed) original else listOf(blockingProxy.value.proxyFor(uri.scheme))
    }

    /** Проверяет внешний IP для выхода [exitProxy] и пишет в лог решение по запросу вместе с IP и страной. */
    fun evaluate(uri: URI, host: String, exitProxy: Proxy, caller: String): GeoDecision {
        val decision = checker.check(exitProxy)
        val details = "${uri.scheme}://$host (источник: $caller) — ip=${decision.ip ?: "?"}, " +
            "страна=${decision.country ?: "?"} — ${decision.reason}"

        if (decision.allowed) {
            log.info("[GeoGuard] ALLOW $details")
            return decision
        }

        log.warn("[GeoGuard] BLOCK $details")
        notifyBlocked(host, caller, decision)
        return decision
    }

    /** Ручная проверка из настроек. */
    fun checkNow(): GeoDecision {
        val sampleHost = settings.domainList().firstOrNull() ?: "example.com"
        val uri = URI("https://$sampleHost/")
        return checker.check(upstreamProxyFor(uri))
    }

    private fun baseSelector(): ProxySelector {
        val current = ProxySelector.getDefault()
        return (current as? GeoGuardProxySelector)?.delegate ?: current ?: DirectSelector
    }

    /** Ищет в стеке первый класс, загруженный другим плагином, — это и есть инициатор запроса. */
    private fun callerPluginName(): String = try {
        val own = GeoGuardService::class.java.classLoader
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
            frames.map { it.declaringClass.classLoader }
                .filter { it is PluginAwareClassLoader && it !== own }
                .map { (it as PluginAwareClassLoader).pluginDescriptor.name }
                .findFirst()
                .orElse(null)
        } ?: "не определён (вызов из пула потоков или ядра IDE)"
    } catch (t: Throwable) {
        "не определён"
    }

    private fun notifyBlocked(host: String, caller: String, decision: GeoDecision) {
        if (!settings.state.notifications) return
        val now = System.currentTimeMillis()
        if (now - lastNotificationAt < 30_000) return
        lastNotificationAt = now

        val content = "${StringUtil.escapeXmlEntities(host)} (${StringUtil.escapeXmlEntities(caller)})<br>" +
            StringUtil.escapeXmlEntities(decision.reason)
        ApplicationManager.getApplication().invokeLater {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("Geo Guard")
                .createNotification("Geo Guard: запрос заблокирован", content, NotificationType.WARNING)
                .notify(null)
        }
    }

    override fun dispose() {
        watchdog?.cancel(false)
        (ProxySelector.getDefault() as? GeoGuardProxySelector)?.let { ProxySelector.setDefault(it.delegate) }
        if (blockingProxy.isInitialized()) blockingProxy.value.close()
        if (forwardProxy.isInitialized()) forwardProxy.value.close()
    }

    private object DirectSelector : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
    }

    companion object {
        fun getInstance(): GeoGuardService = service()
    }
}
