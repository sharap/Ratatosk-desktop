package chat.ratatosk.desktop.util

/**
 * Облегчённый режим интерфейса (телефон, postmarketOS).
 *
 * На PinePhone Compose рисует софтверно и на каждый кадр перерисовывает всё
 * окно: GPU там есть (Mali-400 через Lima), но Skiko для Linux arm64 собран
 * со Skia в режиме GLES, а Lima через XWayland даёт настольный GL 2.1 —
 * Skia не находит в нём расширений GLES и не создаёт поверхность, а с
 * подсказанным расширением рисует медленнее растра (замер: ~10 кадров в
 * секунду против 60 у растра без теней; см. README, «PinePhone»).
 *
 * Для растра дорого то, что Material 3 включает по умолчанию: рябь при
 * нажатии (слой с альфой, анимируемый кадр за кадром) и тени карточек,
 * кнопок и меню (размытие на каждый кадр). В этом режиме их нет.
 *
 * Включается свойством `ratatosk.lite=true` (обёртка `tools/pmos/ratatosk`;
 * `RATATOSK_LITE=0` вернёт обычный вид).
 */
object Lite {
    val enabled: Boolean = System.getProperty("ratatosk.lite").toBoolean()
}
