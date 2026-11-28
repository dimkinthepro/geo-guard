package dev.geoguard

import com.intellij.openapi.project.Project
import org.jetbrains.plugins.terminal.LocalTerminalCustomizer

/**
 * Направляет сетевой трафик процессов, запущенных в терминале IDE (в том числе CLI `claude`),
 * через локальный прокси Geo Guard с помощью переменных HTTPS_PROXY / HTTP_PROXY.
 */
class GeoGuardTerminalCustomizer : LocalTerminalCustomizer() {

    private val log = GeoGuardLogger(GeoGuardTerminalCustomizer::class.java)

    override fun customizeCommandAndEnvironment(
        project: Project,
        workingDirectory: String?,
        command: Array<String>,
        envs: MutableMap<String, String>,
    ): Array<String> {
        try {
            applyProxyEnv(envs, GeoGuardService.getInstance().forwardProxyPort())
        } catch (t: Throwable) {
            log.warn("[GeoGuard] не удалось настроить прокси для терминала проекта ${project.name}", t)
        }
        return command
    }

    private fun applyProxyEnv(envs: MutableMap<String, String>, port: Int) {
        val existing = PROXY_VARS.firstOrNull { !envs[it].isNullOrBlank() }
        if (existing != null) {
            log.warn(
                "[GeoGuard] в окружении терминала уже задан $existing — Geo Guard его не подменяет, " +
                    "запросы из этого терминала проверяться не будут",
            )
            return
        }

        val proxyUrl = "http://127.0.0.1:$port"
        PROXY_VARS.forEach { envs[it] = proxyUrl }

        val noProxy = (envs["NO_PROXY"] ?: envs["no_proxy"]).orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val merged = (noProxy + LOOPBACK_HOSTS).distinct().joinToString(",")
        envs["NO_PROXY"] = merged
        envs["no_proxy"] = merged

        log.info("[GeoGuard] терминал направлен через прокси $proxyUrl")
    }

    private companion object {
        val PROXY_VARS = listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")

        /** Локальные адреса (MCP/SSE-сервер IDE для CLI) должны идти напрямую, мимо прокси. */
        val LOOPBACK_HOSTS = listOf("localhost", "127.0.0.1", "::1")
    }
}
