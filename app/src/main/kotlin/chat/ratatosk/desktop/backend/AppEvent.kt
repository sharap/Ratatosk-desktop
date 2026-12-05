package chat.ratatosk.desktop.backend

import org.ratatosk.core.FfiContact
import org.ratatosk.core.FfiDeliveryStatus
import org.ratatosk.core.FfiMessage

/**
 * Что происходит с аккаунтом — одним языком для полного клиента и компаньона.
 *
 * Модели слушают только эти события. [Backend] переводит в них события ядра
 * и **отвечает ими на запросы**: `requestChats` → [ChatsLoaded],
 * `requestHistory` → [HistoryLoaded], и так у обоих режимов, хотя клиент
 * мог бы вернуть результат сразу. Так модели не различают, откуда пришло.
 *
 * Человек и чат называются `chatId`: у компаньона другого имени нет (§13.4).
 */
sealed interface AppEvent {
    // --- Связь с телефоном (компаньон) и отказы ---------------------------
    data object Linked : AppEvent
    data object Unlinked : AppEvent
    data class Refused(val reason: String) : AppEvent

    // --- Список чатов и лица ---------------------------------------------
    /**
     * Список чатов целиком: личные и группы. [fresh] ложно, пока показан снимок из кэша.
     *
     * [avatarStamps] — отметка лица по `chatId` в hex: изменилась — лицо надо
     * перечитать, даже если отдельного события о нём не было (лицо несверенного
     * контакта ядро не отдаёт, и после сверки приходит смена контакта, а не лица).
     */
    data class ChatsLoaded(
        val chats: List<FfiContact>,
        val groups: List<Group>,
        val fresh: Boolean,
        val avatarStamps: Map<String, String> = emptyMap(),
    ) : AppEvent
    /** Список устарел — перезапросить. */
    data object ChatsChanged : AppEvent
    /** Лицо чата; `chatId == null` — своё. `bytes == null` — лица нет. */
    data class AvatarLoaded(val chatId: ByteArray?, val bytes: ByteArray?) : AppEvent
    /** Лицо сменилось — перезапросить. */
    data class AvatarChanged(val chatId: ByteArray?) : AppEvent

    // --- Группы -----------------------------------------------------------
    data class MembersLoaded(val chatId: ByteArray, val members: List<GroupMember>) : AppEvent
    /** Состав или права в группе изменились — перечитать состав. */
    data class GroupChanged(val chatId: ByteArray) : AppEvent
    /** Заведённая нами группа появилась. */
    data class GroupCreated(val chatId: ByteArray) : AppEvent

    /**
     * Кто-то просится в канал (§10.4): заявка ждёт владельца.
     *
     * Кто именно — нужно уведомлению, чтобы назвать имя; сама заявка
     * лежит в `channel_requests` и переживает перезапуск.
     */
    data class ChannelRequested(val chatId: ByteArray, val who: ByteArray) : AppEvent

    /** Впустили кого-то: списки заявок и впущенных изменились. */
    data class ChannelPeopleChanged(val chatId: ByteArray) : AppEvent

    /** Раздача канала изменилась: наша или чья-то (§7.5). */
    data class SeedingChanged(val chatId: ByteArray) : AppEvent

    /**
     * У тех, кого спросили, более раннего в канале нет (§7.4).
     *
     * Ответ окончателен ровно настолько, насколько полон каталог:
     * появится сид с более длинным архивом — и просьба снова даст страницу.
     */
    data class ChannelHistoryEnd(val chatId: ByteArray) : AppEvent

    // --- Переписка --------------------------------------------------------
    /** Последние сообщения чата — заменяют показанные. */
    data class HistoryLoaded(val chatId: ByteArray, val messages: List<FfiMessage>, val fresh: Boolean) : AppEvent

    /**
     * Окно перед самым старым известным — листание назад.
     *
     * Дописывается сверху, а не заменяет список. Пустое означает начало
     * переписки (или что якоря больше нет) — не «повторить».
     */
    data class OlderHistoryLoaded(val chatId: ByteArray, val messages: List<FfiMessage>) : AppEvent

    /**
     * Что рассказал предпросмотр канала: название, порода, цена слова.
     *
     * Всё из документа, подписанного владельцем и проверенного ключом
     * из ссылки. Обещанию самой ссылки верить нельзя (§10.2).
     */
    data class ChannelPreviewed(
        val chatId: ByteArray,
        val title: String,
        val open: Boolean,
        val version: ULong,
        val powBits: UInt,
    ) : AppEvent
    /** Новое сообщение. [message] — если оно уже есть на руках (компаньон присылает его сразу). */
    data class MessageArrived(val chatId: ByteArray, val msgId: ByteArray, val message: FfiMessage? = null) : AppEvent
    /**
     * Реакции на сообщение изменились. Клиент знает автора ([authorIk]),
     * компаньон — только список целиком ([reactions]: смайлик и «моя ли»).
     */
    data class ReactionsChanged(
        val chatId: ByteArray,
        val msgId: ByteArray,
        val authorIk: ByteArray?,
        val reactions: List<Pair<String, Boolean>>?,
    ) : AppEvent
    /** Сообщения чата изменились (правка, реакция, удаление, своя отправка) — перечитать. */
    data class MessagesChanged(val chatId: ByteArray) : AppEvent
    data class StatusChanged(val msgId: ByteArray, val status: FfiDeliveryStatus) : AppEvent

    // --- Вложения ---------------------------------------------------------
    /** Сколько вложения собрано **у владельца файла** (у нас или у телефона). */
    data class FileProgress(val fileId: ByteArray, val fraction: Float) : AppEvent
    /**
     * Сколько вложения уже легло **на этот компьютер**: у компаньона это
     * отдельный ход — телефон мог собрать файл целиком, а сюда он ещё едет.
     */
    data class SaveProgress(val fileId: ByteArray, val fraction: Float) : AppEvent
    data class PreviewLoaded(val fileId: ByteArray, val bytes: ByteArray?) : AppEvent
    /** Исходящее вложение: какая доля отдана собеседнику. */
    data class FileSending(val fileId: ByteArray, val fraction: Float) : AppEvent
    /** Передача вложения стоит; [text] — слова ядра о причине (FFI.md, §10.3). `null` — снова идёт. */
    data class FileWaiting(val fileId: ByteArray, val text: String?) : AppEvent

    // --- Только полный клиент: сопряжение второго экрана (§13.4) ----------
    /** Ссылка сопряжения — показать сразу: второго показа не будет. */
    data class PairingReady(val deviceId: ByteArray, val uri: String) : AppEvent
    data class PairingRevoked(val deviceId: ByteArray) : AppEvent
    data class DeviceLink(val deviceId: ByteArray, val connected: Boolean) : AppEvent

    // --- Только полный клиент: ступени доставки ---------------------------
    data class TorStatus(val fraction: Float, val note: String, val blocked: String?) : AppEvent
    data class MailAccountReady(val address: String) : AppEvent
    data class MailAccountFailed(val reason: String) : AppEvent
    data class MailLoginFailed(val reason: String) : AppEvent

    /**
     * Собеседник здоровается впустую: наши ответы до него не доходят (ядро 0.4.3).
     * Сломан его приём, и с этой стороны не чинится. Ядро присылает это один
     * раз, пока счёт не начнётся заново; [notice] — готовый текст (§14).
     */
    data class PeerCannotHearUs(val chatId: ByteArray, val notice: String) : AppEvent

    /** Компаньон: связь с телефоном оборвалась посреди выгрузки файлов — ждёт. */
    data object UploadPaused : AppEvent
    /** Компаньон: выгрузка продолжилась; [done] файлов из [total] уже у телефона. */
    data class UploadResumed(val done: Int, val total: Int) : AppEvent
    /** Компаньон: всё выгружено, телефон отправил сообщение. */
    data object UploadFinished : AppEvent

    /** Текст §14, который показывается дословно (`HonestNotice`). */
    data class Notice(val text: String) : AppEvent

    /** Вложения больше нет: от него отказались — строку убрать, сообщение остаётся. */
    data class FileGone(val fileId: ByteArray) : AppEvent

    /** Выбор об уведомлениях чата сменился (ответ ядра на setChatNotify). */
    data class ChatNotifyChanged(val chatId: ByteArray) : AppEvent

    /** Почтовый сервер назвал свои пределы — состояние экрана почты. */
    data object MailLimitsChanged : AppEvent

    /**
     * Компаньон и телефон говорят разными версиями провода. Приходит
     * только при расхождении; [theirs] `null` — телефон старше вопроса.
     */
    data class WireMismatch(val theirs: UInt?, val ours: UInt) : AppEvent
}
