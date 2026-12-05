package chat.ratatosk.desktop.model

import chat.ratatosk.desktop.backend.AppEvent
import chat.ratatosk.desktop.ui.Strings
import chat.ratatosk.desktop.util.MessagePreview
import chat.ratatosk.desktop.util.newForeignReactions
import chat.ratatosk.desktop.util.reactionToAnnounce
import chat.ratatosk.desktop.util.toHexString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.ratatosk.core.FfiMessage

/**
 * Что показать системным уведомлением. [key] — одно уведомление на ключ:
 * новое с тем же ключом заменяет прежнее.
 */
data class NotificationRequest(
    val key: String,
    val title: String,
    val body: String,
    val chatId: ByteArray,
    val msgId: ByteArray?,
)

interface NotificationsApi {
    val notificationRequests: SharedFlow<NotificationRequest>
    /** Ключи уведомлений, которые пора убрать: человек открыл этот чат. */
    val notificationDismissals: SharedFlow<String>
    fun setWindowFocused(focused: Boolean)
    /** Окно в фокусе — для «прочитано» и тишины уведомлений. */
    val isWindowFocused: StateFlow<Boolean>

    /**
     * Выбор человека об уведомлениях по чатам (hex `chatId`), только у полного
     * клиента — у компаньона выбор держит телефон. Нет записи — не спрашивали.
     */
    val chatNotify: StateFlow<Map<String, org.ratatosk.core.FfiNotify>>
    /** Замолчать о чате до [untilMs] (0 — пока не включат) или снова говорить. */
    fun setChatNotify(chatId: ByteArray, silent: Boolean, untilMs: Long = 0)
}

/**
 * Решает, о чём уведомлять и какими словами; показывает — окно приложения.
 *
 * Молчим, только когда человек и так это видит: окно в фокусе **и** открыт
 * именно этот чат. Одно уведомление на чат, новое заменяет прежнее с «+N ещё».
 */
class NotificationsModel(
    session: SessionContext,
    private val contacts: ContactsModel,
    private val groups: GroupsModel,
    private val chats: ChatsModel,
) : FeatureModel(session), NotificationsApi {
    private val _requests = MutableSharedFlow<NotificationRequest>(extraBufferCapacity = 32)
    override val notificationRequests = _requests.asSharedFlow()

    private val _dismissals = MutableSharedFlow<String>(extraBufferCapacity = 32)
    override val notificationDismissals = _dismissals.asSharedFlow()

    private val _isWindowFocused = MutableStateFlow(false)
    override val isWindowFocused: StateFlow<Boolean> = _isWindowFocused.asStateFlow()

    private val windowFocused: Boolean get() = _isWindowFocused.value

    /** О чём уже сказали: события могут прийти повторно (replay шины ядра). */
    private val announced = object : LinkedHashMap<String, Unit>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 256
    }

    /** Сколько непоказанных сообщений в уведомлении чата. */
    private val pendingByChat = HashMap<String, Int>()

    /**
     * Компаньон: последние известные сообщения и их реакции — автора реакции
     * в событии нет, «новая ли» узнаётся сравнением с прошлым списком.
     */
    private val reactionsByMsg = object : LinkedHashMap<String, List<Pair<String, Boolean>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Pair<String, Boolean>>>?) = size > 2000
    }
    private val messagesById = object : LinkedHashMap<String, FfiMessage>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FfiMessage>?) = size > 2000
    }

    init {
        chats.activeChatIdFlow.onEach { dismissIfSeen() }.launchIn(scope)
        groups.groups.onEach { announceOpenedChannels(it) }.launchIn(scope)
    }

    private val _chatNotify = MutableStateFlow<Map<String, org.ratatosk.core.FfiNotify>>(emptyMap())
    override val chatNotify: StateFlow<Map<String, org.ratatosk.core.FfiNotify>> = _chatNotify.asStateFlow()

    private fun loadChatNotify(chatIds: List<ByteArray>) {
        session.clientIo { client ->
            val loaded = chatIds.mapNotNull { id ->
                runCatching { id.toHexString() to client.chatNotify(id) }.getOrNull()
            }.toMap()
            _chatNotify.value = loaded
        }
    }

    override fun setChatNotify(chatId: ByteArray, silent: Boolean, untilMs: Long) {
        session.clientIo("Failed to set chat notifications") { client ->
            client.setChatNotify(chatId, silent, untilMs.toULong())
            val now = client.chatNotify(chatId)
            val hex = chatId.toHexString()
            _chatNotify.value = _chatNotify.value + (hex to now)
        }
    }

    /**
     * Молчать ли о чате сейчас. Считает ядро: срок кончается сам, и вычитать
     * даты здесь значило бы второе место для одного правила (§13.3).
     */
    private fun silentNow(chatId: ByteArray): Boolean {
        val client = session.client ?: return false
        return runCatching { !client.chatNotify(chatId).speaksNow }.getOrDefault(false)
    }

    override fun setWindowFocused(focused: Boolean) {
        _isWindowFocused.value = focused
        dismissIfSeen()
    }

    private fun isSeen(chatId: ByteArray): Boolean =
        windowFocused && chats.activeChatIdFlow.value?.contentEquals(chatId) == true

    private fun dismissIfSeen() {
        val chatId = chats.activeChatIdFlow.value ?: return
        if (!windowFocused) return
        val hex = chatId.toHexString()
        synchronized(pendingByChat) { pendingByChat.remove(hex) }
        _dismissals.tryEmit(chatKey(hex))
        _dismissals.tryEmit(reactionKey(hex))
    }

    /**
     * Показывать ли имя и текст — прямо из настроек: у потоков модели настроек
     * без открытого экрана нет подписчика, и значение в них не обновляется.
     */
    private suspend fun privacy(): Pair<Boolean, Boolean> {
        val id = session.activeAccountId.value ?: return true to true
        return session.settings.getNotificationsShowName(id).first() to session.settings.getNotificationsShowText(id).first()
    }

    private fun firstTime(key: String): Boolean = synchronized(announced) { announced.put(key, Unit) == null }

    override fun onEvent(event: AppEvent) {
        when (event) {
            is AppEvent.HistoryLoaded -> synchronized(reactionsByMsg) {
                event.messages.forEach { remember(it) }
            }
            is AppEvent.MessageArrived -> onMessage(event)
            is AppEvent.ReactionsChanged -> onReactions(event)
            is AppEvent.ChannelRequested -> onChannelRequest(event)
            is AppEvent.ChatNotifyChanged -> session.clientIo { client ->
                val now = runCatching { client.chatNotify(event.chatId) }.getOrNull() ?: return@clientIo
                _chatNotify.value = _chatNotify.value + (event.chatId.toHexString() to now)
            }
            is AppEvent.ChatsLoaded -> if (session.client != null) {
                loadChatNotify(event.chats.map { it.chatId } + event.groups.map { it.chatId })
            }
            else -> {}
        }
    }

    private fun remember(msg: FfiMessage) {
        val hex = msg.msgId.toHexString()
        messagesById[hex] = msg
        reactionsByMsg[hex] = msg.reactions.map { it.emoji to it.mine }
    }

    private fun onMessage(event: AppEvent.MessageArrived) {
        event.message?.let { synchronized(reactionsByMsg) { remember(it) } }
        if (isSeen(event.chatId)) return
        if (!firstTime("msg:" + event.msgId.toHexString())) return

        scope.launch(Dispatchers.IO) {
            val msg = event.message ?: runCatching { session.client?.message(event.msgId) }.getOrNull()
            if (msg?.mine == true) return@launch
            if (isSeen(event.chatId)) return@launch
            if (silentNow(event.chatId)) return@launch

            val hex = event.chatId.toHexString()
            val count = synchronized(pendingByChat) { (pendingByChat[hex] ?: 0).plus(1).also { pendingByChat[hex] = it } }
            val (showName, showText) = privacy()

            val group = groups.getGroup(event.chatId)
            val title = if (showName) chatTitle(event.chatId) else Strings.APP_NAME
            var body = if (showText && msg != null) {
                val preview = MessagePreview.of(msg)
                // В группе без имени автора текст непонятно чей.
                if (group != null && showName && !msg.author.isNullOrBlank()) "${msg.author}: $preview" else preview
            } else {
                Strings.NOTIFY_NEW_MESSAGE
            }
            if (count > 1) body = Strings.NOTIFY_MORE.format(body, count - 1)

            _requests.tryEmit(NotificationRequest(chatKey(hex), title, body, event.chatId, event.msgId))
        }
    }

    /**
     * Кто-то просится в канал по приглашению (§10.4).
     *
     * Сказать надо: заявка ждёт владельца сколько угодно, а отказа как
     * ответа §10.4 не знает — не заметивший её молча отказывает, и
     * просящий не узнает даже этого.
     *
     * Имя — по той же настройке, что и у сообщений: карточка просящего
     * у нас уже есть, но выносить её в уведомление, когда человек просил
     * имён не показывать, нельзя.
     *
     * Выключенные уведомления чата заявку **не** глушат: она ждёт ответа,
     * и незамеченная молча становится отказом.
     */
    private fun onChannelRequest(event: AppEvent.ChannelRequested) {
        val hex = event.chatId.toHexString()
        if (isSeen(event.chatId)) return

        scope.launch(Dispatchers.IO) {
            val (showName, _) = privacy()
            val body = if (showName) {
                val client = session.client
                val who = runCatching {
                    client?.channelRequests(event.chatId)
                        ?.firstOrNull { it.who.contentEquals(event.who) }?.name
                }.getOrNull()
                val title = groups.getGroup(event.chatId)?.title?.takeIf { it.isNotBlank() }
                if (who != null && title != null) {
                    Strings.CHANNEL_REQUEST_NOTIFY.format(who, title)
                } else {
                    Strings.CHANNEL_REQUEST_NOTIFY_PLAIN
                }
            } else {
                Strings.CHANNEL_REQUEST_NOTIFY_PLAIN
            }

            // Один ключ на канал: вторая заявка заменяет уведомление,
            // а не копится рядом с первым.
            _requests.tryEmit(
                NotificationRequest(
                    key = "channel-request:$hex",
                    title = Strings.CHANNEL_REQUEST_NOTIFY_TITLE,
                    body = body,
                    chatId = event.chatId,
                    msgId = null,
                )
            )
        }
    }

    /**
     * Канал, которого ждали, открылся (§10.5).
     *
     * «Открылся» — это состояние, а не событие: ядро о переходе не
     * рассказывает, поэтому смотрим на сами каналы — у спрошенного
     * пропало расписание ожидания. Сказали — просьбу сняли: второй раз
     * об этом же канале говорить незачем.
     */
    private suspend fun announceOpenedChannels(groups: List<chat.ratatosk.desktop.backend.Group>) {
        val asked = session.settings.channelsToAnnounce.first()
        if (asked.isEmpty()) return

        groups.forEach { group ->
            val hex = group.chatId.toHexString()
            if (hex !in asked) return@forEach
            val channel = group.channel ?: return@forEach
            if (channel.waiting != null) return@forEach

            session.settings.announceChannelWhenOpen(hex, false)
            // Человек смотрит прямо на этот канал: полоска ожидания у него
            // и так пропала, уведомление было бы шумом.
            if (isSeen(group.chatId)) return@forEach

            val (showName, _) = privacy()
            val body = if (showName && group.title.isNotBlank()) {
                Strings.CHANNEL_OPENED_BODY.format(group.title)
            } else {
                Strings.CHANNEL_OPENED_BODY_PLAIN
            }
            _requests.tryEmit(
                NotificationRequest(
                    key = "channel-open:$hex",
                    title = Strings.CHANNEL_OPENED_TITLE,
                    body = body,
                    chatId = group.chatId,
                    msgId = null,
                )
            )
        }
    }

    private fun onReactions(event: AppEvent.ReactionsChanged) {
        val msgHex = event.msgId.toHexString()
        val authorIk = event.authorIk
        if (authorIk != null) {
            // Полный клиент: смотрим в само сообщение, событие одно на постановку и снятие.
            scope.launch(Dispatchers.IO) {
                val client = session.client ?: return@launch
                val msg = runCatching { client.message(event.msgId) }.getOrNull() ?: return@launch
                val reaction = reactionToAnnounce(msg, authorIk) ?: return@launch
                if (!firstTime("reaction:$msgHex:${authorIk.toHexString()}:${reaction.emoji}")) return@launch
                val who = runCatching {
                    client.contacts().firstOrNull { it.peerIk.contentEquals(authorIk) }?.let { it.localName ?: it.displayName }
                        ?: client.groups().firstOrNull { it.chatId.contentEquals(event.chatId) }
                            ?.members?.firstOrNull { it.ik.contentEquals(authorIk) }?.name
                }.getOrNull()
                announceReaction(event.chatId, event.msgId, reaction.emoji, msg, who)
            }
            return
        }

        // Компаньон: новые чужие смайлики — по сравнению с тем, что было.
        val current = event.reactions ?: return
        val (previous, known) = synchronized(reactionsByMsg) {
            val prev = reactionsByMsg[msgHex]
            reactionsByMsg[msgHex] = current
            prev to messagesById[msgHex]
        }
        // Реакции на чужие сообщения — шум; на неизвестное нам — не угадываем.
        if (known?.mine != true) return
        val added = newForeignReactions(previous, current).lastOrNull() ?: return
        val msg = known
        scope.launch(Dispatchers.IO) { announceReaction(event.chatId, event.msgId, added, msg, who = null) }
    }

    private suspend fun announceReaction(chatId: ByteArray, msgId: ByteArray, emoji: String, msg: FfiMessage?, who: String?) {
        if (isSeen(chatId)) return
        if (silentNow(chatId)) return
        val (showName, showText) = privacy()
        // Автор реакции известен только полному клиенту; компаньону — название чата.
        val title = if (showName) who ?: chatTitle(chatId) else Strings.APP_NAME
        val body = if (showText && msg != null) {
            Strings.NOTIFY_REACTION_TO.format(emoji, MessagePreview.of(msg))
        } else {
            Strings.NOTIFY_REACTION.format(emoji)
        }
        _requests.tryEmit(NotificationRequest(reactionKey(chatId.toHexString()), title, body, chatId, msgId))
    }

    private fun chatTitle(chatId: ByteArray): String =
        groups.getGroup(chatId)?.title
            ?: contacts.getContactByChatId(chatId)?.let { it.localName ?: it.displayName }
            ?: Strings.APP_NAME

    private fun chatKey(hex: String) = "chat:$hex"
    private fun reactionKey(hex: String) = "reaction:$hex"

    override fun reset() {
        synchronized(pendingByChat) { pendingByChat.clear() }
        synchronized(reactionsByMsg) {
            reactionsByMsg.clear()
            messagesById.clear()
        }
        synchronized(announced) { announced.clear() }
        _chatNotify.value = emptyMap()
    }
}
