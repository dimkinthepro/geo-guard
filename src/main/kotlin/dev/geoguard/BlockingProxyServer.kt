package dev.geoguard

import com.intellij.util.concurrency.AppExecutorUtil
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Локальная «прокси-заглушка» на 127.0.0.1.
 * Любой запрос через неё получает HTTP 403 (или разрыв соединения для SOCKS),
 * поэтому заблокированный плагин получает обычную IOException / ответ 403, а не падение.
 */
class BlockingProxyServer : Closeable {

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)

    private val httpProxy = Proxy(Proxy.Type.HTTP, address)
    private val socksProxy = Proxy(Proxy.Type.SOCKS, address)

    @Volatile
    private var closed = false

    init {
        thread(name = "GeoGuard-blocking-proxy", isDaemon = true) {
            while (!closed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    if (closed) break else continue
                }
                AppExecutorUtil.getAppExecutorService().execute { handle(socket) }
            }
        }
    }

    /** Для сырых сокетов (схема socket://) JVM принимает только SOCKS-прокси. */
    fun proxyFor(scheme: String?): Proxy =
        if (scheme.equals("socket", ignoreCase = true)) socksProxy else httpProxy

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 2000
                val input = s.getInputStream()
                val first = input.read()
                // SOCKS4/5 или пустое соединение — просто закрываем
                if (first < 0 || first == 0x04 || first == 0x05) return@use

                // Дочитываем HTTP-заголовки до \r\n\r\n (не больше 16 КБ)
                var b = first
                var matched = 0
                var count = 1
                while (count < 16_384) {
                    matched = when {
                        b == END[matched] -> matched + 1
                        b == '\r'.code -> 1
                        else -> 0
                    }
                    if (matched == 4) break
                    b = input.read()
                    if (b < 0) break
                    count++
                }

                val body = "Blocked by Geo Guard plugin: host IP is in a blocked country\n".toByteArray()
                val head = "HTTP/1.1 403 Forbidden\r\n" +
                    "Content-Type: text/plain; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n" +
                    "Proxy-Connection: close\r\n\r\n"
                s.getOutputStream().apply {
                    write(head.toByteArray())
                    write(body)
                    flush()
                }
            } catch (_: IOException) {
            }
        }
    }

    override fun close() {
        closed = true
        try {
            server.close()
        } catch (_: IOException) {
        }
    }

    private companion object {
        val END = intArrayOf('\r'.code, '\n'.code, '\r'.code, '\n'.code)
    }
}
