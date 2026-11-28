package dev.geoguard

import com.intellij.util.concurrency.AppExecutorUtil
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Разобранный заголовок запроса к прокси: CONNECT host:port или обычный HTTP с абсолютным URI. */
data class ProxyRequest(
    val isConnect: Boolean,
    val host: String,
    val port: Int,
    /** Для обычного HTTP — заголовок, переписанный в origin-form; для CONNECT не используется. */
    val forwardHead: ByteArray,
) {
    val scheme: String get() = if (isConnect) "https" else "http"

    companion object {
        private const val HTTPS_PORT = 443
        private const val HTTP_PORT = 80
        private const val MAX_PORT = 65_535

        /** Возвращает null, если заголовок не похож на корректный прокси-запрос. */
        fun parse(head: ByteArray): ProxyRequest? {
            val text = head.toString(Charsets.ISO_8859_1)
            val lineEnd = text.indexOf("\r\n").takeIf { it > 0 } ?: return null
            val parts = text.substring(0, lineEnd).split(' ')
            if (parts.size != 3) return null
            val (method, target, version) = parts

            if (method.equals("CONNECT", ignoreCase = true)) {
                val uri = parseUri("https://$target") ?: return null
                val host = uri.host ?: return null
                val port = uri.port.takeIf { it in 1..MAX_PORT } ?: HTTPS_PORT
                return ProxyRequest(isConnect = true, host = host, port = port, forwardHead = ByteArray(0))
            }

            val uri = parseUri(target)?.takeIf { it.scheme.equals("http", ignoreCase = true) } ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port == -1) HTTP_PORT else uri.port.takeIf { it in 1..MAX_PORT } ?: return null
            val originForm = (uri.rawPath?.ifEmpty { null } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            val rewritten = "$method $originForm $version" + text.substring(lineEnd)
            return ProxyRequest(isConnect = false, host = host, port = port, forwardHead = rewritten.toByteArray(Charsets.ISO_8859_1))
        }

        private fun parseUri(value: String): URI? = try {
            URI(value)
        } catch (e: URISyntaxException) {
            null
        }
    }
}

/**
 * Локальный HTTP-прокси на 127.0.0.1 для процессов вне JVM (CLI `claude` в терминале IDE и т.п.).
 * Для отслеживаемых доменов перед соединением выполняет ту же гео-проверку, что и перехватчик:
 * заблокированный запрос получает 403, разрешённый туннелируется через прокси, выбранный IDE.
 */
class ForwardProxyServer(private val service: GeoGuardService) : Closeable {

    private val log = GeoGuardLogger(ForwardProxyServer::class.java)
    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    val port: Int = server.localPort

    @Volatile
    private var closed = false

    init {
        thread(name = "GeoGuard-forward-proxy", isDaemon = true) { acceptLoop() }
        log.info("[GeoGuard] прокси для внешних процессов запущен на 127.0.0.1:$port")
    }

    private fun acceptLoop() {
        accept@ while (!closed) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                if (closed) break@accept
                log.warn("[GeoGuard] прокси: ошибка приёма соединения", e)
                continue@accept
            }
            AppExecutorUtil.getAppExecutorService().execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = HEAD_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val head = readHead(input) ?: return closeQuietly(client)
            val request = ProxyRequest.parse(head) ?: return respond(client, 400, "Bad Request", "Unsupported proxy request\n")
            route(client, input, request)
        } catch (e: IOException) {
            log.debug("[GeoGuard] прокси: соединение клиента прервано: ${e.message}")
            closeQuietly(client)
        }
    }

    private fun route(client: Socket, clientInput: InputStream, request: ProxyRequest) {
        val uri = URI(request.scheme, null, request.host, request.port, "/", null, null)
        val upstream = service.upstreamProxyFor(uri)
        val host = request.host.lowercase().trimEnd('.')

        if (service.isWatched(host)) {
            val decision = service.evaluate(uri, host, upstream, CALLER)
            if (!decision.allowed) return respond(client, 403, "Forbidden", BLOCK_BODY)
        }

        val target = try {
            openUpstream(upstream, request.host.removeSurrounding("[", "]"), request.port)
        } catch (e: IOException) {
            log.warn("[GeoGuard] прокси: не удалось подключиться к ${request.host}:${request.port} через $upstream: ${e.message}")
            return respond(client, 502, "Bad Gateway", "Upstream connection failed\n")
        }

        val greeting = if (request.isConnect) CONNECT_OK.toByteArray(Charsets.ISO_8859_1) else request.forwardHead
        val greetingTarget = if (request.isConnect) client else target
        greetingTarget.getOutputStream().apply { write(greeting); flush() }

        client.soTimeout = 0
        tunnel(client, clientInput, target)
    }

    /** Прямое соединение требует разрешённого адреса; через прокси имя передаётся как есть. */
    private fun openUpstream(upstream: Proxy, host: String, port: Int): Socket {
        val socket = if (upstream.type() == Proxy.Type.DIRECT) Socket() else Socket(upstream)
        val address = if (upstream.type() == Proxy.Type.DIRECT) {
            InetSocketAddress(host, port)
        } else {
            InetSocketAddress.createUnresolved(host, port)
        }
        try {
            socket.connect(address, CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            closeQuietly(socket)
            throw e
        }
        return socket
    }

    private fun tunnel(client: Socket, clientInput: InputStream, target: Socket) {
        val openDirections = AtomicInteger(2)
        val finish = {
            if (openDirections.decrementAndGet() == 0) {
                closeQuietly(client)
                closeQuietly(target)
            }
        }
        AppExecutorUtil.getAppExecutorService().execute {
            pump(target.getInputStream(), target, client, finish)
        }
        pump(clientInput, client, target, finish)
    }

    private fun pump(from: InputStream, source: Socket, to: Socket, finish: () -> Unit) {
        try {
            from.transferTo(to.getOutputStream())
            to.shutdownOutput()
        } catch (e: IOException) {
            log.debug("[GeoGuard] прокси: туннель закрыт: ${e.message}")
            closeQuietly(source)
            closeQuietly(to)
        } finally {
            finish()
        }
    }

    private fun respond(client: Socket, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray()
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        try {
            client.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(bytes)
                flush()
            }
        } catch (e: IOException) {
            log.debug("[GeoGuard] прокси: не удалось отправить ответ $code: ${e.message}")
        } finally {
            closeQuietly(client)
        }
    }

    override fun close() {
        closed = true
        closeQuietly(server)
    }

    private companion object {
        const val BACKLOG = 50
        const val HEAD_TIMEOUT_MS = 10_000
        const val CONNECT_TIMEOUT_MS = 15_000

        /** Предел размера заголовков запроса к прокси. */
        const val MAX_HEAD_BYTES = 16_384
        const val CALLER = "внешний процесс через прокси Geo Guard (терминал IDE)"
        const val CONNECT_OK = "HTTP/1.1 200 Connection Established\r\n\r\n"
        const val BLOCK_BODY = "Blocked by Geo Guard plugin: host IP is in a blocked country\n"
        val HEAD_END = intArrayOf('\r'.code, '\n'.code, '\r'.code, '\n'.code)

        /** Читает заголовки до пустой строки; null — соединение закрыто или заголовки слишком большие. */
        fun readHead(input: InputStream): ByteArray? {
            val out = ByteArrayOutputStream()
            var matched = 0
            read@ while (out.size() < MAX_HEAD_BYTES) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                matched = when {
                    b == HEAD_END[matched] -> matched + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == HEAD_END.size) break@read
            }
            return if (matched == HEAD_END.size) out.toByteArray() else null
        }

        fun closeQuietly(resource: Closeable) {
            try {
                resource.close()
            } catch (_: IOException) {
                // закрытие уже разорванного соединения — ошибка не несёт информации
            }
        }
    }
}
