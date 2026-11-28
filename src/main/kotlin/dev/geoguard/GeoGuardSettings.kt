package dev.geoguard

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

/**
 * Настройки и кэш «IP → страна». Хранятся в файле geo-guard.xml в конфиге IDE.
 */
@Service(Service.Level.APP)
@State(name = "GeoGuardSettings", storages = [Storage("geo-guard.xml")])
class GeoGuardSettings : PersistentStateComponent<GeoGuardSettings.State> {

    class State {
        /** Домены через перевод строки / запятую. Поддомены тоже попадают под правило. */
        var domains: String = DEFAULT_DOMAINS

        /** ISO-коды стран, из которых запросы блокируются. */
        var blockedCountries: String = "RU"

        /** Блокировать, если IP или страну определить не удалось. */
        var failClosed: Boolean = true

        /** Показывать всплывающее уведомление о блокировке. */
        var notifications: Boolean = true

        /** Сколько секунд можно переиспользовать результат проверки. 0 = проверять на каждый запрос. */
        var ipCacheSeconds: Int = 0

        /** Сколько часов хранить страну для IP. 0 = бессрочно. */
        var countryTtlHours: Int = 168

        /** ip -> "CC|timestampMillis". Заменяется целиком при каждом изменении (copy-on-write). */
        var ipCountry: MutableMap<String, String> = LinkedHashMap()

        var lastIp: String = ""
        var lastCountry: String = ""
        var lastCheckAt: Long = 0
    }

    @Volatile
    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    fun domainList(): List<String> =
        myState.domains.split(Regex("[\\s,;]+"))
            .map { it.trim().trimEnd('.').lowercase() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

    fun blockedCountrySet(): Set<String> =
        myState.blockedCountries.split(Regex("[\\s,;]+"))
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    @Synchronized
    fun cachedCountry(ip: String): String? {
        val raw = myState.ipCountry[ip] ?: return null
        val country = raw.substringBefore('|')
        val savedAt = raw.substringAfter('|', "0").toLongOrNull() ?: 0L
        val ttlMs = myState.countryTtlHours.coerceAtLeast(0) * 3_600_000L
        if (ttlMs > 0 && System.currentTimeMillis() - savedAt > ttlMs) return null
        return country.ifEmpty { null }
    }

    @Synchronized
    fun rememberCountry(ip: String, country: String) {
        val copy = LinkedHashMap(myState.ipCountry)
        copy.remove(ip)
        copy[ip] = "$country|${System.currentTimeMillis()}"
        while (copy.size > MAX_CACHE) copy.remove(copy.keys.first())
        myState.ipCountry = copy
    }

    @Synchronized
    fun rememberLastCheck(ip: String, country: String) {
        myState.lastIp = ip
        myState.lastCountry = country
        myState.lastCheckAt = System.currentTimeMillis()
    }

    @Synchronized
    fun clearCountryCache() {
        myState.ipCountry = LinkedHashMap()
    }

    companion object {
        private const val MAX_CACHE = 500

        /** Домены по умолчанию; каждый покрывает и сам домен, и все его поддомены. */
        val DEFAULT_DOMAINS: String = listOf(
            "claude.ai",
            "claude.com",
            "anthropic.com",
            "claudeusercontent.com",
            "claude.site",
            "clau.de",
            "claudemcpcontent.com",
        ).joinToString("\n")

        fun getInstance(): GeoGuardSettings = service()
    }
}
