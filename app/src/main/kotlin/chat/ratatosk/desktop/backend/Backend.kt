package chat.ratatosk.desktop.backend

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharedFlow
import org.ratatosk.core.FfiFile
import java.io.File

/**
 * Открытый аккаунт: полный клиент ([ClientBackend]) или второй экран
 * телефона ([CompanionBackend]).
 *
 * Здесь только то, что умеют оба. Возможности полного клиента (поиск,
 * сверка, транспорты, автоприём…) — у [ClientBackend.client], и модель,
 * которой они нужны, берёт их явно; в режиме компаньона их просто нет.
 *
 * Все команды блокирующие (FFI) и бросают исключения — звать не на UI-потоке.
 * Результаты запросов и всё, что случилось с аккаунтом, приходят в [events].
 */
/**
 * Как телефону найти этот второй экран, если mDNS молчит (гостевой Wi-Fi,
 * VPN): порт и ключ вводят на телефоне руками (`DESKTOP.md`, §13.4).
 */
class CompanionEndpoint(val port: Int, val ikHex: String)

interface Backend {
    val events: SharedFlow<AppEvent>
    val isCompanion: Boolean

    /** Порт и ключ для ручного ввода на телефоне; у полного клиента — `null`. */
    fun companionEndpoint(): CompanionEndpoint? = null

    /**
     * Куда класть снимок переписки; `null` — не класть и стереть уже
     * лежащее. Только у второго экрана — у полного клиента своя база.
     */
    fun setCachePath(path: String?) {}

    /** Начать переводить события ядра в [events]. Подписаться на [events] — до этого. */
    fun start(scope: CoroutineScope)

    /** Перестать слушать ядро. Сам аккаунт закрывает `RatatoskCore.logout()`. */
    fun close()

    // --- Чаты и лица ------------------------------------------------------
    fun requestChats()
    fun requestAvatar(chatId: ByteArray?)
    fun setMyAvatar(bytes: ByteArray?)
    fun addSharedContact(msgId: ByteArray)
    /** Послать в [chatId] карточку человека из [whoChatId]; `null` — свою. */
    fun shareContact(chatId: ByteArray, whoChatId: ByteArray?)

    // --- Группы (§11) ------------------------------------------------------
    // Предупреждения §11.4–11.5 (groupJoinNotice, evictionNotice, leaveNotice,
    // ownerLeaveNotice) показывает окно **до** вызова — телефон и ядро за этим
    // не следят и следить не могут (DESKTOP.md, «Группы»).

    /** Ответ — [AppEvent.GroupCreated] и новый список чатов. */
    fun createGroup(title: String)
    fun renameGroup(chatId: ByteArray, title: String)
    /** Позвать может любой участник; позванный обязан быть контактом. */
    fun inviteToGroup(chatId: ByteArray, memberChatId: ByteArray)
    /** Только создатель; себя исключить нельзя. */
    fun evictFromGroup(chatId: ByteArray, memberChatId: ByteArray)
    fun leaveGroup(chatId: ByteArray)
    fun setGroupAvatar(chatId: ByteArray, bytes: ByteArray?)
    /** Ответ — [AppEvent.MembersLoaded]. */
    fun requestMembers(chatId: ByteArray)

    // --- Переписка --------------------------------------------------------
    fun requestHistory(chatId: ByteArray, limit: UInt)

    /**
     * Окно сообщений **перед** названным — листание назад.
     *
     * Якорь — `msg_id` того, что сейчас первое в списке: клиент его уже
     * знает. Ответ приходит [AppEvent.OlderHistoryLoaded]; пустой список
     * означает начало переписки либо что якоря больше нет.
     *
     * У второго экрана листания нет: телефон отвечает целым окном,
     * и подмешивать его к дописанному сверху нечем.
     */
    fun requestOlderHistory(chatId: ByteArray, before: ByteArray, limit: UInt) {}

    /**
     * Предпросмотр канала по ссылке (§10.3, шаг 5).
     *
     * Ответ — [AppEvent.ChannelPreviewed]; ответа может и не быть,
     * и это не отказ (§10.5). Перед вызовом окно обязано показать
     * `channel_preview_notice`: владелец узнает, что кем-то
     * интересуются, даже если человек потом откажется.
     */
    fun previewChannel(uri: String) {}
    /** Чат открыт на экране. */
    fun chatOpened(chatId: ByteArray)
    fun sendText(chatId: ByteArray, text: String)
    fun sendFiles(chatId: ByteArray, files: List<File>, text: String)
    /**
     * Передумать отправлять файлы, пока они выгружаются на телефон (компаньон).
     * У полного клиента выгрузки нет — и отменять нечего.
     */
    fun cancelSend() {}
    fun reply(chatId: ByteArray, replyTo: ByteArray, text: String)
    fun editMessage(chatId: ByteArray, msgId: ByteArray, text: String)
    fun deleteMessages(chatId: ByteArray, msgIds: List<ByteArray>)
    fun retractMessages(chatId: ByteArray, msgIds: List<ByteArray>)
    fun forwardMessages(chatId: ByteArray, msgIds: List<ByteArray>)
    fun setReaction(chatId: ByteArray, msgId: ByteArray, emoji: String?)
    fun markRead(chatId: ByteArray, upTo: ByteArray)
    fun clearChat(chatId: ByteArray)

    // --- Вложения ---------------------------------------------------------
    fun acceptFile(chatId: ByteArray, fileId: ByteArray)
    fun declineFile(chatId: ByteArray, fileId: ByteArray)
    /**
     * Перестать качать входящий файл, не отказываясь от него: приехавшее
     * остаётся, предложение живёт, и `acceptFile` продолжит с того же места
     * (`FFI` о `pause_file`). Это не отказ — путать их нельзя.
     */
    fun pauseFile(chatId: ByteArray, fileId: ByteArray)
    fun requestPreview(fileId: ByteArray)

    /**
     * Сохранить расшифрованное вложение в [destination] и вернуться, когда
     * файл лежит на месте целиком. Отмена корутины отменяет сохранение.
     */
    suspend fun saveFile(file: FfiFile, destination: File)
}
