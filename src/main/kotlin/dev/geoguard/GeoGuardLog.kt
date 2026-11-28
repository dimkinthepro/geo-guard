package dev.geoguard

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Disposer

enum class GeoGuardLogLevel { DEBUG, INFO, WARN }

data class GeoGuardLogEntry(
    val timestampMs: Long,
    val level: GeoGuardLogLevel,
    val message: String,
    val error: Throwable?,
)

fun interface GeoGuardLogListener {
    fun onEntry(entry: GeoGuardLogEntry)
}

/**
 * Хранит последние записи Geo Guard в памяти и раздаёт новые подписчикам (панели Geo Guard в окнах IDE).
 * Записи живут на уровне приложения, поэтому панель, открытая позже, получает и историю.
 */
@Service(Service.Level.APP)
class GeoGuardLogBuffer {

    private val lock = Any()
    private val entries = ArrayDeque<GeoGuardLogEntry>()
    private val listeners = mutableListOf<GeoGuardLogListener>()

    fun append(entry: GeoGuardLogEntry) = synchronized(lock) {
        entries.addLast(entry)
        if (entries.size > MAX_ENTRIES) entries.removeFirst()
        listeners.forEach { it.onEntry(entry) }
    }

    /** Отдаёт слушателю историю и подписывает его атомарно: записи не теряются, не дублируются и идут по порядку. */
    fun subscribe(listener: GeoGuardLogListener, parent: Disposable) = synchronized(lock) {
        entries.forEach(listener::onEntry)
        listeners += listener
        Disposer.register(parent) { synchronized(lock) { listeners -= listener } }
    }

    companion object {
        /** Сколько последних записей хранится для панелей, открытых позже. */
        private const val MAX_ENTRIES = 1000

        fun getInstance(): GeoGuardLogBuffer = service()
    }
}

/** Пишет в лог IDE (idea.log) и дублирует все записи в панель Geo Guard. */
class GeoGuardLogger(category: Class<*>) {

    private val ideLog = Logger.getInstance(category)

    fun debug(message: String) {
        ideLog.debug(message)
        publish(GeoGuardLogLevel.DEBUG, message, null)
    }

    fun info(message: String) {
        ideLog.info(message)
        publish(GeoGuardLogLevel.INFO, message, null)
    }

    fun warn(message: String, error: Throwable? = null) {
        ideLog.warn(message, error)
        publish(GeoGuardLogLevel.WARN, message, error)
    }

    private fun publish(level: GeoGuardLogLevel, message: String, error: Throwable?) {
        runCatching {
            GeoGuardLogBuffer.getInstance().append(GeoGuardLogEntry(System.currentTimeMillis(), level, message, error))
        }.onFailure { ideLog.debug("[GeoGuard] не удалось передать запись в панель", it) }
    }
}
