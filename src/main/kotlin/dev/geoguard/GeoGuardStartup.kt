package dev.geoguard

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** Ставит перехватчик как можно раньше — при создании первого окна IDE (включая Welcome-экран). */
class GeoGuardAppListener : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        GeoGuardService.getInstance().ensureInstalled()
    }
}

/** Страховка: если по какой-то причине listener не сработал — ставим при открытии проекта. */
class GeoGuardProjectActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        GeoGuardService.getInstance().ensureInstalled()
    }
}
