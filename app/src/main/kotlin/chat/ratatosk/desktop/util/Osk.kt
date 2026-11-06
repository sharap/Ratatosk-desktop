package chat.ratatosk.desktop.util

import java.awt.KeyboardFocusManager
import javax.swing.Timer
import kotlin.concurrent.thread

/**
 * Экранная клавиатура на телефоне (Phosh: squeekboard или stevia).
 *
 * Она показывается сама только Wayland-клиентам по протоколу text-input, а
 * Java работает через XWayland и этого протокола не знает. Зато у клавиатуры
 * есть D-Bus-интерфейс `sm.puri.OSK0` с методом `SetVisible`, им же пользуется
 * кнопка клавиатуры в шторке Phosh.
 *
 * Когда её показывать, узнаём у Compose через AWT: пока в поле ввода идёт
 * ввод, Compose отдаёт своему компоненту `InputMethodRequests`, а по окончании
 * снимает. Признак опрашивается по таймеру — событий на этот счёт нет, а опрос
 * раз в [POLL_MS] мс ничего не стоит. Вызов идёт через `gdbus` (пакет glib),
 * чтобы не тянуть в приложение D-Bus-библиотеку ради одного метода.
 *
 * Включается вместе с сенсорным режимом (`ratatosk.touch`, см. [TouchScroll]).
 */
object Osk {
    private const val POLL_MS = 150
    @Volatile private var shown = false
    @Volatile private var failed = false

    fun install() {
        Timer(POLL_MS) { poll() }.apply { isRepeats = true }.start()
    }

    private fun poll() {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        val editing = owner?.inputMethodRequests != null
        if (editing == shown) return
        shown = editing
        Log.d("Osk", if (editing) "ввод начался — показываем клавиатуру" else "ввод кончился — прячем клавиатуру")
        setVisible(editing)
    }

    private fun setVisible(visible: Boolean) {
        if (failed) return
        thread(name = "osk", isDaemon = true) {
            try {
                val p = ProcessBuilder(
                    "gdbus", "call", "--session",
                    "--dest", "sm.puri.OSK0", "--object-path", "/sm/puri/OSK0",
                    "--method", "sm.puri.OSK0.SetVisible", visible.toString(),
                ).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                if (p.waitFor() != 0) {
                    Log.w("Osk", "sm.puri.OSK0.SetVisible($visible): ${out.trim()}")
                    // Клавиатуры в системе нет — больше не дёргаем.
                    if ("ServiceUnknown" in out) failed = true
                }
            } catch (e: Exception) {
                Log.w("Osk", "gdbus недоступен, экранная клавиатура сама не покажется", e)
                failed = true
            }
        }
    }
}
