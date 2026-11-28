package dev.geoguard

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Обёртка над системным ProxySelector IDE.
 *
 * JVM спрашивает ProxySelector.getDefault() перед каждым соединением
 * (HttpURLConnection, HttpRequests IDE, OkHttp, java.net.http.HttpClient, gRPC, обычные Socket).
 * Для отслеживаемых доменов мы синхронно — то есть блокируя запрос — проверяем IP хоста,
 * и либо возвращаем исходный прокси, либо «прокси-заглушку», которая отвечает 403.
 */
class GeoGuardProxySelector(
    val delegate: ProxySelector,
    private val service: GeoGuardService,
) : ProxySelector() {

    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) throw IllegalArgumentException("uri is null")

        val original = delegate.select(uri).ifEmpty { listOf(Proxy.NO_PROXY) }
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return original

        if (!service.isWatched(host)) return original
        return service.decide(uri, host, original)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        if (sa != null && service.isBlockingProxyAddress(sa)) return
        delegate.connectFailed(uri, sa, ioe)
    }
}
