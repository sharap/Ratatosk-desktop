package chat.ratatosk.desktop.util

import java.awt.AWTEvent
import java.awt.EventQueue
import java.awt.Toolkit
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.Timer
import kotlin.math.abs

/**
 * Сенсорный режим (телефон, postmarketOS).
 *
 * Java работает через XWayland и о касаниях не знает: палец приходит как
 * нажатие, перетаскивание и отпускание мыши. Compose на десктопе прокручивает
 * только колесом, а перетаскивание мышью намеренно оставляет выделению текста,
 * — без этой прослойки на телефоне нечем листать.
 *
 * Прослойка сидит в очереди событий AWT и переигрывает левую кнопку:
 *  * нажатие придерживается; если палец ушёл дальше порога — это прокрутка:
 *    нажатие в окно не попадает, а движение превращается в события колеса;
 *  * если палец не двигался — нажатие отдаётся через [PRESS_DELAY_MS] (чтобы
 *    работали подсветка и долгое нажатие) или прямо перед отпусканием;
 *  * если нажатие уже отдано, а потом началась прокрутка, окно получает
 *    отпускание далеко за краем — так Compose отменяет нажатие без щелчка;
 *  * после отпускания прокрутка докатывается по инерции, пока её не остановит
 *    следующее касание.
 *
 * Включается свойством `ratatosk.touch=true` (обёртка `tools/pmos/ratatosk`).
 * Шаг колеса в dp — `ratatosk.touch.unit`, по умолчанию [DEFAULT_UNIT].
 */
object TouchScroll {
    private const val SLOP = 10
    private const val PRESS_DELAY_MS = 120
    // Единица колеса в Compose под Linux — 16 dp при scrollAmount = 1.
    private const val DEFAULT_UNIT = 16f
    private const val FLING_FRAME_MS = 16
    private const val FLING_DECAY = 0.95f
    private const val FLING_MIN_SPEED = 0.3f   // px/мс, медленнее — не инерция
    private const val FLING_STOP_SPEED = 0.05f
    private const val FAR_AWAY = -100_000

    val enabled: Boolean get() = System.getProperty("ratatosk.touch").toBoolean()

    fun install() {
        // Прокрутка идёт за пальцем: без плавной анимации, которая догоняла бы его с опозданием.
        if (System.getProperty("compose.scrolling.smooth.enabled") == null) {
            System.setProperty("compose.scrolling.smooth.enabled", "false")
        }
        Toolkit.getDefaultToolkit().systemEventQueue.push(Queue())
    }

    private class Queue : EventQueue() {
        private val unit = System.getProperty("ratatosk.touch.unit")?.toFloatOrNull() ?: DEFAULT_UNIT
        private var held: MouseEvent? = null
        private var pressDelivered = false
        private var scrolling = false
        private var startX = 0
        private var startY = 0
        private var lastX = 0
        private var lastY = 0
        private val pressTimer = Timer(PRESS_DELAY_MS) { deliverHeldPress() }.apply { isRepeats = false }
        private var lastDrag: MouseEvent? = null
        private var speed = 0f           // px/мс, знак — направление пальца
        private val flingTimer = Timer(FLING_FRAME_MS) { flingStep() }

        override fun dispatchEvent(event: AWTEvent) {
            if (event !is MouseEvent || event is MouseWheelEvent) return super.dispatchEvent(event)
            when (event.id) {
                MouseEvent.MOUSE_PRESSED -> onPressed(event)
                MouseEvent.MOUSE_DRAGGED -> onDragged(event)
                MouseEvent.MOUSE_RELEASED -> onReleased(event)
                else -> super.dispatchEvent(event)
            }
        }

        private fun tracking() = held != null || pressDelivered || scrolling

        private fun onPressed(e: MouseEvent) {
            if (e.button != MouseEvent.BUTTON1 || tracking()) return super.dispatchEvent(e)
            flingTimer.stop()
            held = e
            pressDelivered = false
            scrolling = false
            startX = e.x; startY = e.y; lastX = e.x; lastY = e.y
            pressTimer.restart()
        }

        private fun onDragged(e: MouseEvent) {
            if (!tracking()) return super.dispatchEvent(e)
            if (!scrolling) {
                if (abs(e.x - startX) < SLOP && abs(e.y - startY) < SLOP) return
                scrolling = true
                pressTimer.stop()
                if (pressDelivered) cancelPress(e) else held = null
                lastX = e.x; lastY = e.y
                lastDrag = e
                speed = 0f
                return
            }
            val dy = e.y - lastY
            lastX = e.x; lastY = e.y
            val dt = (e.`when` - (lastDrag?.`when` ?: e.`when`)).coerceAtLeast(1)
            speed = dy.toFloat() / dt
            lastDrag = e
            if (dy != 0) super.dispatchEvent(wheel(e, dy.toFloat()))
        }

        private fun onReleased(e: MouseEvent) {
            if (e.button != MouseEvent.BUTTON1 || !tracking()) return super.dispatchEvent(e)
            pressTimer.stop()
            if (scrolling) {
                scrolling = false
                pressDelivered = false
                // Палец ушёл быстро — докатываем по инерции.
                if (abs(speed) >= FLING_MIN_SPEED && e.`when` - (lastDrag?.`when` ?: 0) < 100) flingTimer.start()
                return
            }
            deliverHeldPress()
            pressDelivered = false
            super.dispatchEvent(e)
        }

        private fun deliverHeldPress() {
            val e = held ?: return
            held = null
            pressDelivered = true
            super.dispatchEvent(e)
        }

        /** Отпускание далеко за краем окна: нажатие снято, щелчка не будет. */
        private fun cancelPress(e: MouseEvent) {
            pressDelivered = false
            super.dispatchEvent(
                MouseEvent(
                    e.component, MouseEvent.MOUSE_RELEASED, e.`when`, 0,
                    FAR_AWAY, FAR_AWAY, 1, false, MouseEvent.BUTTON1
                )
            )
        }

        private fun flingStep() {
            val e = lastDrag ?: return flingTimer.stop()
            speed *= FLING_DECAY
            if (abs(speed) < FLING_STOP_SPEED) return flingTimer.stop()
            super.dispatchEvent(wheel(e, speed * FLING_FRAME_MS))
        }

        /** Палец вниз на dy — содержимое едет вниз, то есть колесо крутится «вверх». */
        private fun wheel(e: MouseEvent, dy: Float): MouseWheelEvent {
            val rotation = -dy / unit
            return MouseWheelEvent(
                e.component, MouseEvent.MOUSE_WHEEL, e.`when`, e.modifiersEx and MouseEvent.BUTTON1_DOWN_MASK.inv(),
                e.x, e.y, e.xOnScreen, e.yOnScreen, 0, false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 0, rotation.toDouble()
            )
        }
    }
}
