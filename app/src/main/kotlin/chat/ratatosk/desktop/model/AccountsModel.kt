package chat.ratatosk.desktop.model

import chat.ratatosk.desktop.core.RatatoskCore
import chat.ratatosk.desktop.data.SettingsRepository
import chat.ratatosk.desktop.ui.AccountItem
import chat.ratatosk.desktop.util.AppDirs
import chat.ratatosk.desktop.util.Log
import chat.ratatosk.desktop.util.SecretStore
import chat.ratatosk.desktop.util.toHexString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import chat.ratatosk.desktop.ui.Strings
import org.ratatosk.core.FfiAccount
import org.ratatosk.core.honestNotices
import java.io.File

interface AccountsApi {
    val availableAccounts: StateFlow<List<FfiAccount>>
    val companionPairings: StateFlow<List<SettingsRepository.CompanionPairing>>
    val allAccounts: StateFlow<List<AccountItem>>
    val selectedAccount: StateFlow<FfiAccount?>
    val isCreatingNewAccount: StateFlow<Boolean>
    val honestNotices: StateFlow<List<String>>
    val secretStoreAvailable: StateFlow<Boolean?>
    val isFindingHidden: StateFlow<Boolean>
    /** Идёт открытие аккаунта: Argon2id считается заметные секунды. */
    val isOpening: StateFlow<Boolean>
    /**
     * Тихая попытка открыть выбранный аккаунт не удалась — нужен PIN.
     * Пока `false`, спрашивать нечего: у аккаунта без PIN или открываемого
     * секретом устройства поле было бы вопросом о том, чего нет.
     */
    val pinRequired: StateFlow<Boolean>
    val accountExists: StateFlow<Boolean>
    fun refreshAccounts()
    fun findHiddenAccount(pin: String, onFound: (ByteArray) -> Unit, onNotFound: () -> Unit)
    fun initialize(label: String, pin: String?, displayName: String, bindToDevice: Boolean = false)
    fun unlock(account: FfiAccount, pin: String?)
    /** Найденный скрытый аккаунт открывается тем же PIN — второй раз не спрашиваем. */
    fun openHidden(id: ByteArray, pin: String)
    fun logout()
    /**
     * Какой аккаунт был открыт в этом запуске до выхода (hex id); `null` —
     * не было. Открыть после него другой — это переключение, и о нём ядро
     * велит сказать до (accountSwitchNotice).
     */
    val previousAccountId: StateFlow<String?>
    fun selectAccount(account: FfiAccount?)
    fun setCreatingNewAccount(creating: Boolean)
    fun openCompanionPairing(pairing: SettingsRepository.CompanionPairing)
    fun initializeCompanion(
        uri: String,
        useCache: Boolean,
        deviceId: String? = null,
        /** `null` — порт выберет система: телефон узнаёт его из маяка. */
        port: Int? = null,
        /** Адрес телефона вида `192.168.1.5:41234`; нужен там, где mDNS молчит. */
        peerAddr: String? = null,
        /** Поднять свой onion: работает вне общей сети, но подъём долгий. */
        useTor: Boolean = false,
    )
    fun removeCompanionPairing(deviceId: String)
    /**
     * Стирает аккаунт: файлы — ядром, свои записи и секрет устройства — сами.
     * Открытый аккаунт стереть нельзя: это проверяет ядро.
     */
    fun wipeAccount(account: FfiAccount)
    /** Хранится ли снимок переписки этого второго экрана на диске. */
    val companionCacheEnabled: StateFlow<Boolean>
    /**
     * Включить или выключить снимок переписки. Выключение стирает файл
     * средствами ядра; включить можно только когда ссылка сопряжения лежит
     * в хранилище ОС — без неё снимок было бы нечем открыть в другой раз.
     */
    fun setCompanionCache(enabled: Boolean)
}

/** Что происходит с сессией после того, как аккаунт открыт или закрыт. */
interface SessionLifecycle {
    fun startClientSession()
    fun startCompanionSession()
    fun endSession()
}

/** Аккаунты и сопряжения: выбор, создание, разблокировка, выход. */
class AccountsModel(
    session: SessionContext,
    private val lifecycle: SessionLifecycle,
) : FeatureModel(session), AccountsApi {
    private val settings = session.settings

    private val _availableAccounts = MutableStateFlow<List<FfiAccount>>(emptyList())
    override val availableAccounts = _availableAccounts.asStateFlow()

    override val companionPairings = settings.companionPairings
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val allAccounts: StateFlow<List<AccountItem>> = combine(_availableAccounts, companionPairings) { local, companion ->
        local.map { AccountItem.Local(it) } + companion.map { AccountItem.Companion(it) }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedAccount = MutableStateFlow<FfiAccount?>(null)
    override val selectedAccount = _selectedAccount.asStateFlow()

    private val _isCreatingNewAccount = MutableStateFlow(false)
    override val isCreatingNewAccount = _isCreatingNewAccount.asStateFlow()

    private val _honestNotices = MutableStateFlow<List<String>>(emptyList())
    override val honestNotices = _honestNotices.asStateFlow()

    /** Есть ли системное хранилище секретов; `null` — ещё проверяем. */
    private val _secretStoreAvailable = MutableStateFlow<Boolean?>(null)
    override val secretStoreAvailable = _secretStoreAvailable.asStateFlow()

    private val _isFindingHidden = MutableStateFlow(false)
    override val isFindingHidden = _isFindingHidden.asStateFlow()

    private val _accountExists = MutableStateFlow(false)
    override val accountExists: StateFlow<Boolean> = _accountExists.asStateFlow()

    private val _isOpening = MutableStateFlow(false)
    override val isOpening: StateFlow<Boolean> = _isOpening.asStateFlow()

    private val _pinRequired = MutableStateFlow(false)
    override val pinRequired: StateFlow<Boolean> = _pinRequired.asStateFlow()

    init {
        // Хранилище секретов может спросить пароль связки ключей — не на UI-потоке.
        scope.launch(Dispatchers.IO) {
            val store = SecretStore.system
            _secretStoreAvailable.value = store.isAvailable
            val remaining = settings.migratePairingSecrets(store)
            if (remaining > 0) Log.w(TAG, "$remaining companion pairing(s) kept in settings: no secret store")
        }

        scope.launch {
            try {
                // Журнал ядра — до открытия хранилища: подписчик ставится один раз на процесс.
                chat.ratatosk.desktop.util.CoreLog.start(settings.coreLogEnabled.first())
                RatatoskCore.initializeRegistry()
                refreshAccounts()
                // Тот, кого открывали в прошлый раз, — сразу: у аккаунта без PIN
                // это открывает переписку, у остальных просит PIN на его экране.
                val last = settings.lastAccountId.first()
                _availableAccounts.value.find { it.id.toHexString() == last }?.let { selectAccount(it) }
            } catch (e: Exception) {
                session._error.value = Strings.REGISTRY_FAILED.format(e.message ?: "")
            }
        }

        RatatoskCore.safeCall { honestNotices() }
            .onSuccess { _honestNotices.value = it }
            .onFailure { session._error.value = Strings.CORE_UNAVAILABLE.format(it.message ?: "") }
    }

    override fun refreshAccounts() {
        _availableAccounts.value = RatatoskCore.listAccounts()
    }

    override fun findHiddenAccount(pin: String, onFound: (ByteArray) -> Unit, onNotFound: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            _isFindingHidden.value = true
            try {
                val id = RatatoskCore.findHidden(pin)
                scope.launch {
                    if (id != null) onFound(id) else onNotFound()
                }
            } catch (e: Exception) {
                scope.launch { onNotFound() }
            } finally {
                _isFindingHidden.value = false
            }
        }
    }

    /**
     * Заводит аккаунт и открывает его.
     *
     * [bindToDevice] — открывать базу ещё и секретом устройства: 32 случайных
     * байта в хранилище ОС. Файл базы без этой машины тогда не открывается
     * ни с PIN, ни без; но и потеря хранилища (переустановка системы, сброс
     * связки ключей) — потеря переписки (FFI.md, «Чем открывается база»).
     * Выбирается один раз, при создании.
     */
    override fun initialize(label: String, pin: String?, displayName: String, bindToDevice: Boolean) {
        scope.launch(Dispatchers.IO) {
            _isOpening.value = true
            try {
                val account = RatatoskCore.createAccount(label)
                val idHex = account.id.toHexString()
                val deviceKey = if (bindToDevice) {
                    val secret = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                    val store = SecretStore.system
                    // Сначала сохранить, потом открыть: база, заведённая ключом,
                    // который не удалось записать, не откроется больше никогда.
                    if (!store.isAvailable || !store.put(SecretStore.DEVICE_KEY_PREFIX + idHex, secret)) {
                        throw IllegalStateException("System secret store is unavailable")
                    }
                    settings.setDeviceBound(idHex, true)
                    secret
                } else null
                RatatoskCore.initialize(account.id, pin, deviceKey, displayName)
                settings.registerAccount(idHex, displayName)
                settings.setLastAccountId(idHex)
                withContext(Dispatchers.Main) {
                    session._isInitialized.value = true
                    session._activeAccountId.value = idHex
                    lifecycle.startClientSession()
                    refreshAccounts()
                    session._error.value = null
                }
            } catch (e: Exception) {
                session._error.value = Strings.ACCOUNT_CREATE_FAILED.format(e.message ?: "")
            } finally {
                _isOpening.value = false
            }
        }
    }

    override fun unlock(account: FfiAccount, pin: String?) = openAccount(account, pin, silent = false)

    override fun openHidden(id: ByteArray, pin: String) {
        val account = FfiAccount(id, Strings.HIDDEN_ACCOUNT, 0UL)
        _selectedAccount.value = account
        openAccount(account, pin, silent = false)
    }

    /**
     * Открывает аккаунт.
     *
     * @param silent попытка «а вдруг PIN не нужен»: её неудача — не ошибка,
     *   а ответ «спросить PIN», и говорить о ней человеку нечего.
     */
    private fun openAccount(account: FfiAccount, pin: String?, silent: Boolean) {
        scope.launch(Dispatchers.IO) {
            _isOpening.value = true
            try {
                val idHex = account.id.toHexString()
                val savedName = settings.getDisplayName(idHex).firstOrNull() ?: account.label
                val deviceKey = if (settings.isDeviceBound(idHex).first()) {
                    SecretStore.system.get(SecretStore.DEVICE_KEY_PREFIX + idHex)
                        ?: throw IllegalStateException(
                            "This account is bound to this computer, but its secret is not available in the system secret store"
                        )
                } else null
                RatatoskCore.initialize(account.id, pin, deviceKey, savedName)
                settings.setLastAccountId(idHex)
                // Открылся без PIN — в следующий раз и спрашивать не будем.
                settings.setNeedsPinHint(idHex, pin != null)
                withContext(Dispatchers.Main) {
                    session._isInitialized.value = true
                    session._activeAccountId.value = idHex
                    _pinRequired.value = false
                    lifecycle.startClientSession()
                    session._error.value = null
                }
            } catch (e: Exception) {
                if (silent) {
                    // Не подошло — значит PIN всё-таки есть. Это не ошибка.
                    Log.d(TAG, "silent open needs a PIN")
                    settings.setNeedsPinHint(account.id.toHexString(), true)
                    withContext(Dispatchers.Main) { _pinRequired.value = true }
                } else {
                    session._error.value = e.message?.takeIf { it.isNotBlank() } ?: Strings.ACCOUNT_OPEN_FAILED
                }
            } finally {
                _isOpening.value = false
            }
        }
    }

    private val _previousAccountId = MutableStateFlow<String?>(null)
    override val previousAccountId: StateFlow<String?> = _previousAccountId.asStateFlow()

    override fun logout() {
        session.activeAccountId.value?.let { _previousAccountId.value = it }
        lifecycle.endSession()
    }

    override fun selectAccount(account: FfiAccount?) {
        _selectedAccount.value = account
        _pinRequired.value = false
        if (account == null) {
            _isCreatingNewAccount.value = false
            return
        }
        // Спрашивать PIN у аккаунта, у которого его нет, — вопрос о том, чего
        // нет. Пробуем открыть молча; поле появится, только если не вышло.
        // Подсказка из настроек избавляет от бессмысленного счёта Argon2id
        // там, где PIN уже спрашивали в прошлый раз.
        session._error.value = null
        scope.launch {
            if (settings.needsPinHint(account.id.toHexString()).first()) _pinRequired.value = true
            else openAccount(account, pin = null, silent = true)
        }
    }

    override fun setCreatingNewAccount(creating: Boolean) {
        _isCreatingNewAccount.value = creating
        if (creating) {
            _selectedAccount.value = null
        }
    }

    /** Открыть сохранённое сопряжение: ссылка — из хранилища секретов. */
    override fun openCompanionPairing(pairing: SettingsRepository.CompanionPairing) {
        scope.launch(Dispatchers.IO) {
            val uri = pairing.legacyInviteUri
                ?: SecretStore.system.get(SecretStore.PAIRING_PREFIX + pairing.deviceId)?.toString(Charsets.UTF_8)
            if (uri == null) {
                session._error.value = Strings.PAIRING_LINK_MISSING
                return@launch
            }
            initializeCompanion(uri, pairing.useCache, pairing.deviceId, useTor = pairing.useTor)
        }
    }

    override fun initializeCompanion(
        uri: String,
        useCache: Boolean,
        deviceId: String?,
        port: Int?,
        peerAddr: String?,
        useTor: Boolean,
    ) {
        scope.launch(Dispatchers.IO) {
            try {
                val baseDir = File(AppDirs.getBaseDir(), "companions")
                baseDir.mkdirs()

                // Кэш сопряжения, которое уже знаем, — в его собственном файле.
                val initialCachePath = if (useCache && deviceId != null) {
                    File(baseDir, "$deviceId.db").absolutePath
                } else null

                // Каталог состояния onion — свой у каждой ссылки и постоянный:
                // адрес выводится из секрета сопряжения, а arti держит там
                // состояние сети; одноразовый каталог означал бы полный
                // bootstrap на каждый запуск (FFI, `tor_dir`).
                val torDir = if (useTor) {
                    File(baseDir, "tor-" + digestOf(uri)).apply { mkdirs() }.absolutePath
                } else null

                val companion = RatatoskCore.initializeCompanion(
                    uri,
                    (port ?: 0).toUShort(),
                    peerAddr?.trim()?.takeIf { it.isNotEmpty() },
                    initialCachePath,
                    torDir,
                )

                val actualDeviceId = companion.deviceId().toHexString()
                val phoneName = companion.phoneName()

                // Запомнить сопряжение можно только вместе со ссылкой, а ссылке
                // место в хранилище ОС. Без него — не запоминаем вовсе (и кэш не
                // пишем: без ссылки открыть его в следующий раз будет нечем).
                val store = SecretStore.system
                if (useCache && store.isAvailable && store.put(SecretStore.PAIRING_PREFIX + actualDeviceId, uri.toByteArray())) {
                    val finalCachePath = File(baseDir, "$actualDeviceId.db").absolutePath
                    if (initialCachePath == null) {
                        companion.setCachePath(finalCachePath)
                    }
                    settings.saveCompanionPairing(
                        SettingsRepository.CompanionPairing(actualDeviceId, phoneName, true, useTor = useTor)
                    )
                }

                withContext(Dispatchers.Main) {
                    session._activeAccountId.value = actualDeviceId
                    session._isInitialized.value = true
                    session._isCompanionMode.value = true
                    lifecycle.startCompanionSession()
                    session._error.value = null
                }
            } catch (e: Exception) {
                session._error.value = Strings.COMPANION_LINK_FAILED.format(e.message ?: "")
            }
        }
    }

    /** Короткая метка ссылки — только для имени каталога: одна ссылка, один каталог. */
    private fun digestOf(uri: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(uri.toByteArray())
            .toHexString()
            .take(16)

    override val companionCacheEnabled = combine(companionPairings, session.activeAccountId) { pairings, id ->
        id != null && pairings.any { it.deviceId == id && it.useCache }
    }.stateIn(scope, SharingStarted.Eagerly, false)

    override fun setCompanionCache(enabled: Boolean) {
        val deviceId = session.activeAccountId.value ?: return
        val backend = session.backend ?: return
        scope.launch(Dispatchers.IO) {
            try {
                if (!enabled) {
                    // Стирает файл само ядро: путь `null` — «не класть никуда».
                    backend.setCachePath(null)
                    val known = settings.companionPairings.first().find { it.deviceId == deviceId }
                    if (known != null) settings.saveCompanionPairing(known.copy(useCache = false))
                    return@launch
                }
                val store = SecretStore.system
                val hasLink = store.isAvailable && store.get(SecretStore.PAIRING_PREFIX + deviceId) != null
                if (!hasLink) {
                    // Снимок без ссылки — файл, который нечем открыть.
                    session._error.value = Strings.COMPANION_CACHE_NEEDS_LINK
                    return@launch
                }
                val dir = File(AppDirs.getBaseDir(), "companions").apply { mkdirs() }
                backend.setCachePath(File(dir, "$deviceId.db").absolutePath)
                val known = settings.companionPairings.first().find { it.deviceId == deviceId }
                val phoneName = known?.phoneName ?: ""
                settings.saveCompanionPairing(
                    (known ?: SettingsRepository.CompanionPairing(deviceId, phoneName, true)).copy(useCache = true)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to switch companion cache", e)
                session._error.value = Strings.COMPANION_CACHE_FAILED
            }
        }
    }

    override fun wipeAccount(account: FfiAccount) {
        val idHex = account.id.toHexString()
        scope.launch(Dispatchers.IO) {
            try {
                RatatoskCore.wipeAccount(account.id)
                // Секрет устройства без аккаунта — мусор в связке ключей.
                SecretStore.system.delete(SecretStore.DEVICE_KEY_PREFIX + idHex)
                settings.forgetAccount(idHex)
                withContext(Dispatchers.Main) {
                    if (_selectedAccount.value?.id?.contentEquals(account.id) == true) _selectedAccount.value = null
                    session._error.value = null
                }
                refreshAccounts()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to wipe account", e)
                session._error.value = Strings.ACCOUNT_DELETE_FAILED
            }
        }
    }

    override fun removeCompanionPairing(deviceId: String) {
        scope.launch(Dispatchers.IO) {
            settings.removeCompanionPairing(deviceId)
            SecretStore.system.delete(SecretStore.PAIRING_PREFIX + deviceId)
        }
    }

    override fun reset() {
        _selectedAccount.value = null
        _isCreatingNewAccount.value = false
    }

    private companion object {
        const val TAG = "AccountsModel"
    }
}
