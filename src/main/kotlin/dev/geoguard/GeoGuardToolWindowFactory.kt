package dev.geoguard

import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

/** Панель «Geo Guard» внизу IDE: показывает записи плагина в реальном времени. */
class GeoGuardToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun init(toolWindow: ToolWindow) {
        toolWindow.setIcon(AllIcons.Toolwindows.WebToolWindow)
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).apply { setViewer(true) }.console
        val content = ContentFactory.getInstance().createContent(console.component, "", false)
        content.setDisposer(console)
        toolWindow.contentManager.addContent(content)

        GeoGuardLogBuffer.getInstance().subscribe({ printEntry(console, it) }, console)
    }

    private fun printEntry(console: ConsoleView, entry: GeoGuardLogEntry) {
        val type = when (entry.level) {
            GeoGuardLogLevel.DEBUG -> ConsoleViewContentType.LOG_DEBUG_OUTPUT
            GeoGuardLogLevel.INFO -> ConsoleViewContentType.NORMAL_OUTPUT
            GeoGuardLogLevel.WARN -> ConsoleViewContentType.LOG_WARNING_OUTPUT
        }
        val time = TIME_FORMAT.format(Instant.ofEpochMilli(entry.timestampMs))
        console.print("$time ${entry.level.name.padEnd(5)} ${entry.message}\n", type)
        entry.error?.let { console.print(StringUtil.getThrowableText(it) + "\n", ConsoleViewContentType.ERROR_OUTPUT) }
    }
}
