package dev.geoguard

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.Messages
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import java.text.SimpleDateFormat
import java.util.Date

/** Settings → Tools → Geo Guard */
class GeoGuardConfigurable : BoundConfigurable("Geo Guard") {

    private val settings = GeoGuardSettings.getInstance()

    override fun createPanel(): DialogPanel {
        val s = settings.state
        return panel {
            group("Правила") {
                row { label("Домены (по одному на строку; поддомены тоже попадают под правило):") }
                row {
                    textArea().bindText(s::domains).rows(6).align(AlignX.FILL)
                }
                row("Блокируемые страны (ISO-коды через запятую):") {
                    textField().bindText(s::blockedCountries)
                }
                row {
                    checkBox("Блокировать запрос, если IP или страну определить не удалось")
                        .bindSelected(s::failClosed)
                }
                row {
                    checkBox("Показывать уведомление о блокировке").bindSelected(s::notifications)
                }
            }
            group("Кэш") {
                row("Переиспользовать результат проверки, сек (0 — проверять каждый запрос):") {
                    intTextField(0..86_400).bindIntText(s::ipCacheSeconds)
                }
                row("Хранить страну для IP, часов (0 — бессрочно):") {
                    intTextField(0..87_600).bindIntText(s::countryTtlHours)
                }
                row {
                    button("Проверить IP сейчас") { checkNow() }
                    button("Очистить кэш стран") {
                        settings.clearCountryCache()
                        Messages.showInfoMessage("Кэш «IP → страна» очищен.", "Geo Guard")
                    }
                }
                row { comment(lastCheckText()) }
                row { comment("Лог блокировок: Help → Show Log in Files, строки с [GeoGuard].") }
            }
        }
    }

    private fun lastCheckText(): String {
        val st = settings.state
        if (st.lastCheckAt == 0L) return "Проверок ещё не было."
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm:ss").format(Date(st.lastCheckAt))
        return "Последняя проверка: IP ${st.lastIp}, страна ${st.lastCountry}, $time"
    }

    private fun checkNow() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val d = GeoGuardService.getInstance().checkNow()
            val text = buildString {
                appendLine("IP: ${d.ip ?: "не определён"}")
                appendLine("Страна: ${d.country ?: "не определена"}")
                appendLine(if (d.allowed) "Запросы будут ПРОПУСКАТЬСЯ" else "Запросы будут БЛОКИРОВАТЬСЯ")
                append(d.reason)
            }
            ApplicationManager.getApplication().invokeLater(
                { Messages.showInfoMessage(text, "Geo Guard") },
                ModalityState.any(),
            )
        }
    }
}
