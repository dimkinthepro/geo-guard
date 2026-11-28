package dev.geoguard

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class GeoDecision(
    val allowed: Boolean,
    val ip: String?,
    val country: String?,
    val reason: String,
)

/**
 * Определяет текущий внешний IP и его страну.
 *
 * Проверка идёт через тот же прокси, через который пошёл бы перехваченный запрос,
 * поэтому определяется именно тот IP, с которого запрос вышел бы в интернет.
 * Параллельные запросы, пришедшие во время проверки, ждут её результат и не запускают свою.
 */
class GeoChecker(private val settings: GeoGuardSettings) {

    private val log = GeoGuardLogger(GeoChecker::class.java)
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<GeoDecision>>()
    private val recent = ConcurrentHashMap<String, Pair<Long, GeoDecision>>()

    fun check(exitProxy: Proxy): GeoDecision {
        val key = exitProxy.toString()

        val reuseMs = settings.state.ipCacheSeconds.coerceAtLeast(0) * 1000L
        if (reuseMs > 0) {
            recent[key]?.let { (at, decision) ->
                if (System.currentTimeMillis() - at < reuseMs) return decision
            }
        }

        val mine = CompletableFuture<GeoDecision>()
        val running = inFlight.putIfAbsent(key, mine)
        if (running != null) {
            // Проверка уже идёт — ждём её результат (запрос всё это время заблокирован)
            return try {
                running.get(WAIT_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (e: Exception) {
                failed(null, null, "не дождались результата проверки IP")
            }
        }

        try {
            val startedAt = System.currentTimeMillis()
            val decision = try {
                doCheck(exitProxy)
            } catch (t: Throwable) {
                log.warn("[GeoGuard] детект IP через $key упал с исключением", t)
                failed(null, null, "ошибка проверки IP: ${t.message}")
            }
            logDetection(key, decision, System.currentTimeMillis() - startedAt)
            if (reuseMs > 0) recent[key] = System.currentTimeMillis() to decision
            mine.complete(decision)
            return decision
        } finally {
            inFlight.remove(key, mine)
        }
    }

    private fun doCheck(proxy: Proxy): GeoDecision {
        val ip = fetchPublicIp(proxy)
            ?: return failed(null, null, "не удалось определить внешний IP")

        val country = settings.cachedCountry(ip)
            ?: lookupCountry(ip, proxy)?.also { settings.rememberCountry(ip, it) }
            ?: return failed(ip, null, "не удалось определить страну для IP $ip")

        settings.rememberLastCheck(ip, country)

        val blocked = country in settings.blockedCountrySet()
        return GeoDecision(
            allowed = !blocked,
            ip = ip,
            country = country,
            reason = if (blocked) "внешний IP $ip — страна $country (в списке блокируемых)"
                     else "внешний IP $ip — страна $country",
        )
    }

    private fun logDetection(proxyKey: String, decision: GeoDecision, elapsedMs: Long) {
        val message = "[GeoGuard] детект IP через $proxyKey: ip=${decision.ip ?: "?"}, " +
            "страна=${decision.country ?: "?"}, allowed=${decision.allowed}, ${elapsedMs} мс — ${decision.reason}"
        if (decision.ip != null && decision.country != null) log.info(message) else log.warn(message)
    }

    private fun failed(ip: String?, country: String?, reason: String): GeoDecision {
        val failClosed = settings.state.failClosed
        return GeoDecision(
            allowed = !failClosed,
            ip = ip,
            country = country,
            reason = reason + if (failClosed) " (режим «блокировать при ошибке»)" else " (пропущено)",
        )
    }

    private fun fetchPublicIp(proxy: Proxy): String? {
        for (url in IP_SERVICES) {
            val body = httpGet(url, proxy)?.trim() ?: continue
            if (IPV4.matches(body) || (body.contains(':') && IPV6_CHARS.matches(body))) return body
        }
        return null
    }

    private fun lookupCountry(ip: String, proxy: Proxy): String? {
        httpGet("https://ipinfo.io/$ip/country", proxy)
            ?.trim()?.uppercase()
            ?.takeIf { COUNTRY_CODE.matches(it) }
            ?.let { return it }

        httpGet("https://api.country.is/$ip", proxy)
            ?.let { Regex("\"country\"\\s*:\\s*\"([A-Za-z]{2})\"").find(it) }
            ?.let { return it.groupValues[1].uppercase() }

        httpGet("https://ipwho.is/$ip?fields=country_code", proxy)
            ?.let { Regex("\"country_code\"\\s*:\\s*\"([A-Za-z]{2})\"").find(it) }
            ?.let { return it.groupValues[1].uppercase() }

        return null
    }

    /**
     * openConnection(proxy) с явным прокси НЕ обращается к ProxySelector,
     * поэтому рекурсии через наш же перехватчик не будет.
     */
    private fun httpGet(url: String, proxy: Proxy): String? = try {
        val conn = URI(url).toURL().openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "GeoGuard-IntelliJ-Plugin/1.0")
        try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.use { it.readNBytes(4096).toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    } catch (e: IOException) {
        log.debug("[GeoGuard] $url недоступен: ${e.message}")
        null
    }

    companion object {
        private const val TIMEOUT_MS = 4000
        private const val WAIT_TIMEOUT_SEC = 30L

        /** IPv4-сервисы: JVM по умолчанию предпочитает IPv4, так что IP совпадёт с реальным. */
        private val IP_SERVICES = listOf(
            "https://api.ipify.org",
            "https://checkip.amazonaws.com",
            "https://ipv4.icanhazip.com",
        )

        /** Хосты, которые сам плагин использует для проверки, — их никогда не перехватываем. */
        val PROBE_HOSTS = setOf(
            "api.ipify.org", "checkip.amazonaws.com", "ipv4.icanhazip.com",
            "ipinfo.io", "api.country.is", "ipwho.is",
        )

        private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private val IPV6_CHARS = Regex("^[0-9a-fA-F:.]+$")
        private val COUNTRY_CODE = Regex("^[A-Z]{2}$")
    }
}
