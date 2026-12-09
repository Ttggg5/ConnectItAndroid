package com.connectit.android.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.connectit.android.MainActivity
import com.connectit.android.R
import com.connectit.android.connection.ConnectionEngine
import com.connectit.android.connection.DeviceIdentity
import com.connectit.android.connection.PeerConnection
import com.connectit.android.connection.PendingSend
import com.connectit.android.connection.ResumeStore
import com.connectit.android.quicksend.ShareShortcuts
import com.connectit.android.discovery.NsdDiscoveryManager
import com.connectit.android.model.ConnectedPeer
import com.connectit.android.model.ConnectionRequest
import com.connectit.android.model.ConnectionRequestOutcome
import com.connectit.android.model.DiscoveredDevice
import com.connectit.android.model.FileTransferEnded
import com.connectit.android.model.FolderEntry
import com.connectit.android.model.FolderTransferEnded
import com.connectit.android.model.TransferDirection
import com.connectit.android.model.TransferEndReason
import com.connectit.android.model.TransferRecord
import com.connectit.android.repo.AppSettings
import com.connectit.android.repo.AppThemeMode
import com.connectit.android.repo.SettingsRepository
import com.connectit.android.screen.ScreenMirrorController
import com.connectit.android.screen.RemoteControlController
import com.connectit.android.screen.RemoteControlPhase
import com.connectit.android.screen.ProjectionPurpose
import com.connectit.android.screen.ScreenAudioFormat
import com.connectit.android.screen.ScreenMirrorState
import com.connectit.android.update.AppUpdater
import com.connectit.android.util.DownloadStorage
import com.connectit.android.util.NetworkUtils
import com.connectit.android.util.TransferRateTracker
import com.connectit.android.util.SafUtils
import com.connectit.android.video.HostManifestEntry
import com.connectit.android.video.PlaybackControlState
import com.connectit.android.video.VideoHostPages
import com.connectit.android.video.VideoHostServer
import com.connectit.android.video.VideoServerPlaybackOptions
import com.connectit.android.video.VideoSort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.random.Random

sealed interface ConnectionUiState {
    data object Idle : ConnectionUiState
    data class Connected(val peer: ConnectedPeer) : ConnectionUiState
}

/** 這台裝置目前是否正把自己的影片庫分享出去(見 [VideoHostServer])。 */
sealed interface VideoHostUiState {
    data object Idle : VideoHostUiState
    /** [url] 給其他裝置用瀏覽器觀看的網址(區網 IP + 連接埠),找不到區網 IP 時為 null。 */
    data class Running(val port: Int, val videoCount: Int, val folderName: String, val url: String? = null) : VideoHostUiState
}

/** 重新連上之前沒傳完的裝置:詢問要不要繼續傳送 [pending]。 */
data class ResumeOffer(val peerId: String, val peerName: String, val pending: PendingSend)

/** 主動連線失敗(被拒絕/沒回應/連不到),供畫面顯示對應原因與建議的說明對話框。 */
data class ConnectFailure(val deviceName: String, val outcome: ConnectionRequestOutcome)

/**
 * 主機端遙控面板的播放清單設定:決定影片庫的顯示順序與上一部/下一部/自動播放下一部要切到哪一部。
 * 對應 Windows 端遙控面板的排序下拉選單/隨機播放/自動播放下一部。[shuffleSeed] 讓同一輪隨機播放
 * 期間順序固定(每次重算結果都一樣),只有重新開啟隨機播放才換一組;[shuffleFirst](相對路徑)是這一輪
 * 隨機播放的起點,固定排第一、只洗其餘的(見 [VideoHostPages.displayOrder] 的 first 參數)。
 */
data class RemotePlaylistSettings(
    val sort: VideoSort = VideoSort.NAME_ASC,
    val shuffle: Boolean = VideoServerPlaybackOptions.DEFAULT_SHUFFLE,
    val shuffleSeed: Int = 0,
    val shuffleFirst: String? = null,
    val autoplayNext: Boolean = VideoServerPlaybackOptions.DEFAULT_AUTOPLAY_NEXT,
)


data class TransferUiState(
    val title: String,
    val statusText: String,
    val progress: Float,
    /** 「45%」這種百分比文字,還沒開始傳(等待對方接受)時為 null。 */
    val percentText: String? = null,
)

/**
 * 背景前景服務,對應 Windows 端「關閉視窗會隱藏到系統匣但持續在背景運作」的概念:
 * 持有裝置配對用的 mDNS 廣播/搜尋、TCP 監聽與連線交握/檔案傳輸(見 [ConnectionEngine]),
 * 以及影片伺服器的 mDNS 廣播/搜尋——這台裝置既可以搜尋、觀看其他裝置分享的影片庫,
 * 也可以把自己的影片庫分享出去給其他裝置觀看(見 [VideoHostServer])。
 *
 * UI(MainActivity/ViewModel)透過 [LocalBinder] 綁定,用這裡暴露的 StateFlow 觀察狀態、
 * 呼叫對應方法送出使用者的操作。
 */
class ConnectItService : LifecycleService() {

    inner class LocalBinder : Binder() {
        fun getService(): ConnectItService = this@ConnectItService
    }

    private val binder = LocalBinder()

    lateinit var settingsRepository: SettingsRepository
        private set

    /** 自我更新(設定頁的「軟體更新」);服務啟動後會自動檢查一次。 */
    lateinit var appUpdater: AppUpdater
        private set

    private lateinit var connectionEngine: ConnectionEngine
    private lateinit var deviceDiscovery: NsdDiscoveryManager
    private lateinit var videoDiscovery: NsdDiscoveryManager
    private lateinit var videoHostServer: VideoHostServer
    private lateinit var playbackControlState: PlaybackControlState

    /** 螢幕鏡像(分享/觀看/遠端操控),跑在配對連線上,見 [ScreenMirrorController]。 */
    lateinit var screenMirror: ScreenMirrorController
        private set

    /** 遙控器(不用開鏡像,只送媒體鍵/音量/簡報/快捷鍵),見 [RemoteControlController]。 */
    lateinit var remoteControl: RemoteControlController
        private set

    /** 目前前景服務宣告的類型:分享螢幕期間要多帶 mediaProjection,onStartCommand 重貼通知時也要沿用。 */
    @Volatile private var foregroundServiceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    /** 目前生效的設定快照,由 [onCreate] 裡的收集器持續更新,供不是 Compose 環境的內部邏輯
     * (通知開關、信任裝置比對、下載資料夾)同步讀取,不用每次都掛一個新的 Flow 收集器。 */
    @Volatile private var cachedSettings: AppSettings = AppSettings(deviceName = "", themeMode = AppThemeMode.AUTO)

    /** 顯示給使用者看的接收檔案位置(見 [com.connectit.android.util.DownloadStorage])。 */
    val downloadDisplayPath: String
        get() = cachedSettings.customDownloadFolderUri?.let { uriString ->
            runCatching { SafUtils.displayNameOf(applicationContext, Uri.parse(uriString)) }.getOrNull()
        } ?: DownloadStorage.DISPLAY_ROOT

    private val _devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val devices: StateFlow<List<DiscoveredDevice>> = _devices.asStateFlow()

    private val _videoServers = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val videoServers: StateFlow<List<DiscoveredDevice>> = _videoServers.asStateFlow()

    private val _videoHostState = MutableStateFlow<VideoHostUiState>(VideoHostUiState.Idle)
    val videoHostState: StateFlow<VideoHostUiState> = _videoHostState.asStateFlow()

    /** 遠端控制模式的即時播放狀態,供主機端遙控畫面(見 VideoHostControlScreen)顯示與驅動。
     * 觀眾端不用這個 StateFlow——它們是另一台裝置,只能透過 `/control/state` 輪詢取得。 */
    private val _playbackState = MutableStateFlow(
        PlaybackControlState.Snapshot(
            enabled = false, videoRelativePath = null, isPlaying = false, positionMs = 0,
            playbackRate = 1.0, volume = 1.0, muted = false, version = 0, updatedAtUtcMs = 0,
        ),
    )
    val playbackState: StateFlow<PlaybackControlState.Snapshot> = _playbackState.asStateFlow()

    private val _remotePlaylist = MutableStateFlow(RemotePlaylistSettings())
    val remotePlaylist: StateFlow<RemotePlaylistSettings> = _remotePlaylist.asStateFlow()

    // 自動播放下一部:主機端不一定真的在播放影片,所以「播完了」是由這個迴圈定期檢查碼表外插的位置
    // 有沒有走到片尾(見 checkRemoteAutoplay)。放在服務裡而不是遙控畫面,離開遙控畫面也照樣會接下一部。
    private var remoteAutoplayWatcher: Job? = null

    // 可以同時連線多台裝置:[connectedPeers] 是所有已連線的裝置,畫面一次顯示其中一台([selectedPeerId]),
    // 傳送檔案、螢幕鏡像、中斷連線都作用在選取的那台(勾選「同時傳給所有已連線的裝置」時傳給全部)。
    // [connectionState]/[transferState]/[completedTransfer] 是「選取中那台」的狀態,畫面沿用原本單一連線的寫法。
    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()

    private val _connectedPeers = MutableStateFlow<List<ConnectedPeer>>(emptyList())
    val connectedPeers: StateFlow<List<ConnectedPeer>> = _connectedPeers.asStateFlow()

    private val _selectedPeerId = MutableStateFlow<String?>(null)
    val selectedPeerId: StateFlow<String?> = _selectedPeerId.asStateFlow()

    private val _connectionState = MutableStateFlow<ConnectionUiState>(ConnectionUiState.Idle)
    val connectionState: StateFlow<ConnectionUiState> = _connectionState.asStateFlow()

    /** 每台已連線裝置目前的傳輸狀態(以 peerId 為 key),裝置切換列用來顯示「傳送中 42%」。 */
    private val _peerTransfers = MutableStateFlow<Map<String, TransferUiState>>(emptyMap())
    val peerTransfers: StateFlow<Map<String, TransferUiState>> = _peerTransfers.asStateFlow()
    private val completedTransfers = MutableStateFlow<Map<String, TransferRecord>>(emptyMap())
    private val transferRates = ConcurrentHashMap<String, TransferRateTracker>()

    /** 傳送到一半連線就斷了:以對方的 DeviceId 記住還沒送完的內容,同一台裝置重新連線時詢問要不要繼續。 */
    private val pendingResends = ConcurrentHashMap<String, PendingSend>()
    private val _resumeOffer = MutableStateFlow<ResumeOffer?>(null)
    val resumeOffer: StateFlow<ResumeOffer?> = _resumeOffer.asStateFlow()

    private val _sendToAll = MutableStateFlow(false)
    /** 「同時傳給所有已連線的裝置」:只有連線兩台以上時才有意義。 */
    val sendToAll: StateFlow<Boolean> = _sendToAll.asStateFlow()

    private val _pendingConnectionRequest = MutableStateFlow<ConnectionRequest?>(null)
    val pendingConnectionRequest: StateFlow<ConnectionRequest?> = _pendingConnectionRequest.asStateFlow()

    private val _transferState = MutableStateFlow<TransferUiState?>(null)
    val transferState: StateFlow<TransferUiState?> = _transferState.asStateFlow()

    /** 正在等待對方接受連線請求的裝置(顯示「等待對方接受」對話框用),沒有在等時為 null。 */
    private val _connectingTo = MutableStateFlow<DiscoveredDevice?>(null)
    val connectingTo: StateFlow<DiscoveredDevice?> = _connectingTo.asStateFlow()
    private var connectJob: Job? = null

    /** 等待對方接受時顯示的配對碼(加密連線建立後才有)。 */
    private val _connectingPairingCode = MutableStateFlow<String?>(null)
    val connectingPairingCode: StateFlow<String?> = _connectingPairingCode.asStateFlow()

    private val _connectFailure = MutableStateFlow<ConnectFailure?>(null)
    val connectFailure: StateFlow<ConnectFailure?> = _connectFailure.asStateFlow()

    /** 傳輸紀錄(新的在前,每筆記著是哪台裝置),只存在記憶體裡。 */
    private val _transferHistory = MutableStateFlow<List<TransferRecord>>(emptyList())
    val transferHistory: StateFlow<List<TransferRecord>> = _transferHistory.asStateFlow()

    private var lastProgressNotificationAt = 0L

    /** 選取中那台剛接收完成、可以直接開啟的項目:傳輸卡片會切成「完成」狀態顯示「開啟」按鈕,直到使用者關閉或開始下一個傳輸。 */
    private val _completedTransfer = MutableStateFlow<TransferRecord?>(null)
    val completedTransfer: StateFlow<TransferRecord?> = _completedTransfer.asStateFlow()

    private val _logMessages = MutableStateFlow<List<String>>(emptyList())
    val logMessages: StateFlow<List<String>> = _logMessages.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events.asSharedFlow()

    /** 使用者從通知按下「關閉」時觸發一次,見 [MainActivity] 對這個流的收集:負責把畫面也收掉。 */
    private val _exitRequested = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val exitRequested: SharedFlow<Unit> = _exitRequested.asSharedFlow()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP_SCREEN_SHARE) {
            // 分享中常駐通知上的「中斷」。
            screenMirror.stop()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REVOKE_UNATTENDED) {
            // 常駐通知上的「關閉無人值守」:關掉總開關,設定收集器看到後會中斷進行中的免確認工作階段。
            lifecycleScope.launch { settingsRepository.setUnattendedAccessEnabled(false) }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            // 使用者從通知直接按下「關閉」:除了把服務從前景/通知移除掉並結束它之外,還要通知
            // MainActivity(如果當下開著)把畫面也收掉——否則 Service 只要還被 Activity 綁定著
            // 就不會真的被系統回收(見下面 stopSelf() 的說明),使用者會覺得「按了關閉但 App 還開著」。
            _exitRequested.tryEmit(Unit)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            // MainViewModel.bind() 每次 App 被開啟(或從背景回到前景)都會呼叫 startForegroundService(),
            // 讓這裡重新收到一次 onStartCommand——不管 Service 本來是不是已經在跑。藉這個時機重貼一次
            // 常駐通知:如果使用者之前手動把通知清掉(部分廠牌系統允許清除 ongoing 通知),重新開啟 App
            // 時就能讓通知補回來,而不是要等 Service 被整個重建(onCreate 只會在真正重建時執行一次)。
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), foregroundServiceTypes)
        }
        return START_NOT_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        settingsRepository = SettingsRepository(applicationContext)
        appUpdater = AppUpdater(applicationContext, lifecycleScope)

        val nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        deviceDiscovery = NsdDiscoveryManager(nsdManager, NsdDiscoveryManager.DEVICE_SERVICE_TYPE)
        videoDiscovery = NsdDiscoveryManager(nsdManager, NsdDiscoveryManager.VIDEO_SERVICE_TYPE)
        playbackControlState = PlaybackControlState()
        videoHostServer = VideoHostServer(applicationContext, playbackControlState)
        connectionEngine = ConnectionEngine(applicationContext, lifecycleScope)
        connectionEngine.customDownloadFolderProvider = { cachedSettings.customDownloadFolderUri?.let(Uri::parse) }
        val resumeStore = ResumeStore.forContext(applicationContext)
        connectionEngine.resumeStore = resumeStore
        lifecycleScope.launch(Dispatchers.IO) { resumeStore.purgeExpired(contentResolver) }
        screenMirror = ScreenMirrorController(
            context = applicationContext,
            scope = lifecycleScope,
            onNotice = { pushEvent(it) },
            onProjectionReleased = { setForegroundTypes(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) },
        )

        remoteControl = RemoteControlController(
            context = applicationContext,
            scope = lifecycleScope,
            onNotice = { pushEvent(it) },
            isTrusted = { peer -> cachedSettings.trustedDevices.any { it.fingerprint.equals(peer.remoteFingerprint, ignoreCase = true) } },
        )

        wireCallbacks()
        observeScreenMirror()
        observeRemoteControl()

        deviceDiscovery.startDiscovery()
        videoDiscovery.startDiscovery()

        // 持續把最新設定快取起來,供上面兩個非 Compose 的用途(通知開關、信任裝置比對)同步讀取,
        // 並即時套用連線逾時設定的變更。
        lifecycleScope.launch {
            settingsRepository.settings.collect { settings ->
                cachedSettings = settings
                connectionEngine.connectTimeoutMs = settings.connectTimeoutSeconds * 1000
                enforceUnattendedRevocation()
            }
        }

        lifecycleScope.launch {
            val deviceId = settingsRepository.getOrCreateDeviceId()
            connectionEngine.localDeviceId = deviceId
            connectionEngine.identity = withContext(Dispatchers.IO) {
                runCatching { DeviceIdentity.loadOrCreate() }
                    .onFailure { pushLog("無法建立裝置的加密金鑰:${it.message}") }
                    .getOrNull()
            }
            val preferredPort = settingsRepository.settings.first().preferredPort
            val port = connectionEngine.startListening(preferredPort)
            // TXT 另外帶協定版本("v",舊版看到也不影響)與裝置識別碼("id")。
            val properties = mapOf("v" to ConnectionEngine.PROTOCOL_VERSION.toString(), "id" to deviceId)
            settingsRepository.settings.map { it.deviceName }.distinctUntilChanged().collect { name ->
                deviceDiscovery.advertise(name, port, properties)
            }
        }

        // 啟動後等一下再檢查更新,不跟裝置探索/監聽搶開機時的網路。
        lifecycleScope.launch {
            delay(STARTUP_UPDATE_CHECK_DELAY_MS)
            appUpdater.check()?.let { release ->
                pushLog("發現新版本 ${release.versionName}。")
                notifyUpdateAvailable(release.versionName)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        screenMirror.peer?.let { screenMirror.onConnectionClosed(it) }
        deviceDiscovery.teardown()
        videoDiscovery.teardown()
        videoHostServer.stop()
        connectionEngine.dispose()
        super.onDestroy()
    }

    // ===================== 對外操作 API =====================

    fun refreshDevices() = deviceDiscovery.refresh()

    /**
     * 送出連線請求並等待對方接受。等待期間 [connectingTo] 會是這台裝置(畫面顯示可以取消的等待對話框);
     * 被拒絕/沒回應/連不到時透過 [connectFailure] 告知原因。[onAccepted] 在對方接受後呼叫一次——
     * 從其他 App「分享」檔案過來時,用它在連上之後自動開始傳送。
     */
    fun connectTo(device: DiscoveredDevice, myDeviceName: String, onAccepted: (() -> Unit)? = null) {
        if (connectJob?.isActive == true) return
        if (device.needsUpdate) {
            _connectFailure.value = ConnectFailure(device.displayName, ConnectionRequestOutcome.INCOMPATIBLE_VERSION)
            return
        }
        _connectFailure.value = null
        _connectingPairingCode.value = null
        _connectingTo.value = null
        connectJob = lifecycleScope.launch {
            // 「等待對方接受」對話框延後顯示:對方信任這台裝置時會自動接受,通常幾百毫秒內就連上了,
            // 一開始就顯示的話配對碼對話框會閃一下又自己關掉。等 WAITING_DIALOG_REVEAL_DELAY_MS 還沒有結果
            // 才顯示;已經拿到配對碼的話,從拿到的那一刻再多等這麼久(自動接受就是在這之後立刻回覆)。
            val startedAt = SystemClock.elapsedRealtime()
            val pairingCodeAt = java.util.concurrent.atomic.AtomicLong(0L)
            val revealJob = launch {
                while (true) {
                    val codeAt = pairingCodeAt.get()
                    val showAt = maxOf(startedAt + WAITING_DIALOG_REVEAL_DELAY_MS, if (codeAt == 0L) 0L else codeAt + WAITING_DIALOG_REVEAL_DELAY_MS)
                    val remaining = showAt - SystemClock.elapsedRealtime()
                    if (remaining <= 0) break
                    delay(remaining)
                }
                _connectingTo.value = device
            }
            try {
                val outcome = connectionEngine.requestConnection(
                    device.host, device.port, myDeviceName, device.displayName,
                    onPairingCode = {
                        pairingCodeAt.set(SystemClock.elapsedRealtime())
                        _connectingPairingCode.value = it
                    },
                )
                if (outcome == ConnectionRequestOutcome.ACCEPTED) {
                    onAccepted?.invoke()
                } else {
                    _connectFailure.value = ConnectFailure(device.displayName, outcome)
                    pushLog(
                        when (outcome) {
                            ConnectionRequestOutcome.REJECTED -> "${device.displayName} 拒絕了連線請求。"
                            ConnectionRequestOutcome.TIMEOUT -> "${device.displayName} 沒有回應連線請求。"
                            ConnectionRequestOutcome.INCOMPATIBLE_VERSION -> "${device.displayName} 使用的是不支援加密連線的舊版 ConnectIt。"
                            else -> "連不到 ${device.displayName}。"
                        }
                    )
                }
            } catch (e: CancellationException) {
                pushEvent("已取消連線請求。")
                throw e
            } finally {
                // 子 coroutine 不取消的話,外層 job 會一直等它跑完(而且之後還會把對話框叫出來)。
                revealJob.cancel()
                _connectingTo.value = null
                _connectingPairingCode.value = null
            }
        }
    }

    /** 使用者在「等待對方接受」對話框按了取消。 */
    fun cancelConnect() {
        connectJob?.cancel()
    }

    fun dismissConnectFailure() {
        _connectFailure.value = null
    }

    fun dismissCompletedTransfer() {
        _selectedPeerId.value?.let { setCompletedTransfer(it, null) }
    }

    /** 畫面頂端的裝置切換列選了另一台。 */
    fun selectPeer(peerId: String) {
        if (peerConnections.containsKey(peerId)) {
            _selectedPeerId.value = peerId
            refreshSelection()
        }
    }

    fun setSendToAll(enabled: Boolean) {
        _sendToAll.value = enabled
    }

    /** 「要繼續傳送嗎?」對話框的回應;對方保留了部分檔案的話會從中斷處接著傳。 */
    fun respondToResumeOffer(resume: Boolean) {
        val offer = _resumeOffer.value ?: return
        _resumeOffer.value = null
        if (!resume) return
        val peer = peerConnections[offer.peerId]
        if (peer == null || peer.isFileTransferActive) {
            pushEvent("目前沒辦法繼續傳送,請稍後再試。")
            return
        }
        beginTransfer(peer, offer.pending.displayName, "等待對方接受...")
        peer.resumeSend(offer.pending)
    }

    /** 選取中的那台裝置。 */
    val selectedPeer: PeerConnection? get() = _selectedPeerId.value?.let { peerConnections[it] }

    /** 這次要傳給哪些裝置:勾選「同時傳給所有已連線的裝置」時是全部,否則是選取中的那台。 */
    private fun sendTargets(): List<PeerConnection> {
        val all = _connectedPeers.value.mapNotNull { peerConnections[it.peerId] }
        if (_sendToAll.value && all.size > 1) return all
        return listOfNotNull(selectedPeer)
    }

    /** 過濾掉正在傳輸中的裝置(每條連線同一時間只能有一個傳輸),並告訴使用者哪些被略過了。 */
    private fun readyTargets(): List<PeerConnection> {
        val targets = sendTargets()
        val busy = targets.filter { it.isFileTransferActive }
        if (busy.isNotEmpty()) {
            pushEvent(
                if (targets.size == 1) "目前已有檔案傳輸正在進行,請稍後再試。"
                else "${busy.joinToString("、") { it.name }} 正在傳輸中,這次先略過。"
            )
        }
        return targets - busy.toSet()
    }

    private fun rateFor(peer: PeerConnection): TransferRateTracker = transferRates.getOrPut(peer.peerId) { TransferRateTracker() }

    private fun beginTransfer(peer: PeerConnection, title: String, status: String) {
        setCompletedTransfer(peer.peerId, null)
        rateFor(peer).reset()
        setTransfer(peer.peerId, TransferUiState(title, status, 0f))
    }

    private fun setTransfer(peerId: String, state: TransferUiState?) {
        _peerTransfers.update { if (state == null) it - peerId else it + (peerId to state) }
        refreshSelection()
    }

    private fun setCompletedTransfer(peerId: String, record: TransferRecord?) {
        completedTransfers.update { if (record == null) it - peerId else it + (peerId to record) }
        refreshSelection()
    }

    /** 依選取中的裝置更新 [connectionState]/[transferState]/[completedTransfer];選取的裝置斷線時改選最後連上的那台。 */
    private fun refreshSelection() {
        val peers = _connectedPeers.value
        var id = _selectedPeerId.value
        if (id == null || peers.none { it.peerId == id }) {
            id = peers.lastOrNull()?.peerId
            _selectedPeerId.value = id
        }
        val selected = peers.firstOrNull { it.peerId == id }
        _connectionState.value = selected?.let { ConnectionUiState.Connected(it) } ?: ConnectionUiState.Idle
        _transferState.value = id?.let { _peerTransfers.value[it] }
        _completedTransfer.value = id?.let { completedTransfers.value[it] }
    }

    /** [trust] 為 true 時(必須同時 [accept])把這台裝置加入信任清單,之後的連線請求不再詢問。 */
    fun respondToConnectionRequest(accept: Boolean, trust: Boolean = false) {
        val request = _pendingConnectionRequest.value
        request?.respond?.invoke(accept)
        _pendingConnectionRequest.value = null
        clearConnectionRequestNotification()

        if (accept && trust && request != null) {
            lifecycleScope.launch { settingsRepository.trustDevice(request.requesterFingerprint, request.requesterName, request.requesterDeviceId) }
        }
    }

    /** 中斷選取中那台裝置的連線;之後的狀態更新由 onPeerClosed 統一處理。 */
    fun disconnectFromPeer() {
        selectedPeer?.disconnect()
    }

    /** 選取中的那台是否正在傳輸。 */
    val isFileTransferActive: Boolean get() = selectedPeer?.isFileTransferActive == true

    fun sendFile(uri: Uri, name: String, size: Long) {
        for (peer in readyTargets()) {
            beginTransfer(peer, name, "等待對方接受...")
            peer.sendFile(uri, name, size)
        }
    }

    fun sendFiles(files: List<Triple<Uri, String, Long>>) {
        if (files.isEmpty()) return
        val title = if (files.size == 1) files[0].second else "${files.size} 個檔案"
        for (peer in readyTargets()) {
            beginTransfer(peer, title, "等待對方接受...")
            peer.sendFiles(files)
        }
    }

    /** 傳給指定的幾台(分享面板直接點了某台裝置時用),不看選取中的是哪台、也不看「同時傳給所有裝置」。 */
    fun sendFilesTo(peerIds: Collection<String>, files: List<Triple<Uri, String, Long>>) {
        if (files.isEmpty()) return
        val title = if (files.size == 1) files[0].second else "${files.size} 個檔案"
        peerIds.mapNotNull { peerConnections[it] }.forEach { peer ->
            if (peer.isFileTransferActive) {
                pushEvent("${peer.name} 正在傳輸中,請稍後再試。")
            } else {
                beginTransfer(peer, title, "等待對方接受...")
                peer.sendFiles(files)
            }
        }
    }

    fun sendFolder(folderName: String, entries: List<FolderEntry>) {
        for (peer in readyTargets()) {
            beginTransfer(peer, folderName, "等待對方接受...")
            peer.sendFolder(folderName, entries)
        }
    }

    fun cancelTransfer() {
        selectedPeer?.cancelFileTransfer()
    }

    /** 請求遙控選取中的那台(對方同意後畫面切到遙控器)。 */
    fun requestRemoteControl() {
        selectedPeer?.let { remoteControl.requestControl(it) }
    }

    /** 請選取中的那台分享螢幕給我看。 */
    fun requestViewPeerScreen() {
        selectedPeer?.let { screenMirror.requestViewPeer(it) }
    }

    /** 邀請選取中的那台觀看我的螢幕。 */
    fun startScreenShareOffer(allowControl: Boolean, shareAudio: Boolean) {
        selectedPeer?.let { screenMirror.startShareOffer(it, allowControl, shareAudio) }
    }

    /** 開始把 [treeUri](SAF 選取的資料夾)裡的影片分享出去,並透過 mDNS 廣播讓其他裝置找得到。 */
    fun startVideoServer(treeUri: Uri) {
        lifecycleScope.launch {
            settingsRepository.setVideoShareFolderUri(treeUri.toString())
            val name = cachedSettings.deviceName
            val options = VideoServerPlaybackOptions(
                defaultSort = cachedSettings.videoDefaultSort,
                autoplayNext = cachedSettings.videoAutoplayNext,
                shuffle = cachedSettings.videoShuffle,
                defaultVolumePercent = cachedSettings.videoDefaultVolumePercent,
                defaultSpeed = cachedSettings.videoDefaultSpeed,
                extraExtensions = cachedSettings.videoExtraExtensions,
            )
            val started = videoHostServer.start(treeUri, name, options)
            if (started) {
                videoDiscovery.advertise(name, videoHostServer.port)
                _videoHostState.value = VideoHostUiState.Running(
                    port = videoHostServer.port,
                    videoCount = videoHostServer.manifestCount,
                    folderName = SafUtils.displayNameOf(applicationContext, treeUri),
                    url = NetworkUtils.lanIpv4Address()?.let { "http://$it:${videoHostServer.port}/" },
                )
                // 遙控面板的排序/隨機播放/自動播放沿用設定頁的影片伺服器預設值,之後在遙控畫面上的
                // 調整只影響這一次分享,不會寫回設定。
                _remotePlaylist.value = RemotePlaylistSettings(
                    sort = VideoSort.fromValue(options.defaultSort),
                    shuffle = options.shuffle,
                    shuffleSeed = Random.nextInt(),
                    autoplayNext = options.autoplayNext,
                )
                startRemoteAutoplayWatcher()
            } else {
                _videoHostState.value = VideoHostUiState.Idle
            }
            _playbackState.value = playbackControlState.snapshot()
        }
    }

    fun stopVideoServer() {
        remoteAutoplayWatcher?.cancel()
        remoteAutoplayWatcher = null
        videoDiscovery.stopAdvertising()
        videoHostServer.stop()
        _videoHostState.value = VideoHostUiState.Idle
        _playbackState.value = playbackControlState.snapshot()
    }

    // ===================== 遠端控制模式(主機端遙控) =====================

    /** 主機端目前分享出去的影片庫,供遙控畫面選片用(直接沿用啟動時掃描好的 manifest,不重新掃描)。 */
    fun hostManifestEntries(): List<HostManifestEntry> = videoHostServer.manifest

    /** 供遙控面板畫時間軸用,見 [VideoHostServer.getDurationMs]。 */
    suspend fun hostVideoDurationMs(relativePath: String): Long? = videoHostServer.getDurationMs(relativePath)

    /** 即時計算目前播放位置(同一份「碼表」外插邏輯,供遙控畫面用本機輪詢方式顯示走動中的進度條,
     * 不用等下一次下指令才更新——這是同一個 process 內的呼叫,不用像觀眾端一樣打 HTTP)。 */
    fun currentPlaybackSnapshot(): PlaybackControlState.Snapshot = playbackControlState.snapshot()

    fun setRemoteControlEnabled(enabled: Boolean) {
        playbackControlState.setEnabled(enabled)
        _playbackState.value = playbackControlState.snapshot()
    }

    fun remoteControlPlayVideo(relativePath: String) {
        playbackControlState.setVideo(relativePath)
        _playbackState.value = playbackControlState.snapshot()
        // 讓外插的播放位置停在片尾:不知道長度的話,主機這邊的「碼表」在影片播完後還會一直往後跑,
        // 觀眾端會一直被要求跳到片尾之後的位置。探測結果有快取,遙控畫面畫時間軸時不會再探測一次。
        lifecycleScope.launch {
            val durationMs = videoHostServer.getDurationMs(relativePath)
            playbackControlState.setDuration(relativePath, durationMs)
            _playbackState.value = playbackControlState.snapshot()
        }
    }

    fun remoteControlSetPlaying(playing: Boolean) {
        playbackControlState.setPlaying(playing)
        _playbackState.value = playbackControlState.snapshot()
    }

    fun remoteControlSeek(positionMs: Long) {
        playbackControlState.seek(positionMs)
        _playbackState.value = playbackControlState.snapshot()
    }

    fun remoteControlSetPlaybackRate(rate: Double) {
        playbackControlState.setPlaybackRate(rate)
        _playbackState.value = playbackControlState.snapshot()
    }

    fun remoteControlSetVolume(volume: Double) {
        playbackControlState.setVolume(volume)
        _playbackState.value = playbackControlState.snapshot()
    }

    fun remoteControlSetMuted(muted: Boolean) {
        playbackControlState.setMuted(muted)
        _playbackState.value = playbackControlState.snapshot()
    }

    /** 依 [remotePlaylistEntries] 的順序切到上一部/下一部,供遙控畫面的上一部/下一部按鈕用——
     * 跟一般觀看端的上一部/下一部是同一種「在清單裡移動一格」的概念。 */
    fun remoteControlSkip(delta: Int) {
        remoteNeighborEntry(delta)?.let { remoteControlPlayVideo(it.relativePath) }
    }

    /** 遙控面板目前的播放清單順序:依 [remotePlaylist] 的排序方式(跟觀看頁共用
     * [VideoHostPages.displayOrder]),開了隨機播放就再用 seed 洗牌一次。 */
    fun remotePlaylistEntries(): List<HostManifestEntry> {
        val manifest = hostManifestEntries()
        val settings = _remotePlaylist.value
        val first = settings.shuffleFirst?.let { path -> manifest.indexOfFirst { it.relativePath == path } }?.takeIf { it >= 0 }
        return VideoHostPages.displayOrder(manifest, settings.sort, settings.shuffle, settings.shuffleSeed, first).map { manifest[it] }
    }

    /** 遙控面板清單上手動點選影片:隨機播放中以點的這部為新起點重排,剩下的全部都還輪得到
     * (上一部/下一部、自動播放下一部則照現有順序走,走 [remoteControlPlayVideo])。 */
    fun remoteControlPickVideo(relativePath: String) {
        if (_remotePlaylist.value.shuffle) _remotePlaylist.update { it.copy(shuffleFirst = relativePath) }
        remoteControlPlayVideo(relativePath)
    }

    fun remoteControlSetSort(sort: VideoSort) {
        _remotePlaylist.update { it.copy(sort = sort) }
    }

    /** 每次重新開啟都換一組 seed,不然關掉再打開會得到跟上次一模一樣的「隨機」順序;起點設成目前正在
     * 播的那部,讓它排第一、其餘接在後面,不會被洗到清單中間或最後。 */
    fun remoteControlSetShuffle(enabled: Boolean) {
        val current = playbackControlState.snapshot().videoRelativePath
        _remotePlaylist.update {
            if (enabled) it.copy(shuffle = true, shuffleSeed = Random.nextInt(), shuffleFirst = current)
            else it.copy(shuffle = false)
        }
    }

    fun remoteControlSetAutoplayNext(enabled: Boolean) {
        _remotePlaylist.update { it.copy(autoplayNext = enabled) }
    }

    /** 目前選片在播放清單裡往前/往後 [delta] 格的影片;還沒選片時從第一部開始,超出範圍回傳 null。 */
    private fun remoteNeighborEntry(delta: Int): HostManifestEntry? {
        val playlist = remotePlaylistEntries()
        if (playlist.isEmpty()) return null
        val currentPath = playbackControlState.snapshot().videoRelativePath
        val currentIndex = playlist.indexOfFirst { it.relativePath == currentPath }
        return playlist.getOrNull(if (currentIndex < 0) 0 else currentIndex + delta)
    }

    private fun startRemoteAutoplayWatcher() {
        remoteAutoplayWatcher?.cancel()
        remoteAutoplayWatcher = lifecycleScope.launch {
            while (isActive) {
                delay(500)
                checkRemoteAutoplay()
            }
        }
    }

    /**
     * 遙控模式下目前選片播到片尾時(總長度探測結果見 [remoteControlPlayVideo]),開了自動播放而且清單還有
     * 下一部就直接切過去;否則把狀態定在片尾、改成暫停([PlaybackControlState.stopIfReachedEnd])。
     * 總長度探測失敗時無從判斷播完了沒有,這種影片就不會自動接下一部。
     */
    private fun checkRemoteAutoplay() {
        if (!playbackControlState.snapshot().enabled || !playbackControlState.stopIfReachedEnd()) return
        _playbackState.value = playbackControlState.snapshot()

        if (!_remotePlaylist.value.autoplayNext) return
        val next = remoteNeighborEntry(1) ?: return
        remoteControlPlayVideo(next.relativePath)
    }

    // ===================== 螢幕鏡像 =====================

    /**
     * 系統「開始錄製或投放」確認畫面的結果(由畫面端的 ActivityResult 轉交過來)。Android 14 起規定:
     * 必須在使用者同意之後、取得 MediaProjection 之前,把前景服務升級成 mediaProjection 類型;
     * Android 10~13 則要求取得 MediaProjection 時已經是這個類型的前景服務。
     */
    fun onScreenCapturePermissionResult(resultCode: Int, data: Intent?) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            screenMirror.onProjectionResult(null)
            return
        }
        val projection: MediaProjection? = try {
            setForegroundTypes(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            manager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            pushLog("無法取得螢幕擷取權限:${e.message}")
            null
        }
        if (projection == null) {
            setForegroundTypes(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        }
        screenMirror.onProjectionResult(projection, unsupported = false)
    }

    private fun setForegroundTypes(types: Int) {
        if (foregroundServiceTypes == types) return
        foregroundServiceTypes = types
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), types) }
            .onFailure { pushLog("無法更新前景服務類型:${it.message}") }
    }

    /** 無人值守存取(免確認)自動同意的那個工作階段;撤銷授權時只強制中斷這種的。 */
    @Volatile private var unattendedSessionId: String? = null

    /** 這台裝置的主人有沒有允許 [peer] 免確認觀看/操控(見 [AppSettings.isUnattendedAllowed])。 */
    fun isUnattendedAllowed(peer: PeerConnection?): Boolean = cachedSettings.isUnattendedAllowed(peer?.remoteFingerprint)

    /**
     * 對方想看我的螢幕/想分享螢幕給我時,App 在背景的話跳通知提醒使用者回來處理;
     * 無人值守的裝置則直接同意。分享中一直掛著一則常駐通知,讓主人隨時知道、隨時可以中斷。
     */
    private fun observeScreenMirror() {
        lifecycleScope.launch {
            screenMirror.state.collect { state ->
                val peerName = screenMirror.peer?.name ?: getString(R.string.notification_incoming_transfer_unknown_peer)
                val notifications = NotificationManagerCompat.from(this@ConnectItService)
                if (state !is ScreenMirrorState.Sharing) notifications.cancel(SHARING_INDICATOR_NOTIFICATION_ID)
                if (state == ScreenMirrorState.Idle) unattendedSessionId = null
                when (state) {
                    is ScreenMirrorState.IncomingRequest -> if (isUnattendedAllowed(screenMirror.peer)) {
                        unattendedSessionId = state.sessionId
                        pushLog("無人值守存取:已自動同意「$peerName」觀看並操控這台裝置。")
                        screenMirror.respondToIncomingRequest(true, allowControl = true, shareAudio = ScreenAudioFormat.captureSupported)
                    } else {
                        notifyScreenMirrorRequest("$peerName 想要觀看你的螢幕")
                    }
                    is ScreenMirrorState.IncomingOffer -> notifyScreenMirrorRequest("$peerName 想要分享螢幕給你")
                    // Android 規定每次擷取螢幕都要在系統的「開始錄製或投放」畫面按一次同意,App 沒辦法代按;
                    // App 在前景時 ScreenMirrorHost 會直接跳出來,在背景時就靠這則通知把使用者帶回來。
                    is ScreenMirrorState.AwaitingProjection ->
                        if (state.purpose == ProjectionPurpose.ACCEPT_REQUEST && state.sessionId == unattendedSessionId) {
                            notifyScreenMirrorRequest("$peerName 正在無人值守連入", "Android 需要你按一次「開始」才能分享螢幕,點這裡繼續。")
                        } else {
                            notifications.cancel(SCREEN_MIRROR_NOTIFICATION_ID)
                        }
                    is ScreenMirrorState.Sharing -> {
                        notifications.cancel(SCREEN_MIRROR_NOTIFICATION_ID)
                        notifySharingIndicator(peerName, state, unattended = state.sessionId == unattendedSessionId)
                    }
                    else -> notifications.cancel(SCREEN_MIRROR_NOTIFICATION_ID)
                }
            }
        }
    }

    /** 設定變了:正在進行的免確認工作階段如果已經不再被允許(關了總開關、取消勾選、取消信任),立刻中斷。 */
    private fun enforceUnattendedRevocation() {
        val sessionId = unattendedSessionId ?: return
        if (isUnattendedAllowed(screenMirror.peer)) return
        when (val state = screenMirror.state.value) {
            is ScreenMirrorState.Sharing -> if (state.sessionId == sessionId) {
                screenMirror.stop()
                pushEvent("已撤銷無人值守存取,目前的遠端操控已中斷。")
            }
            is ScreenMirrorState.AwaitingProjection -> if (state.sessionId == sessionId) screenMirror.cancelOutgoing()
            else -> Unit
        }
    }

    /** 分享中的常駐通知:誰在看、能不能操控、是不是免確認進來的,附「中斷」(與「關閉無人值守」)。 */
    private fun notifySharingIndicator(peerName: String, state: ScreenMirrorState.Sharing, unattended: Boolean) {
        val title = if (state.controlActive) "「$peerName」正在操控這台裝置" else "「$peerName」正在觀看這台裝置的螢幕"
        val text = if (unattended) "無人值守存取(免確認連入)。隨時可以按「中斷」。" else "隨時可以按「中斷」停止分享。"
        val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(R.drawable.ic_notification, "中斷", serviceActionIntent(ACTION_STOP_SCREEN_SHARE, 1))
        if (unattended) {
            builder.addAction(R.drawable.ic_notification, "關閉無人值守", serviceActionIntent(ACTION_REVOKE_UNATTENDED, 2))
        }
        postAlertNotification(SHARING_INDICATOR_NOTIFICATION_ID, builder.build())
    }

    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this, requestCode, Intent(this, ConnectItService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** 對方想遙控這台裝置時,App 在背景的話跳通知提醒使用者回來處理。 */
    private fun observeRemoteControl() {
        lifecycleScope.launch {
            remoteControl.state.collect { state ->
                val peerName = state.peer?.name ?: getString(R.string.notification_incoming_transfer_unknown_peer)
                when (state.phase) {
                    RemoteControlPhase.INCOMING_REQUEST -> notifyScreenMirrorRequest("$peerName 想要遙控這台裝置")
                    RemoteControlPhase.CONTROLLED -> pushLog("$peerName 開始遙控這台裝置。")
                    else -> Unit
                }
            }
        }
    }

    private fun notifyScreenMirrorRequest(title: String, text: String = getString(R.string.notification_connection_request_text)) {
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        postAlertNotification(SCREEN_MIRROR_NOTIFICATION_ID, notification)
    }

    // ===================== 內部事件轉接 =====================

    private fun wireCallbacks() {
        deviceDiscovery.onDeviceDiscovered = { device ->
            _devices.update { upsert(it, device) }
            pushLog("找到裝置:${device.displayName} (${device.host}:${device.port})")
        }
        deviceDiscovery.onDeviceRemoved = { name ->
            _devices.update { list -> list.filterNot { it.key == name } }
        }
        deviceDiscovery.onStatusChanged = { pushLog(it) }

        videoDiscovery.onDeviceDiscovered = { device ->
            _videoServers.update { upsert(it, device) }
            pushLog("找到影片伺服器:${device.displayName} (${device.host}:${device.port})")
        }
        videoDiscovery.onDeviceRemoved = { name ->
            _videoServers.update { list -> list.filterNot { it.key == name } }
        }
        videoDiscovery.onStatusChanged = { pushLog(it) }

        videoHostServer.onStatusChanged = { pushLog(it) }

        connectionEngine.onStatusChanged = { pushLog(it) }
        connectionEngine.onScreenMessage = { peer, message ->
            if (!remoteControl.handleMessage(peer, message)) screenMirror.handleMessage(peer, message)
        }
        connectionEngine.onScreenFrame = { peer, payload -> screenMirror.handleFrame(peer, payload) }
        connectionEngine.onScreenAudio = { peer, pcm -> screenMirror.handleAudio(peer, pcm) }

        connectionEngine.onConnectionRequested = { request ->
            val isTrusted = cachedSettings.trustedDevices.any { it.fingerprint.equals(request.requesterFingerprint, ignoreCase = true) }
            if (isTrusted) {
                request.respond(true)
                pushLog("已自動接受信任裝置「${request.requesterName}」的連線請求。")
            } else {
                _pendingConnectionRequest.value = request
                // 連線請求本身還是要使用者手動接受/拒絕(跟已經同意過的檔案傳輸不同),
                // 但確認對話框只有 App 開著才看得到,所以額外跳一則通知提醒使用者去開 App 處理。
                notifyConnectionRequest(request.requesterName)
            }
        }

        connectionEngine.onConnected = { peer ->
            _pendingConnectionRequest.value = null
            clearConnectionRequestNotification()
            peerConnections[peer.peerId] = peer
            _connectedPeers.update { it + ConnectedPeer(peer.peerId, peer.name, peer.address, peer.remoteDeviceId) }
            _selectedPeerId.value = peer.peerId
            refreshSelection()
            pushLog("已與 ${peer.name} (${peer.address}) 建立連線。")
            notifyConnected(peer.name)
            peer.remoteDeviceId?.let { pendingResends.remove(it) }?.let { pending ->
                _resumeOffer.value = ResumeOffer(peer.peerId, peer.name, pending)
            }
        }

        connectionEngine.onTransferInterrupted = { peer, pending ->
            peer.remoteDeviceId?.let { pendingResends[it] = pending }
        }

        connectionEngine.onPeerClosed = { peer, byRemote ->
            screenMirror.onConnectionClosed(peer)
            remoteControl.onConnectionClosed(peer)
            peerConnections.remove(peer.peerId)
            transferRates.remove(peer.peerId)
            _connectedPeers.update { list -> list.filterNot { it.peerId == peer.peerId } }
            _peerTransfers.update { it - peer.peerId }
            completedTransfers.update { it - peer.peerId }
            if (_peerTransfers.value.isEmpty()) clearIncomingTransferNotification()
            if (_resumeOffer.value?.peerId == peer.peerId) _resumeOffer.value = null
            refreshSelection()
            if (byRemote) {
                pushEvent("${peer.name} 已中斷連線。")
                notifyPeerDisconnected(peer.name)
            } else {
                pushEvent("已中斷與 ${peer.name} 的連線。")
            }
        }

        // 連線本身已經是使用者同意過的,連線建立後的檔案/資料夾傳送不再重複跳出確認對話框,
        // 直接接受並用系統通知讓使用者知道有東西正在傳進來(尤其是 App 在背景時)。
        connectionEngine.onFileOffered = { peer, offer ->
            connectionEngine.respondToFileOffer(offer.transferId, true)
            beginTransfer(peer, offer.fileName, "接收中...")
            notifyIncomingTransfer(peer.name, offer.fileName)
        }
        connectionEngine.onFolderOffered = { peer, offer ->
            connectionEngine.respondToFolderOffer(offer.transferId, true)
            val title = if (offer.isBatch) "${offer.totalEntries} 個檔案" else offer.folderName
            beginTransfer(peer, title, "接收中...(共 ${offer.totalEntries} 個檔案)")
            notifyIncomingTransfer(peer.name, title)
        }

        connectionEngine.onFileTransferProgress = { peer, p ->
            // 資料夾/多檔案傳輸以整批的累計位元組計算,百分比、速度、剩餘時間才是「整個傳輸」的。
            val isFolder = p.folderTransferId != null && p.totalEntries != null
            val transferred = if (isFolder) p.folderBytesTransferred ?: p.bytesTransferred else p.bytesTransferred
            val total = if (isFolder) p.folderTotalBytes ?: p.totalBytes else p.totalBytes
            val snapshot = rateFor(peer).update(transferred, total)
            val fraction = if (total > 0) snapshot.fraction.toFloat() else 1f
            val percentText = "${(fraction * 100).toInt()}%"
            val bytesText = "${formatBytes(transferred)} / ${formatBytes(total)}・${snapshot.rateText}"

            val current = _peerTransfers.value[peer.peerId]
            val title = current?.title ?: (p.fileName ?: "傳輸中")
            val status = if (isFolder) "第 ${p.entryIndex}/${p.totalEntries} 個檔案:${p.fileName}\n$bytesText" else bytesText
            val state = TransferUiState(title, status, fraction, percentText)
            setTransfer(peer.peerId, state)
            notifyTransferProgress(state, p.direction, percentText, snapshot.rateText)
        }

        connectionEngine.onFileTransferEnded = { peer, ended ->
            setTransfer(peer.peerId, null)
            rememberShareTarget(peer, ended.direction, ended.reason)
            if (_peerTransfers.value.isEmpty()) clearIncomingTransferNotification()
            val message = formatFileEndedMessage(peer.name, ended)
            notifyTransferEnded(ended.reason, message)
            recordTransfer(
                peer,
                TransferRecord(ended.direction, ended.reason, ended.fileName, isFolder = false, savedUri = ended.savedUri, peerName = peer.name),
            )
            pushEvent(message)
        }

        connectionEngine.onFolderTransferEnded = { peer, ended ->
            setTransfer(peer.peerId, null)
            rememberShareTarget(peer, ended.direction, ended.reason)
            if (_peerTransfers.value.isEmpty()) clearIncomingTransferNotification()
            val message = formatFolderEndedMessage(peer.name, ended)
            notifyTransferEnded(ended.reason, message)
            recordTransfer(
                peer,
                TransferRecord(
                    ended.direction, ended.reason,
                    if (ended.isBatch) "${ended.entryCount} 個檔案" else ended.folderName,
                    isFolder = true,
                    peerName = peer.name,
                ),
            )
            pushEvent(message)
        }
    }

    /** 成功傳送給有裝置識別碼的對象後,把它放進分享面板的 Direct Share(見 [ShareShortcuts])。 */
    private fun rememberShareTarget(peer: PeerConnection, direction: TransferDirection, reason: TransferEndReason) {
        val deviceId = peer.remoteDeviceId ?: return
        if (direction == TransferDirection.SENDING && reason == TransferEndReason.COMPLETED) {
            ShareShortcuts.push(applicationContext, deviceId, peer.name)
        }
    }

    private fun recordTransfer(peer: PeerConnection, record: TransferRecord) {
        _transferHistory.update { (listOf(record) + it).take(MAX_TRANSFER_HISTORY) }
        setCompletedTransfer(peer.peerId, if (record.canOpen) record else null)
    }

    private fun upsert(list: List<DiscoveredDevice>, device: DiscoveredDevice): List<DiscoveredDevice> {
        val idx = list.indexOfFirst { it.key == device.key }
        return if (idx >= 0) list.toMutableList().also { it[idx] = device } else list + device
    }

    private fun pushLog(message: String) {
        _logMessages.update { (it + message).takeLast(200) }
    }

    private fun pushEvent(message: String) {
        pushLog(message)
        _events.tryEmit(message)
    }

    private fun formatFileEndedMessage(peerName: String, e: FileTransferEnded): String = when (e.reason) {
        TransferEndReason.COMPLETED -> if (e.direction == TransferDirection.RECEIVING) {
            "已收到 $peerName 傳來的「${e.fileName}」,已儲存到 $downloadDisplayPath。"
        } else {
            "「${e.fileName}」已傳送給 $peerName。"
        }
        TransferEndReason.REJECTED -> "$peerName 拒絕接收「${e.fileName}」。"
        TransferEndReason.CANCELLED -> "已取消「${e.fileName}」的傳輸。"
        TransferEndReason.CANCELLED_BY_REMOTE -> "$peerName 取消了「${e.fileName}」的傳輸。"
        TransferEndReason.CONNECTION_CLOSED -> when {
            e.resumable && e.direction == TransferDirection.RECEIVING ->
                "與 $peerName 的連線中斷了,「${e.fileName}」已保留收到的部分,重新連線後會從中斷處繼續。"
            e.resumable -> "與 $peerName 的連線中斷了,重新連線後可以繼續傳送「${e.fileName}」。"
            else -> "與 $peerName 的連線已中斷,「${e.fileName}」的傳輸已中止。"
        }
        TransferEndReason.FAILED -> "「${e.fileName}」傳輸失敗。"
    }

    private fun formatFolderEndedMessage(peerName: String, e: FolderTransferEnded): String = if (e.isBatch) {
        when (e.reason) {
            TransferEndReason.COMPLETED -> if (e.direction == TransferDirection.RECEIVING) {
                "已收到 $peerName 傳來的 ${e.entryCount} 個檔案,已儲存到 $downloadDisplayPath。"
            } else {
                "${e.entryCount} 個檔案已傳送給 $peerName。"
            }
            TransferEndReason.REJECTED -> "$peerName 拒絕接收這些檔案。"
            TransferEndReason.CANCELLED -> "已取消傳輸(已完成 ${e.entryCount} 個檔案)。"
            TransferEndReason.CANCELLED_BY_REMOTE -> "$peerName 取消了傳輸(已完成 ${e.entryCount} 個檔案)。"
            TransferEndReason.CONNECTION_CLOSED -> if (e.resumable) {
                "與 $peerName 的連線中斷了(已完成 ${e.entryCount} 個檔案),重新連線後可以繼續。"
            } else {
                "與 $peerName 的連線已中斷,傳輸已中止(已完成 ${e.entryCount} 個檔案)。"
            }
            TransferEndReason.FAILED -> "傳輸失敗(已完成 ${e.entryCount} 個檔案)。"
        }
    } else {
        when (e.reason) {
            TransferEndReason.COMPLETED -> if (e.direction == TransferDirection.RECEIVING) {
                "已收到 $peerName 傳來的資料夾「${e.folderName}」(共 ${e.entryCount} 個檔案),已儲存到 ${e.savedFolderPath ?: downloadDisplayPath}。"
            } else {
                "資料夾「${e.folderName}」已傳送給 $peerName(共 ${e.entryCount} 個檔案)。"
            }
            TransferEndReason.REJECTED -> "$peerName 拒絕接收資料夾「${e.folderName}」。"
            TransferEndReason.CANCELLED -> "已取消資料夾「${e.folderName}」的傳輸(已完成 ${e.entryCount} 個檔案)。"
            TransferEndReason.CANCELLED_BY_REMOTE -> "$peerName 取消了資料夾「${e.folderName}」的傳輸(已完成 ${e.entryCount} 個檔案)。"
            TransferEndReason.CONNECTION_CLOSED -> if (e.resumable) {
                "與 $peerName 的連線中斷了,資料夾「${e.folderName}」已完成 ${e.entryCount} 個檔案,重新連線後可以繼續。"
            } else {
                "與 $peerName 的連線已中斷,資料夾「${e.folderName}」的傳輸已中止(已完成 ${e.entryCount} 個檔案)。"
            }
            TransferEndReason.FAILED -> "資料夾「${e.folderName}」傳輸失敗(已完成 ${e.entryCount} 個檔案)。"
        }
    }

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= 1024 && unitIndex < units.size - 1) {
            value /= 1024
            unitIndex++
        }
        return if (unitIndex == 0) "${value.toInt()} ${units[unitIndex]}" else String.format("%.1f %s", value, units[unitIndex])
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(channel)

        // 傳輸提議/對方斷線不再跳確認對話框或需要開著 App 才看得到(連線本身已經是使用者
        // 同意過的),改用這個獨立頻道即時通知使用者。必須是 IMPORTANCE_HIGH 才會跳出橫幅
        // (heads-up)提醒,IMPORTANCE_DEFAULT 只會安靜地躺在通知欄裡。頻道一旦建立,之後改
        // 重要性不會生效(系統只認第一次建立時的設定,使用者要自己去系統設定調整),所以這裡
        // 用新的頻道 ID,避免舊版本(當初用 IMPORTANCE_DEFAULT 建立過)裝置上的使用者永遠看不到橫幅。
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID, getString(R.string.notification_alert_channel_name), NotificationManager.IMPORTANCE_HIGH,
        )
        manager.createNotificationChannel(alertChannel)

        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = PendingIntent.getService(
            this, 0, Intent(this, ConnectItService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_running))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .addAction(R.drawable.ic_notification, getString(R.string.notification_action_stop), stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun mainActivityIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * 檢查權限並發出通知,兩者必須寫在同一個函式裡——lint 的 MissingPermission 檢查只認得
     * 「檢查跟呼叫在同一段程式碼裡」這種寫法,拆到另一個函式(例如 hasPermission())它就認不出來了。
     */
    private fun postAlertNotification(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // 使用者拒絕了通知權限,安靜地放棄——對應的功能(自動接受傳輸/斷線處理)不受影響。
            return
        }
        NotificationManagerCompat.from(this).notify(id, notification)
    }

    /** 收到檔案/資料夾提議並自動接受時呼叫,讓使用者(尤其是 App 在背景時)知道現在有東西傳進來。 */
    private fun notifyIncomingTransfer(peerName: String, itemName: String) {
        if (!cachedSettings.notificationsEnabled) return

        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_incoming_transfer_title, peerName))
            .setContentText(itemName)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            // 對應頻道的 IMPORTANCE_HIGH:pre-Oreo 裝置沒有頻道概念,重要性完全看這裡設的
            // PRIORITY_HIGH 才會跳橫幅。Oreo 以上頻道的設定才是真正生效的來源,這裡是保險。
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        postAlertNotification(TRANSFER_NOTIFICATION_ID, notification)
    }

    private fun clearIncomingTransferNotification() {
        NotificationManagerCompat.from(this).cancel(TRANSFER_NOTIFICATION_ID)
        NotificationManagerCompat.from(this).cancel(TRANSFER_PROGRESS_NOTIFICATION_ID)
    }

    /**
     * 傳輸中的進度通知(百分比 + 速度 + 剩餘時間 + 進度條)。用低重要性的常駐頻道,只更新內容、不會每次都
     * 跳出來響一聲;更新頻率限制在每 [PROGRESS_NOTIFICATION_INTERVAL_MS] 一次,避免被系統限流。
     */
    private fun notifyTransferProgress(state: TransferUiState, direction: TransferDirection, percentText: String, rateText: String) {
        if (!cachedSettings.notificationsEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressNotificationAt < PROGRESS_NOTIFICATION_INTERVAL_MS && state.progress < 1f) return
        lastProgressNotificationAt = now

        val verb = if (direction == TransferDirection.RECEIVING) "接收中" else "傳送中"
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("$verb:${state.title}")
            .setContentText("$percentText・$rateText")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setProgress(100, (state.progress * 100).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        postAlertNotification(TRANSFER_PROGRESS_NOTIFICATION_ID, notification)
    }

    /** 傳輸結束時通知結果(完成/失敗/對方取消),使用者自己按取消的不另外通知。 */
    private fun notifyTransferEnded(reason: TransferEndReason, message: String) {
        NotificationManagerCompat.from(this).cancel(TRANSFER_PROGRESS_NOTIFICATION_ID)
        if (!cachedSettings.notificationsEnabled || reason == TransferEndReason.CANCELLED) return

        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(if (reason == TransferEndReason.COMPLETED) "傳輸完成" else "傳輸未完成")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        postAlertNotification(TRANSFER_NOTIFICATION_ID, notification)
    }

    /** 連線交握完成時呼叫(不論是發起方還是被連線方),讓使用者(尤其是 App 在背景時)知道連線已經建立。 */
    private fun notifyConnected(peerName: String) {
        if (!cachedSettings.notificationsEnabled) return
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_connected_title, peerName))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        postAlertNotification(CONNECTED_NOTIFICATION_ID, notification)
    }

    /** 對方中斷連線時呼叫(非本機主動斷線),讓使用者(尤其是 App 在背景時)知道連線已經斷了。 */
    private fun notifyPeerDisconnected(peerName: String) {
        if (!cachedSettings.notificationsEnabled) return
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_peer_disconnected_title, peerName))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        postAlertNotification(DISCONNECTED_NOTIFICATION_ID, notification)
    }

    /**
     * 有裝置送出連線請求時呼叫。連線請求跟已經同意過的檔案傳輸不同,還是需要使用者手動
     * 接受/拒絕,但確認對話框只有 App 開著才看得到,所以用通知提醒使用者去開 App 處理。
     */
    private fun notifyConnectionRequest(requesterName: String) {
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_connection_request_title, requesterName))
            .setContentText(getString(R.string.notification_connection_request_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        postAlertNotification(CONNECTION_REQUEST_NOTIFICATION_ID, notification)
    }

    private fun notifyUpdateAvailable(versionName: String) {
        if (!cachedSettings.notificationsEnabled) return
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_update_available_title, versionName))
            .setContentText(getString(R.string.notification_update_available_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainActivityIntent())
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .build()

        postAlertNotification(UPDATE_AVAILABLE_NOTIFICATION_ID, notification)
    }

    private fun clearConnectionRequestNotification() {
        NotificationManagerCompat.from(this).cancel(CONNECTION_REQUEST_NOTIFICATION_ID)
    }

    companion object {
        /** 通知上「關閉」按鈕送出的 Intent action,見 [onStartCommand]。 */
        const val ACTION_STOP = "com.connectit.android.service.ACTION_STOP"
        private const val ACTION_STOP_SCREEN_SHARE = "com.connectit.android.service.ACTION_STOP_SCREEN_SHARE"
        private const val ACTION_REVOKE_UNATTENDED = "com.connectit.android.service.ACTION_REVOKE_UNATTENDED"

        /** 「等待對方接受」對話框延後多久才顯示(見 [connectTo])。 */
        private const val WAITING_DIALOG_REVEAL_DELAY_MS = 1_000L
        private const val CHANNEL_ID = "connectit_service"
        private const val NOTIFICATION_ID = 1
        // v2:原本只用來發傳輸提議通知、用 IMPORTANCE_DEFAULT 建立過,現在改成 IMPORTANCE_HIGH
        // 才能跳橫幅,也擴大用途涵蓋斷線通知。頻道 ID 一樣的話系統會沿用舊設定,所以要換一個
        // 新 ID 才會在已安裝過的裝置上真正生效。
        private const val ALERT_CHANNEL_ID = "connectit_alerts_v2"
        private const val TRANSFER_NOTIFICATION_ID = 2
        private const val DISCONNECTED_NOTIFICATION_ID = 3
        private const val CONNECTION_REQUEST_NOTIFICATION_ID = 4
        private const val CONNECTED_NOTIFICATION_ID = 5
        private const val MAX_TRANSFER_HISTORY = 50
        private const val TRANSFER_PROGRESS_NOTIFICATION_ID = 6
        private const val PROGRESS_NOTIFICATION_INTERVAL_MS = 500L
        private const val SCREEN_MIRROR_NOTIFICATION_ID = 7
        private const val UPDATE_AVAILABLE_NOTIFICATION_ID = 8
        private const val SHARING_INDICATOR_NOTIFICATION_ID = 9
        private const val STARTUP_UPDATE_CHECK_DELAY_MS = 8_000L
    }
}
