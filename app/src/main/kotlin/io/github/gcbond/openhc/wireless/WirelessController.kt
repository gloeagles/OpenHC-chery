package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import io.github.gcbond.openhc.settings.AppLog
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.connection.withClarity
import io.github.gcbond.openhc.core.session.DisplaySettings
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.session.SessionAction
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLayer
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessEvent
import io.github.gcbond.openhc.core.session.WirelessOutput
import io.github.gcbond.openhc.core.session.WirelessReceiverConfig
import io.github.gcbond.openhc.core.session.WirelessReceiverSession
import io.github.gcbond.openhc.core.session.WirelessRunnerBridge
import io.github.gcbond.openhc.core.session.WirelessStep
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.relay.RelayServer
import io.github.gcbond.openhc.relay.RemoteAudioSink
import io.github.gcbond.openhc.relay.RemoteVideoSink
import io.github.gcbond.openhc.settings.RelayPreferences
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient
import io.github.gcbond.openhc.platform.bluetooth.RfcommListeners
import io.github.gcbond.openhc.platform.bluetooth.RfcommServer
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.media.VideoStallWatch
import io.github.gcbond.openhc.platform.media.VideoStats
import io.github.gcbond.openhc.platform.wifi.LocalHotspotOwner
import io.github.gcbond.openhc.platform.wifi.CarHotspot
import io.github.gcbond.openhc.platform.wifi.CarHotspotSettings
import io.github.gcbond.openhc.platform.wifi.MacText
import io.github.gcbond.openhc.platform.wifi.HotspotStationRules
import io.github.gcbond.openhc.platform.wifi.WifiDirectGroupOwner
import io.github.gcbond.openhc.platform.wifi.WifiStatus
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.settings.WirelessNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 无线投屏（扫码 → 蓝牙 → 车机开热点 → 投屏）的总调度。进程内唯一（应用对象持有），有连接期间由前台服务
 * [WirelessService] 保活。和有线的 [io.github.gcbond.openhc.connection.ConnectionController] 互斥：同时只能有一种连接。
 *
 * 一次连接的接线：
 * 1. 检查条件（系统能开本地热点、身份资产、车机真实蓝牙地址、蓝牙开着、运行时权限、信任库、画布），
 *    建 [WirelessReceiverConfig]（声明接受触摸、声音按设置）；
 * 2. 起前台服务；[SocketRunner] 经 [WirelessRunnerBridge] 跑 [WirelessReceiverSession]：TCP 部分由执行器做，蓝牙、WiFi 动作
 *    交给 [WirelessPlatformExecutor] 接到平台层；
 * 3. 会话事件、无线事件归并成 [state]：PairingReady 时显示二维码和连接码；VideoNegotiated 时在协议线程上建 [VideoDecoder]，
 *    之后每帧同步送进解码器；声音沿用有线的 [AudioOutput]。
 *
 * 收尾：会话结束（WirelessEvent.Ended）或用户停止 → 执行器 close（会话按顺序发 TEARDOWN、关蓝牙、关热点）→ 声音、解码器关掉
 * → 平台资源兜底关闭 → 回到空闲，显示原因。和有线不同，没有「拔线重插」：结束后点开始就能再来一次（会出新的二维码）。
 *
 * 自动连接手机（设置「自动连接手机」，默认开；规则在 [ReconnectPolicy]、[ReconnectTriggers]）：只拨用无线连成功过的手机，
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][io.github.gcbond.openhc.core.session.WirelessReceiverSession.startReconnect]），
 * 手机热点关着时手机不弹框直接连。两个触发点：
 * - 手机的经典蓝牙连上车机（[onPhoneBluetooth]，系统广播经 [BluetoothConnectionReceiver] 转来，本应用没在运行时由系统拉起）；
 * - 界面回到前台（[onAppForeground]，含开机自动打开）：拨最近连成功的那台。一次蓝牙连接只拨一次，用户点了停止也不重拨。
 * 界面不在前台时先把它带到前台再拨（[surfaceUi]）：车主要看到投屏；而且安卓 10 起定位权限只在界面在前台时算数，否则开不了热点。
 * 有线在等插线时，认识的手机蓝牙连上就请有线停下、改走无线。拨号没成就回到空闲，界面上一行说明，不再等。
 * 用户点「开始无线连接」是扫码连接（新手机配对，配对过的手机扫码免输码）。
 *
 * WiFi（规则在 [WirelessNetworkPlan]）：车机开本地热点（[LocalHotspotOwner]，安卓 8.0 起才有，更早的车机用不了无线）。
 * 有连接在进行时就先把热点开好留着（车机主动回连要等车机连上手机的蓝牙控制通道之后才开，手机不在时不碰车机 WiFi），
 * 手机认证通过后直接用；连接结束就关（[syncHotspotStandby]），这期间车机自己的 WiFi 会被热点顶掉。
 * 「退出后恢复车机 WiFi」开着时，热点关掉后由 [wifiRestore] 把车机 WiFi 开回来（安卓 10 起改为提示车主）。
 *
 * 另一个设置：「只用数据线连接」开着时完全不做无线（不拨手机、开始不了，手机还没连上的扫码等待立刻停）。
 *
 * 线程：调度在自己的 [HandlerThread] 上串行执行，公开方法可以在任意线程调用（[sendInput] 在主线程，直接投到协议线程）。
 * 日志标签 `OpenHC-Wireless`。
 */
class WirelessController(
    context: Context,
    private val wiredActive: () -> Boolean,
    /** 有线只是在等插线（手机还没插上）。 */
    private val wiredWaitingForPhone: () -> Boolean = { false },
    /** 请有线停下等插线（认识的手机蓝牙连上、要改走无线时）。 */
    private val stopWiredWaiting: () -> Unit = {},
    /** 让有线回到等插线（为无线让路之后，无线没拨成或连接结束时）。 */
    private val resumeWiredWaiting: () -> Unit = {},
    /**
     * 车机上插着能走有线的手机。插线会拉起有线，但有线的开始请求生效前有一小段时间状态还没变（[wiredActive] 为假），
     * 自动拨手机看这一项，免得和刚开始的有线同时进行。
     */
    private val phoneOnCable: () -> Boolean = { false },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { io.github.gcbond.openhc.compat.Compat.noBackupDir(app, TRUST_DIR) }

    /** 老系统上信任库的外置备份目录（重装 APK 后从这里恢复配对记录）；安卓 4.4 起为 null。 */
    private val trustBackupDir by lazy { io.github.gcbond.openhc.compat.Compat.legacyTrustBackupDir(app) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：有连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    /** 有一次无线连接在进行（含等已配对的手机回连）。 */
    val isActive: Boolean get() = state.value.active

    /** 有线要不要因为无线而不开始：扫码等待里手机还没连上时不挡（有线来了就让出）。 */
    val blocksWired: Boolean get() = ReconnectPolicy.blocksWired(state.value)

    /** 手机已经经蓝牙连上无线（正在连、投屏中）：这时插线不算数（多半是在充电），无线照常用。 */
    val phoneOnWireless: Boolean get() = ReconnectPolicy.phoneOnWireless(state.value)

    private val hostListeners = CopyOnWriteArrayList<HostListener>()
    private val wirelessPrefs = WirelessPreferences(app)
    private val networkPrefs = WirelessNetworkPreferences(app)

    /** 「退出后恢复车机 WiFi」：连接结束后复查车机 WiFi，安卓 10 起打不开时 [WifiRestorer.needsUser] 给无线页显示提示。 */
    internal val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { DiagnosticLog.log(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    private var attempt: Attempt? = null
    private var attemptCounter = 0
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 蓝牙控制通道失败后已经自动重试了几次（成功投屏或用户重新开始时清零）。 */
    private var bluetoothRetries = 0

    /** 排着的蓝牙失败延时重试任务。 */
    private var bluetoothRetryPending: Runnable? = null

    /** 蓝牙失败后延时重试时要恢复的连接参数。 */
    private class BluetoothRetryPlan(
        val kind: Kind,
        val reconnect: ReconnectTarget?,
        val resumeWiredAfter: Boolean,
        val dial: ReconnectTarget?,
    )

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（那 1.5 秒里别的入口不拨，免得拨成另一台）。 */
    private var waitingForUi = false
    private var lastWiredActive = false

    /**
     * 热点提前开好：认证通过才申请时正赶上手机关掉自己的热点、车机 WiFi 刚断，实测安卓 10 车机上系统一直不回话。
     * 什么时候开、什么时候关见 [syncHotspotStandby]。
     */
    private var hotspotStandby = false

    /** 最近一次无线停下是不是用户点了停止（给「退出后恢复车机 WiFi」）。 */
    private var lastEndByUser = false

    init {
        // 蓝牙打开时看看要不要进入等待（车机开机时蓝牙常常比应用晚就绪）。这是只有系统能发的广播，导出也无妨。
        val bluetoothState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val on = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                if (on) post { refreshIdleStatus("蓝牙打开了") }
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            AppLog.w(TAG, "注册不了蓝牙开关的广播：${e.message}")
        }
        // 车机 WiFi 开关的状态变化：用于区分 WiFi 是 OpenHC 主动关的（旧接口开热点前），还是系统自己关的。
        val wifiState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != WifiManager.WIFI_STATE_CHANGED_ACTION) return
                val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                val previous = intent.getIntExtra(WifiManager.EXTRA_PREVIOUS_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                DiagnosticLog.log(TAG, "车机 WiFi 状态变化：${wifiStateText(previous)} → ${wifiStateText(state)}")
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, wifiState, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            DiagnosticLog.log(TAG, "注册不了车机 WiFi 开关的广播：${e.message}")
        }
        // 清单里「手机蓝牙连上」的入口按设置启停（安装后第一次启动、设置在别处被改过时对齐）。
        handler.post { syncBluetoothReceiver() }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     */
    fun start() = post {
        if (attempt != null) return@post
        begin(Kind.MANUAL, dial = manualDialTarget())
    }

    /**
     * 点「开始」时顺带拨的手机：最近连成功的那台、蓝牙正连着车机、读得到设备名才拨。是用户点的，不看「自动连接手机」开关、
     * 冷却和「一次蓝牙连接只拨一次」。
     */
    private fun manualDialTarget(): ReconnectTarget? {
        val last = wirelessPrefs.lastPhone ?: return null
        val adapter = BluetoothStatus.adapter(app) ?: return null
        if (phoneConnected(adapter, last) != true) return null
        val name = phoneName(adapter, last) ?: fallbackPhoneName(last)
        return ReconnectTarget(last, name)
    }

    /** 「停止」：按顺序收尾。之后这次蓝牙连接里不再自动拨（手机蓝牙重新连上车机时再拨）。 */
    fun stop() = post {
        cancelBluetoothRetry()
        val current = attempt
        apply(WirelessSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        AppLog.i(TAG, "用户停止第 ${current.id} 次无线连接")
        userStopped = true
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面回到前台（含开机自动打开）：按「自动连接手机」的模式自动来一次（一次蓝牙连接只拨一次）。 */
    fun onAppForeground() = post {
        autoConnectFromUi("界面回到前台")
        // 在后台申请热点会被系统拒绝：回到前台时补一次（已经开着或在申请时什么都不做）。
        if (hotspotStandby) warmHotspot()
    }

    /**
     * 开机静默连接（开机广播接收器转来，没有界面）：不拨手机（没有界面开不了热点），只把「自动连接手机」现在能不能起作用
     * 记在 [WirelessUiState.autoHold]，开机那边据此决定待命（等手机蓝牙连上时系统把本应用叫起来）还是改为打开界面。
     */
    fun onSilentBoot() = post {
        refreshIdleStatus("开机静默连接")
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时更新空闲说明；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            cancelBluetoothRetry()
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                AppLog.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                beginReconnect(pending.address, pending.why, preemptWired = false, resumeWiredAfter = true)
                return@post
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /** 真插上了手机（插线优先）：手机还没连上的无线连接（扫码等待、车机在拨）让给有线。 */
    fun yieldToWired() = post {
        yieldWaiting("插上了手机")
    }

    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样按模式来一次。 */
    fun onSettingsClosed() = post {
        if (attempt == null) autoConnectFromUi("从设置页回来")
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        cancelBluetoothRetry()
        syncBluetoothReceiver()
        if (!wirelessPrefs.wiredOnly) {
            refreshIdleStatus("关掉了只用数据线连接")
            return@post
        }
        val current = attempt
        if (current != null && isWaiting(current)) {
            AppLog.i(TAG, "打开了只用数据线连接，停止第 ${current.id} 次无线连接（手机还没连上）")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else if (current == null) {
            setAutoHold(AutoHold.WIRED_ONLY)
            releaseForeground()
        }
        // 手机已经连上的无线连接照常进行到结束，之后不再做无线。
    }

    /** 设置里切了「自动连接手机」的模式。 */
    fun onAutoConnectChanged() = post {
        syncBluetoothReceiver()
        refreshIdleStatus("切了自动连接手机的模式")
        // 切成「关闭」：之后的自动触发都不再开始。
        if (wirelessPrefs.autoConnectMode == AutoConnectMode.OFF) return@post
        // 改回「车机客户端模式」：立刻拨一次，不用等下次回到前台。
        if (attempt == null && !waitingForUi) autoConnectFromUi("切了自动连接手机的模式")
    }

    /**
     * 手机的经典蓝牙连上 / 断开了车机（任意线程，[BluetoothConnectionReceiver] 转来，只报蓝牙设备类是手机的）。
     * 只在「自动连接手机」开着、没开「只用数据线连接」时有用：连上是一次新的蓝牙连接，认识的手机就拨（[ReconnectTriggers]）；
     * 断开清掉「这次蓝牙连接里拨过」。
     */
    fun onPhoneBluetooth(connected: Boolean, address: String) = post {
        if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly)) return@post
        if (connected) onPhoneBluetoothConnected(address) else onPhoneBluetoothDisconnected(address)
    }

    /** 界面那边就开始不了（例如权限被拒）。 */
    fun reportBlocked(notice: WirelessNotice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis(), trustBackupDir)?.let {
                AppLog.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        begin(Kind.MANUAL)
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住。 */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.bridge.sendInput(input)
            } catch (e: IllegalStateException) {
                AppLog.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                AppLog.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来。自动回连的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        val current = attempt
        if (current == null) {
            block(WirelessNotice.StartFailed(message))
        } else if (current.kind == Kind.RECONNECT) {
            AppLog.w(TAG, "前台服务起不来（$message），放弃这次回连，界面回到前台时再试")
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else {
            current.causes.onFailure(message)
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() = post {
        cancelBluetoothRetry()
        if (!wantsForeground) return@post
        AppLog.w(TAG, "前台服务被系统结束，停止无线连接")
        wantsForeground = false
        val current = attempt ?: return@post
        apply(WirelessSignal.StopRequested)
        current.stopReason = StopReason.SERVICE_GONE
        current.causes.onUserStop()
        teardown(current)
    }

    // ---------------------------------------------------------------- 开始

    /**
     * 开一次连接。自动回连（[Kind.RECONNECT]）开始不了只记日志、界面上一行说明（[AutoHold]），不报错。
     */
    private fun begin(
        kind: Kind,
        reconnect: ReconnectTarget? = null,
        resumeWiredAfter: Boolean = false,
        dial: ReconnectTarget? = null,
        retry: Boolean = false,
    ) {
        if (!retry) {
            cancelBluetoothRetry()
            bluetoothRetries = 0
        }
        if (attempt != null) return
        userStopped = false
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        if (wiredActive()) return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        // 热点接口：安卓 8.0 起用系统的本地热点，更早的用隐藏的 setWifiApEnabled（见 WirelessNetworkPlan）。
        // 不要求车机 WiFi 开着：开热点时单射频车机自己的 WiFi 本来就会断。
        if (!WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        // 先看蓝牙开没开：无线连接本来就要蓝牙开着才能收手机的连接；安卓 6 以前蓝牙关着时系统接口
        // 读不到地址，先报「地址读不到、去手填」会把车主引到错误的方向。
        val adapter = BluetoothStatus.adapter(app)
            ?: return blocked(kind, WirelessNotice.BluetoothUnsupported, AutoHold.BLUETOOTH_UNSUPPORTED)
        if (BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) {
            return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
        }
        // 二维码、握手、认证里的车机身份都由它推出，必须是真实地址：读不到就只能让车主填。
        val systemAddress = DeviceInfo.systemBluetoothAddress(app)
        val bluetooth = BluetoothAddressPolicy.chooseForWireless(systemAddress, settings.manualBluetoothAddress)
        val address = bluetooth.address ?: run {
            DiagnosticLog.log(TAG, "车机蓝牙地址没读到：${DeviceInfo.describeForLog(app)}")
            return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        }
        // 手填的优先（车主照着「关于本机」填的一定是真的），系统读到的只在没填时兜底。两者不一致时记一笔：
        // 说明系统里读到的那个值是错的，排查时有用。
        if (bluetooth.source == BluetoothSource.MANUAL && systemAddress != null && systemAddress != address) {
            DiagnosticLog.log(
                TAG,
                "手填的蓝牙地址和系统里读到的不一致，按手填的来（手填 ${MacText.mask(address)}，系统读到 ${MacText.mask(systemAddress)}）",
            )
        }
        val addressMismatch = bluetooth.source == BluetoothSource.MANUAL && BluetoothAddressPolicy.isLocallyAdministered(address)
        if (addressMismatch) {
            DiagnosticLog.log(TAG, "用的是手填的蓝牙地址 ${MacText.mask(address)}；它像是编出来的地址，不是车机真实地址时扫码后不会有反应")
        }
        val wifi = WifiStatus.read(app)
        val missing = WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val trustStore = try {
            FileTrustStore.open(trustDir, trustBackupDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message ?: ""), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        val fullScreen = settings.fullScreen
        val videoPrefs = VideoPreferences(app)
        val display = try {
            DisplayPlan.resolve(
                io.github.gcbond.openhc.connection.DisplayArea.screenFor(app, fullScreen),
                settings.resolution,
                settings.fps,
                settings.uiScalePercent,
                softwareDecode = videoPrefs.softwareDecode,
                decoderMaxFps = DisplayPlan.decoderMaxFps(
                    io.github.gcbond.openhc.connection.DisplayArea.screenFor(app, fullScreen),
                    videoPrefs.softwareDecode,
                ),
                autoFpsCap = DisplayPlan.autoMaxFps(),
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen = fullScreen
        AppLog.i(
            TAG,
            "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}，界面大小 ${settings.uiScalePercent}%，" +
                "声明 ${display.fps} 帧，${if (videoPrefs.softwareDecode) "软件解码" else "硬件优先"}）",
        )
        val clarity = ClarityPreferences(app).clarity
        // 中转模式：改用「接收端」上报的分辨率/帧率，而不是本机屏幕的（接收端才是真正显示的一方）。
        val baseDisplay = display.withClarity(clarity)
        val relayPrefs = io.github.gcbond.openhc.settings.RelayPreferences(app)
        val finalDisplay = if (relayPrefs.isRelay && relayPrefs.recvWidth > 0 && relayPrefs.recvHeight > 0) {
            // 用「接收端(真车机)」上报名画布参数（宽高 + dpi + density + 帧率），使布局/卡片比例与接收端车机模式一致。
            DisplaySettings(
                width = relayPrefs.recvWidth,
                height = relayPrefs.recvHeight,
                fps = if (relayPrefs.recvFps > 0) relayPrefs.recvFps else baseDisplay.fps,
                dpi = if (relayPrefs.recvDpi > 0) relayPrefs.recvDpi else baseDisplay.dpi,
                density = if (relayPrefs.recvDensity > 0f) relayPrefs.recvDensity.toDouble() else baseDisplay.density,
                gop = baseDisplay.gop,
                bitrate = baseDisplay.bitrate,
            )
        } else {
            baseDisplay
        }
        val audio = AudioPreferences(app).toSettings()
        val mic = AudioPreferences(app).micSettings(MicPermission.granted(app))
        val config = try {
            WirelessReceiverConfig(
                identity = identity,
                bluetoothAddress = address,
                display = finalDisplay,
                trustStore = trustStore,
                supportsUsb = true,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                timeouts = WirelessNetworkPlan.timeouts(),
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        val carHotspot = wirelessPrefs.carHotspotSettings()
        if (wirelessPrefs.carHotspot && carHotspot == null) {
            return blocked(kind, WirelessNotice.StartFailed(CAR_HOTSPOT_MISSING), AutoHold.START_FAILED)
        }
        // 直连和车机自带热点二选一：选了车机自带热点就不建直连组。
        val directGroup = carHotspot == null && wirelessPrefs.usesWifiDirect
        val current = Attempt(
            ++attemptCounter, kind, config, adapter, reconnect, resumeWiredAfter, dial,
            directGroup, carHotspot,
        )
        attempt = current
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        DiagnosticLog.log(
            TAG,
            "第 ${current.id} 次无线连接（${when (kind) { Kind.RECONNECT -> "车机主动回连"; Kind.MANUAL -> "用户开始" }}）：" +
                "蓝牙地址 ${MacText.mask(address)}（来源 ${bluetooth.source}" +
                (if (systemAddress != null && systemAddress != address) "，系统读到 ${MacText.mask(systemAddress)}" else "") +
                "），deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}，系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台，声音 ${audio ?: "关"}，" +
                "手机加入的网络 ${when {
                    carHotspot != null -> "车机自带热点（$carHotspot）"
                    directGroup -> "WiFi 直连组"
                    else -> "本地热点"
                }}，" +
                "无线设置：直连开关=${wirelessPrefs.wifiDirect}（实际直连=$directGroup），" +
                "车机自带热点开关=${wirelessPrefs.carHotspot}（配置完整=${carHotspot != null}），" +
                "退出后恢复车机 WiFi=${networkPrefs.restoreWifiOnExit}，" +
                "开热点前需先关车机 WiFi=${HotspotStationRules.needsStationOff(Build.VERSION.SDK_INT)}，" +
                "热点预热=$hotspotStandby",
        )
        DiagnosticLog.log(TAG, "第 ${current.id} 次无线连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        // 蓝牙的现状一起记下来：开监听失败时（安卓 4.4 上只报「Error: -1」）要靠这几项判断是权限、多用户还是协议栈不支持。
        DiagnosticLog.log(TAG, "第 ${current.id} 次无线连接的蓝牙现状：${RfcommListeners.environment(adapter)}")
        setAutoHold(null)
        apply(
            WirelessSignal.AttemptStarted(
                current.id,
                addressMismatch,
                direct = directGroup,
                bluetoothAddress = address,
                bluetoothSource = bluetooth.source,
            ),
        )
        current.runner.start()
        current.relayServer?.start()
        if (current.relayEnabled) {
            // 通知选中的接收端连过来（带上本机在「接收端所在网段」的 IP），接收端收到后自动连本机 relay。
            val recvIp = io.github.gcbond.openhc.settings.RelayPreferences(app).selectedIp
            val relayIp = io.github.gcbond.openhc.relay.RelayDiscovery.localIpv4(recvIp)
            if (relayIp != null && recvIp.isNotEmpty()) {
                Thread({ io.github.gcbond.openhc.relay.RelayDiscovery.requestConnect(recvIp, relayIp) }, "RelayNotify").start()
            }
        }
        watchTermination(current)
    }

    private fun granted(permission: String) = WirelessPermissionCheck.granted(app, permission)

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: WirelessNotice) {
        AppLog.w(TAG, "无线连接不能开始：$notice")
        apply(WirelessSignal.Blocked(notice))
        releaseForeground()
    }

    /** 开始不了：用户开始的显示原因；自动回连的只记日志、界面上一行说明。 */
    private fun blocked(kind: Kind, notice: WirelessNotice, hold: AutoHold) {
        if (kind == Kind.MANUAL) return block(notice)
        AppLog.i(TAG, "自动回连这次不进入等待：$hold（$notice）")
        setAutoHold(hold)
        releaseForeground()
    }

    // ---------------------------------------------------------------- 自动连接手机

    /** 更新空闲时的一行说明（「自动连接手机」能不能起作用）；没有连接时退出前台。 */
    private fun refreshIdleStatus(why: String) {
        if (attempt != null) return
        lastWiredActive = wiredActive()
        var hold = ReconnectPolicy.hold(reconnectConditions())
        if (hold == AutoHold.READY && userStopped) hold = AutoHold.PAUSED_BY_USER
        if (hold != state.value.autoHold) AppLog.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        releaseForeground()
    }

    /** 界面在前台时按「自动连接手机」的模式自动来一次：开着就拨最近连成功的那台（[dialFromUi]），关着什么都不做。 */
    private fun autoConnectFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || wirelessPrefs.wiredOnly) return
        if (wirelessPrefs.autoConnectMode == AutoConnectMode.OFF) return
        dialFromUi(why)
    }

    /**
     * 车机客户端模式：拨最近连成功的那台。应用启动、回到前台就拨（这是「自动连接手机」的主触发点，不看手机蓝牙连没连着车机：
     * 车机拨号本身就会建蓝牙链路，手机不在旁边就只是连不上）。手机蓝牙查得到没连着、而且有线正在用时让给有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || !wirelessPrefs.connectOnBluetooth || wirelessPrefs.wiredOnly) return
        if (userStopped) {
            AppLog.i(TAG, "点过停止，回到界面不自动拨；手机蓝牙重新连上车机时再拨（$why）")
            return
        }
        val last = wirelessPrefs.lastPhone ?: return
        val connected = BluetoothStatus.adapter(app)?.let { phoneConnected(it, last) }
        if (connected == null && wiredActive()) {
            AppLog.i(TAG, "查不到手机蓝牙连没连着、有线在进行：不拨（$why）")
            return
        }
        if (connected == false) {
            // 手机蓝牙没连着车机也照拨：车主刚上车时手机可能还没连上蓝牙，先拨就能抢在前面连好。
            AppLog.i(TAG, "最近那台手机的蓝牙没连着车机，仍按设置去拨（$why）")
        }
        when (val decision = triggers.onUiShown(last, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial ->
                beginReconnect(decision.address, "$why（手机蓝牙${if (connected == true) "连着" else "连没连着查不到"}）", preemptWired = connected == true)
            is ReconnectTriggers.Decision.Skip -> AppLog.i(TAG, "不自动拨（$why）：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothConnected(address: String) {
        AppLog.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}）")
        when (val decision = triggers.onBluetoothConnected(address, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙连上了", preemptWired = true)
            is ReconnectTriggers.Decision.Skip -> AppLog.i(TAG, "手机蓝牙连上了，不拨：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothDisconnected(address: String) {
        triggers.onBluetoothDisconnected(address)
        // 认识的手机蓝牙断开：点过的停止只管到这次蓝牙连接为止。
        if (userStopped && wirelessPrefs.knownPhones.any { it.equals(address, ignoreCase = true) }) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        beginReconnect(address, why, preemptWired = true)
    }

    /**
     * 拨 [address]：先判前置条件（不满足只在界面上一行说明，不弹界面），有线在等插线时按 [preemptWired] 请它让出，
     * 界面不在前台先带到前台、等 [SURFACE_WAIT_MS] 后确认界面真出来了再拨（出不来就不拨：开不了热点，拨了也白拨、手机还会记一次失败）。
     * [resumeWiredAfter]：有线是为这次让出来的，这次没拨成、或连接结束后让有线回到等插线。
     * 真的开始拨了才记进拨号规则（[begin] 里 [ReconnectTriggers.commitDial]），没拨成不占名额。
     */
    private fun beginReconnect(address: String, why: String, preemptWired: Boolean, resumeWiredAfter: Boolean = false) {
        fun giveUp() {
            if (resumeWiredAfter) {
                AppLog.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        if (attempt != null || waitingForUi) {
            AppLog.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            return
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            AppLog.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                AppLog.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why)
                stopWiredWaiting()
            } else {
                AppLog.i(TAG, "有线连接在进行，不拨手机（$why）")
                setAutoHold(AutoHold.WIRED_ACTIVE)
            }
            return
        }
        if (phoneOnCable()) {
            AppLog.i(TAG, "手机插着数据线，有线优先，不拨手机（$why）")
            return giveUp()
        }
        val adapter = BluetoothStatus.adapter(app)
        if (adapter == null) {
            AppLog.i(TAG, "车机没有蓝牙，不拨（$why）")
            return giveUp()
        }
        // 读不到手机蓝牙名也照拨：这个名字只是请手机开认证子通道时带的业务标签，空的就按地址编一个。
        // 以前读不到就放弃，在「没配对过、也读不到名字」的车机上等于永远拨不出去（被禁了服务端的车机就彻底连不上）。
        val name = phoneName(adapter, address) ?: fallbackPhoneName(address)
        val target = ReconnectTarget(address, name)
        if (!surfaceUi(why)) {
            AppLog.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
            if (attempt == null) giveUp()
            return
        }
        AppLog.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why；界面带到前台 $SURFACE_WAIT_MS 毫秒后再拨")
        waitingForUi = true
        handler.postDelayed({
            waitingForUi = false
            when {
                attempt != null -> AppLog.i(TAG, "等界面时已经有连接在进行，不拨了")
                !uiVisible() -> {
                    DiagnosticLog.log(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                    setAutoHold(AutoHold.UI_NOT_SHOWN)
                    giveUp()
                }
                else -> {
                    begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
                    if (attempt == null) giveUp()
                }
            }
            syncHotspotStandby()
        }, SURFACE_WAIT_MS)
    }

    private fun uiVisible(): Boolean = (app as? OpenHcApp)?.uiVisibility?.visible != false

    /**
     * 车机主动回连前把界面带到前台；界面已经在前台返回 false，否则发出打开请求后返回 true。
     *
     * 一是车主要看到投屏；二是安卓 10 起定位权限是「使用期间允许」，只有界面在前台才算数（前台服务不算），
     * 界面不在前台时系统不让开热点（2026-11-22 实车：手机蓝牙连上触发、界面在后台，认证通过后开热点被拒
     * 「does not have Coarse/Fine Location permission」）。安卓 10 起后台打开界面要悬浮窗权限，没有时请求不报错、界面不出来。
     */
    private fun surfaceUi(why: String): Boolean {
        if (uiVisible()) return false
        AppLog.i(
            TAG,
            "车机主动回连：界面不在前台，先带到前台（$why）" + if (overlayGranted()) "" else "；没有悬浮窗权限，多半被系统拦下",
        )
        try {
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            AppLog.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)

    /** 车机蓝牙记下的这台手机的名字（请手机开认证子通道时当业务标签；实车只验证过和手机蓝牙名一致的情况）。 */
    @SuppressLint("MissingPermission")
    private fun phoneName(adapter: BluetoothAdapter, address: String): String? = try {
        adapter.getRemoteDevice(address).name?.takeIf { it.isNotBlank() }
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: SecurityException) {
        null
    }

    /**
     * 读不到手机蓝牙名时的占位标签：拿地址末两段编一个，同一次连接里稳定、写进日志能对上是哪台手机。
     * 手机那边只把它当业务标签回带（实车只验证过和手机蓝牙名一致的情况），不是空串就行。
     */
    private fun fallbackPhoneName(address: String): String {
        val tail = address.replace(":", "").replace("-", "").takeLast(4).uppercase()
        AppLog.i(TAG, "读不到手机蓝牙名，用占位标签 Phone-$tail（${MacText.mask(address)}）")
        return "Phone-$tail"
    }

    /**
     * 这台手机的经典蓝牙现在连没连着车机。用的是系统的隐藏接口（BluetoothDevice.isConnected），拿不到时返回 null（不知道）。
     */
    private fun phoneConnected(adapter: BluetoothAdapter, address: String): Boolean? = try {
        val device = adapter.getRemoteDevice(address)
        (android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean).also {
            AppLog.i(TAG, "手机蓝牙连着车机：$it（${MacText.mask(address)}）")
        }
    } catch (e: Exception) {
        // SecurityException、反射的 InvocationTargetException 等都在这；不用再单列 RuntimeException。
        AppLog.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    }

    /** 清单里「手机蓝牙连上」的入口：开关开着、没开只用数据线连接时启用。 */
    private fun syncBluetoothReceiver() {
        BluetoothConnectionReceiver.sync(app, BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly))
    }

    /**
     * 判断「自动连接手机」时的条件快照。[forDial]：马上要拨（触发规则已经定了拨谁），不再看开关、记录和悬浮窗（悬浮窗另看界面出没出来），
     * 有线在进行另外处理。
     */
    private fun reconnectConditions(forDial: Boolean = false): ReconnectPolicy.Conditions {
        val adapter = BluetoothStatus.adapter(app)
        val sdk = Build.VERSION.SDK_INT
        val address = BluetoothAddressPolicy.chooseForWireless(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress).address
        return ReconnectPolicy.Conditions(
            enabled = forDial || wirelessPrefs.connectOnBluetooth,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = !forDial && wiredActive(),
            hotspotSupported = WirelessNetworkPlan.hotspotSupported(sdk),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            bluetoothAddressKnown = address != null,
            bluetoothSupported = adapter != null,
            bluetoothOn = BluetoothStatus.state(adapter) == BluetoothStatus.State.ON,
            permissionsGranted = WirelessPermissions.missing(sdk) { granted(it) }.isEmpty(),
            knownPhones = if (forDial) 1 else wirelessPrefs.knownPhones.size,
            overlayGranted = forDial || overlayGranted(),
        )
    }

    private fun setAutoHold(hold: AutoHold?) {
        apply(WirelessSignal.AutoHoldChanged(hold))
    }

    /** 这次连接还在等手机经蓝牙连上（没在收尾）。 */
    private fun isWaiting(current: Attempt): Boolean = !current.phoneSeen && !current.tearingDown

    /** 让出还在等手机的无线连接（扫码等待、车机在拨）；让了返回 true。 */
    private fun yieldWaiting(why: String): Boolean {
        val current = attempt ?: return false
        if (!isWaiting(current)) return false
        cancelBluetoothRetry()
        AppLog.i(TAG, "$why，停止第 ${current.id} 次无线连接（${current.kind}，手机还没连上），让给有线")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
        return true
    }

    // ---------------------------------------------------------------- 一次连接

    /** 这次连接是怎么开始的。 */
    private enum class Kind {
        /** 用户点了开始（或清除配对记录后重新开始）。 */
        MANUAL,

        /** 车机主动回连：车机去拨已配对的手机（手机蓝牙连上车机时、或调试入口），不出二维码。 */
        RECONNECT,
    }

    /** 车机主动回连要拨的手机：蓝牙地址和设备名（请手机开认证子通道时的业务标签）。 */
    private class ReconnectTarget(val address: String, val name: String)

    /** 有线在等插线时来了要拨的手机：等有线停好后再拨。 */
    private class PendingReconnect(val address: String, val why: String)

    /** 本机为什么停掉这次连接（会话自己结束的为 null）。 */
    private enum class StopReason {
        USER,

        /** 让给有线。 */
        YIELD,

        /** 设置里改成只用数据线连接：不再做无线。 */
        AUTO_OFF,

        /** 前台服务起不来或被系统结束：等界面回到前台再试。 */
        SERVICE_GONE,
    }

    private inner class Attempt(
        val id: Int,
        val kind: Kind,
        config: WirelessReceiverConfig,
        adapter: BluetoothAdapter,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        val reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
        /** 这次不开本地热点，改建 WiFi 直连组（设置里「无线方式」选了直连）。 */
        val directGroup: Boolean = false,
        /** 这次不开本地热点，用车主已经打开的车机自带热点（设置里选了「车机自带热点」）。 */
        val carHotspot: CarHotspotSettings? = null,
    ) {
        /** 投屏开始过。 */
        var projected = false

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        /** 是否“中转手机”模式：本机不解码/不放音，音视频经 TCP 转发给车机瘦客户端。 */
        val relayEnabled = RelayPreferences(app).isRelay

        /** 中转服务端：车机瘦客户端连进来，收输入、发音视频；非中转模式为 null。 */
        val relayServer: RelayServer? = if (relayEnabled) {
            RelayServer(
                RelayPreferences(app).port,
                onInput = { input -> sendInput(input) },
                onControl = { cmd ->
                    if (cmd == io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP) this@WirelessController.stop()
                },
                log = { msg -> AppLog.i(TAG, "[relay] $msg") },
            )
        } else null
        private val remoteVideoSink = relayServer?.let { s -> RemoteVideoSink { bytes, ptsUs -> s.sendVideo(bytes, ptsUs) } }
        private val remoteAudioSink = relayServer?.let { s -> RemoteAudioSink { p -> s.sendAudio(p) } }

        /** 视频停流监测：手机多久没再送新帧（解码器自己看不出来的那种）。 */
        val videoWatch = VideoStallWatch()

        val sink = ForwardingSink().also {
            if (relayEnabled) it.target = remoteVideoSink
            it.onInput = videoWatch::onInput
        }
        val startedAt = SystemClock.elapsedRealtime()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机。 */
        val keys = MediaKeys.Target("无线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("无线 #$id", key, bridge::sendInput) }
        }
        val mediaKeysDeclared = config.mediaKeyInput

        /** 解码器选项（上屏节拍、解码方式）：建 Attempt 时读一次设置，和有线一致。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput? = if (relayEnabled) null else AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
            tellPhone = { change -> runner.submit { bridge.sendAudioFocus(change) } },
            retryAudio = { runner.submit { bridge.retryAudioSetup(SystemClock.elapsedRealtime()) } },
        )

        /** 车机麦克风入口：采到的声音投到协议线程上送给手机；收尾时在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, AUDIO_ID_BASE + id)
        private val audioListener: AudioStreamListener = audio ?: remoteAudioSink ?: AudioStreamListener.NONE
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audioListener, mic)

        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            openRfcomm = { name, uuid, events -> RfcommServer(adapter, name, uuid, events, "OpenHC-Rfcomm-$id") },
            dialRfcomm = { address, uuid, channel, secure, events ->
                val byChannel = channel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) AppLog.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                RfcommClient(adapter, address, uuid, events, "OpenHC-Wireless-$id-dial", byChannel, secure)
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                val car = carHotspot
                if (car != null) {
                    // 车机自带热点是车主开的：不开本地热点，也不排「恢复车机 WiFi」。
                    CarHotspot(app, car, events) { DiagnosticLog.log(TAG, "[$id] 车机热点：$it") }
                } else {
                    // 收尾已经开始（停止之前排着的认证通过才走到这里）：别把收尾马上要排的复查取消掉。
                    if (!tearingDown) wifiRestore.onHotspotRequested()
                    LocalHotspotOwner.get(app).create(events) { DiagnosticLog.log(TAG, "[$id] 热点：$it") }
                }
            },
            // 直连：不开热点、不动车机自己的 WiFi，所以也不排「恢复车机 WiFi」。
            directFactory = { events -> WifiDirectGroupOwner(app, events) { DiagnosticLog.log(TAG, "[$id] 直连：$it") } },
            useDirect = directGroup,
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            // 执行器的日志（开监听、监听已开/还没开好就被关、收到/发出多少字节、手机连上了、读失败）一起落盘：
            // 车机读不到 logcat，排查现场只能靠诊断文件。
            log = { DiagnosticLog.log(TAG, "[$id] $it") },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(session, startAction()) {
            output -> executor.execute(output)
        }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Wireless-$id", log = { AppLog.i(TAG, "[$id] 执行器：$it") }),
        )
        init {
            mic.attach { bytes, done ->
                runner.submit { now ->
                    done()
                    bridge.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = WirelessEndTracker()
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 手机经蓝牙连上过。 */
        var phoneSeen = false
        var stopReason: StopReason? = null

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        /** 这次连接已经落盘的投屏层诊断条数（超过上限后只进 logcat）。在协议线程上。 */
        var hisightDiags: Int = 0

        /** 已经补发过几次「请手机接着推流」的 PLAY，以及上一次补发的时间（毫秒，elapsedRealtime）。 */
        @Volatile
        var resumeNudges: Int = 0

        @Volatile
        var lastResumeNudgeAt: Long = 0L

        @Volatile
        var inputReady = false

        init {
            results.runner = runner
            results.bridge = bridge
            bridge.attach(runner)
            // 按通道号直连并且握手成了：记住这个通道号，下次回连直接连它，省掉从 30 往下逐个试。
            val settings = AppSettings(app)
            session.onControlChannelWorked = { address, channel -> settings.rememberControlChannel(address, channel) }
        }
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    /** 这次的启动动作：主动回连（带上次记住的通道号）、边等扫码边拨，或者只等手机连进来。 */
    private fun Attempt.startAction(): (Long) -> List<WirelessOutput> {
        val target = reconnect
        if (target != null) {
            val remembered = AppSettings(app).rememberedControlChannel(target.address)
            return { now -> session.startReconnect(target.address, target.name, now, remembered) }
        }
        val dialTarget = dial
        if (dialTarget != null) {
            return { now -> session.startWithDial(dialTarget.address, dialTarget.name, now) }
        }
        return session::start
    }

    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        /** 每收到一帧通知一次（给停流监测用）；在协议线程上。 */
        @Volatile
        var onInput: ((Long) -> Unit)? = null

        override fun onAccessUnit(unit: AccessUnit) {
            onInput?.invoke(SystemClock.elapsedRealtime())
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件（TCP 段与认证），在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) {
            AppLog.d(TAG, "[${current.id}] $event")
            // DMSDP 层的诊断（手机回了什么、没认出来的消息、SETUP 应答原文）必须落盘：
            // 车机读不到 logcat，只有写进诊断文件用户才能发出来。其它层的诊断量大、多为过程噪声，
            // 仍旧只进 logcat。
            // 例外是 NEARBY 层（蓝牙控制通道）：安卓 4.4 车机上出现过「连得上、握手一个字节不回」，
            // 这一层的收发明细是唯一能分清原因的现场，量也不大（一条连接几行），一起落盘。
            // SESSION 层也一样：量很小（一次连接几行），记的是车机这边做了什么决定
            // （手机先连上来停掉拨号、拒绝子通道请求、认证子通道时手机拒绝/重问等），排查蓝牙连不上离不开它。
            if (event.layer == SessionLayer.DMSDP || event.layer == SessionLayer.NEARBY || event.layer == SessionLayer.SESSION ||
                (event.layer == SessionLayer.HISIGHT && current.hisightDiags++ < MAX_HISIGHT_DIAGS)
            ) {
                DiagnosticLog.log(TAG, "[${current.id}] $event")
            }
        } else {
            AppLog.i(TAG, "[${current.id}] $event")
            DiagnosticLog.log(TAG, "[${current.id}] $event")
        }
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        // 回车机桌面（点「车机」图标）：在协议线程上直接投给界面层，不等调度线程。
        if (event is SessionEvent.DeviceSessionReady) CarHome.onDeviceSessionReady()
        if (event is SessionEvent.ProjectionPaused) {
            // 点「车机」图标：中转模式让接收端回桌面（本机保持中转），本机直接投屏时才自己回桌面。
            if (current.relayEnabled) {
                CarHome.onProjectionPaused("无线 #${current.id}") {
                    // 双通道：即时帧 + 每秒轮询的序号（连接关闭时帧可能丢，序号由接收端轮询兜底）。
                    io.github.gcbond.openhc.relay.RelayHomeSignal.bump()
                    current.relayServer?.sendControl(io.github.gcbond.openhc.relay.RelayProtocol.CMD_REMOTE_HOME)
                }
            } else {
                CarHome.onProjectionPaused("无线 #${current.id}")
            }
        }
        post { onSessionEvent(current, event) }
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        AppLog.i(TAG, "[${current.id}] $event")
        DiagnosticLog.log(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        if (event is WirelessEvent.Ended) current.causes.onSessionEnded(event.reason)
        if (event is WirelessEvent.RememberedChannelStale) {
            // 手机端 App 重启过、通道号变了，或者撞上的是系统服务通道：忘掉，等这次连上后重新记。
            AppLog.i(TAG, "[${current.id}] 记住的通道 ${event.channel} 已失效，忘掉它")
            AppSettings(app).forgetControlChannel(event.address)
        }
        post {
            if (current !== attempt || current.finished) return@post
            if (event is WirelessEvent.PhoneBluetoothConnected) {
                current.phoneSeen = true
                current.phoneAddress = event.address
            }
            apply(WirelessSignal.Wireless(event))
            if (event is WirelessEvent.Ended) {
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
        }
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.VideoStarted -> {
                current.projected = true
                bluetoothRetries = 0
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address)) AppLog.i(TAG, "记下连成功的手机（${MacText.mask(address)}），之后会自动连它")
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.mediaKeysDeclared, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            else -> Unit
        }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        // 中转模式：本机不解码，视频帧已在 [ForwardingSink] 旁路给车机，这里什么都不建。
        if (current.relayEnabled) return
        val decoder = current.videoDecoder ?: VideoDecoder(DecoderListener(current), current.videoOptions).also {
            current.videoDecoder = it
            current.sink.target = it
            mutableDecoder.value = it
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio?.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val current: Attempt) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt === current) apply(WirelessSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt === current) apply(WirelessSignal.DecoderProblem(detail)) }
        }

        /** 每秒一次：手机长时间不再送新帧就在日志里留一行（画面本来不动时手机也不发帧，所以只是记日志）。 */
        override fun onStats(stats: VideoStats) {
            val now = SystemClock.elapsedRealtime()
            if (!current.videoWatch.shouldLog(now)) return
            DiagnosticLog.log(
                TAG,
                "[${current.id}] 手机已 ${current.videoWatch.inputSilenceMillis(now) / 1000} 秒没有送来新画面（连接还在，画面停在最后一帧）；" +
                    "解码器这边：$stats",
            )
        }

        /** 画面窗口回来了、解码器却已经释放（安卓 4.1～4.2 没有占位 Surface）：等几秒还没帧就请手机接着推流。 */
        override fun onSurfaceBackWhileWaiting() {
            handler.postDelayed({ nudgeVideoResume(current) }, RESUME_NUDGE_DELAY_MS)
        }
    }

    /** 画面窗口回来后手机一直没送帧：补发一次 PLAY 请它接着推流；手机不应答或拒绝都不影响现有连接。 */
    private fun nudgeVideoResume(current: Attempt) {
        if (attempt !== current || current.finished || current.tearingDown) return
        val decoder = current.videoDecoder ?: return
        if (!decoder.awaitingKeyFrame) return
        val now = SystemClock.elapsedRealtime()
        if (current.resumeNudges >= MAX_RESUME_NUDGES) return
        if (current.resumeNudges > 0 && now - current.lastResumeNudgeAt < RESUME_NUDGE_GAP_MS) return
        current.resumeNudges++
        current.lastResumeNudgeAt = now
        val attemptNo = current.resumeNudges
        current.runner.submit {
            val outputs = current.bridge.requestVideoResume()
            val sent = outputs.any { it is SessionAction.Write }
            DiagnosticLog.log(
                TAG,
                if (sent) {
                    "[${current.id}] 画面窗口回来了、手机却一直没送帧：已补发 PLAY 请它接着推流（第 $attemptNo 次）"
                } else {
                    "[${current.id}] 画面窗口回来了、手机却一直没送帧：投屏控制连接已不可用，没法请它接着推流"
                },
            )
            outputs
        }
        if (attemptNo < MAX_RESUME_NUDGES) {
            handler.postDelayed({ nudgeVideoResume(current) }, RESUME_NUDGE_GAP_MS)
        }
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-WirelessWatch-${current.id}", isDaemon = true) {
            try {
                while (!current.runner.awaitTermination(WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            AppLog.e(TAG, "第 ${current.id} 次无线连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 1. 协议层：会话按顺序收尾（TEARDOWN、关蓝牙、拆 WiFi 网络）；已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 2. 声音、解码器：执行器已经停了，不会再有回调。
        current.audio?.close()
        current.mic.close()
        current.relayServer?.stop()
        current.sink.target = null
        current.videoDecoder?.close()
        current.videoDecoder = null
        mutableDecoder.value = null
        // 3. 平台资源兜底：正常收尾时会话已经逐个关过，这里什么都不剩；执行器意外退出时靠这一步撤掉服务记录、拆 WiFi 网络。
        current.executor.closeAll()
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated) return
        current.finished = true
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        AppLog.i(TAG, "第 ${current.id} 次无线连接已收尾：$cause")
        apply(WirelessSignal.AttemptFinished(cause))
        afterAttempt(current)
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt) {
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        current.phoneAddress?.let { triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser) }
        if (current.resumeWiredAfter && !wirelessPrefs.wiredOnly && !wiredActive()) {
            AppLog.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
            resumeWiredWaiting()
        }
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
        if (current.dial != null && current.stopReason == null && !current.projected && reason is WirelessEndReason.ReconnectFailed &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        ) {
            AppLog.i(TAG, "车机拨通了手机但没连成（$reason），改为只等扫码")
            begin(Kind.MANUAL)
            if (attempt != null) return
        }
        if (attempt == null && shouldRetryBluetooth(current, reason)) {
            scheduleBluetoothRetry(current, reason)
        }
        refreshIdleStatus("上一次连接结束")
    }

    /** 蓝牙控制通道失败后值不值得延时重试：只处理手机连上过蓝牙又失败、或主动回连没回应的情况，认证失败/用户停止不重试。 */
    private fun shouldRetryBluetooth(current: Attempt, reason: WirelessEndReason?): Boolean {
        if (current.stopReason != null || current.projected) return false
        if (wirelessPrefs.wiredOnly || wiredActive()) return false
        val adapter = BluetoothStatus.adapter(app) ?: return false
        if (BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) return false
        return when (reason) {
            is WirelessEndReason.Failed -> reason.step == WirelessStep.BLUETOOTH && current.phoneSeen
            is WirelessEndReason.ReconnectFailed -> {
                if (reason.needsPairing) return false
                val detail = reason.detail
                !detail.contains("没同意") && !detail.contains("当场拒绝") && !detail.contains("蓝牙已失能")
            }
            else -> false
        }
    }

    /** 蓝牙失败后延时再试一次；最多按 [BLUETOOTH_RETRY_DELAYS_MS] 重试这么多次。 */
    private fun scheduleBluetoothRetry(current: Attempt, reason: WirelessEndReason?) {
        if (bluetoothRetries >= BLUETOOTH_RETRY_DELAYS_MS.size) {
            DiagnosticLog.log(TAG, "蓝牙控制通道失败后已自动重试 ${BLUETOOTH_RETRY_DELAYS_MS.size} 次，不再重试")
            return
        }
        val delay = BLUETOOTH_RETRY_DELAYS_MS[bluetoothRetries]
        bluetoothRetries++
        val attemptNo = bluetoothRetries
        val plan = BluetoothRetryPlan(current.kind, current.reconnect, current.resumeWiredAfter, current.dial)
        cancelBluetoothRetry()
        val runnable = Runnable {
            bluetoothRetryPending = null
            if (attempt != null) return@Runnable
            if (wirelessPrefs.wiredOnly || wiredActive()) return@Runnable
            val adapter = BluetoothStatus.adapter(app)
            if (adapter == null || BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) {
                DiagnosticLog.log(TAG, "蓝牙失败后自动重试取消：车机蓝牙当前不可用")
                return@Runnable
            }
            DiagnosticLog.log(TAG, "蓝牙失败后自动重试（第 $attemptNo 次）：${plan.kind}，原因：$reason")
            begin(
                kind = plan.kind,
                reconnect = plan.reconnect,
                resumeWiredAfter = plan.resumeWiredAfter,
                dial = plan.dial,
                retry = true,
            )
        }
        bluetoothRetryPending = runnable
        handler.postDelayed(runnable, delay)
        DiagnosticLog.log(TAG, "蓝牙控制通道失败（${reason ?: "未知"}），${delay}ms 后自动重试（第 $attemptNo 次，最多 ${BLUETOOTH_RETRY_DELAYS_MS.size} 次）")
    }

    private fun cancelBluetoothRetry() {
        bluetoothRetryPending?.let { handler.removeCallbacks(it) }
        bluetoothRetryPending = null
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, WirelessService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            AppLog.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: WirelessSignal) {
        val before = mutableState.value
        val after = WirelessReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            AppLog.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post {
            block()
            syncHotspotStandby()
        }
    }

    /**
     * 按现在的情况开着或关掉留着的热点。有连接在进行就开着（车机主动回连要等连上手机的蓝牙控制通道）；连接结束
     * （或切到仅有线、有线接手）就关掉，「退出后恢复车机 WiFi」开着时复查车机 WiFi（下一次又开热点时作废）。
     */
    private fun syncHotspotStandby() {
        val current = attempt
        // 车机主动回连要等车机连上手机的蓝牙控制通道才开：手机不在旁边时不顶掉车机自己的 WiFi。
        // 用车机自带热点的连接不开本地热点：开本地热点会把车主开的热点挤掉。
        val wanted = current != null && current.carHotspot == null &&
            (current.kind != Kind.RECONNECT || current.phoneSeen) &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        if (wanted == hotspotStandby) return
        DiagnosticLog.log(
            TAG,
            "热点预热：${if (hotspotStandby) "开" else "关"} → ${if (wanted) "开" else "关"}（" +
                "第 ${current?.id ?: "无"} 次连接，类型 ${current?.kind ?: "无"}，直连=${current?.directGroup ?: false}，" +
                "车机自带热点=${current?.carHotspot != null}，手机已连=${current?.phoneSeen ?: false}，" +
                "只用数据线=${wirelessPrefs.wiredOnly}，有线在用=${wiredActive()}，当前 ${WifiStatus.read(app)}）",
        )
        if (wanted && current?.directGroup == true) {
            DiagnosticLog.log(TAG, "热点预热：这次选的是 WiFi 直连组，仍按现有逻辑预热本地热点（旧系统开热点前可能先关掉车机 WiFi）")
        }
        hotspotStandby = wanted
        if (wanted) {
            warmHotspot()
        } else {
            LocalHotspotOwner.existing()?.coolDown()
            DiagnosticLog.log(TAG, "热点预热：已停止预热，连接收尾后 ${WifiStatus.read(app)}")
            wifiRestore.onConnectionOver(userStopped = lastEndByUser)
        }
    }

    /** 申请把热点开好留着；之前排的「恢复车机 WiFi」复查作废（WiFi 马上又会被热点顶掉）。 */
    private fun warmHotspot() {
        wifiRestore.onHotspotRequested()
        DiagnosticLog.log(TAG, "热点预热：调用 keepWarm 申请/保留本地热点")
        LocalHotspotOwner.get(app).keepWarm { DiagnosticLog.log(TAG, "热点：$it") }
    }

    private companion object {
        /** WiFi 开关状态的中文名（系统广播用）。 */
        fun wifiStateText(state: Int): String = when (state) {
            WifiManager.WIFI_STATE_DISABLING -> "正在关闭"
            WifiManager.WIFI_STATE_DISABLED -> "已关闭"
            WifiManager.WIFI_STATE_ENABLING -> "正在打开"
            WifiManager.WIFI_STATE_ENABLED -> "已打开"
            else -> "未知($state)"
        }

        const val CAR_HOTSPOT_MISSING = "无线方式选了「车机自带热点」，但还没在设置里填热点名和密码"

        /** 同一台手机两次车机主动回连之间至少隔这么久。 */
        const val RECONNECT_COOLDOWN_MS = 60_000L

        /** 蓝牙控制通道失败后的自动重试延迟（最多重试这么多次）：给手机端 HiCar 蓝牙服务一点启动时间。 */
        val BLUETOOTH_RETRY_DELAYS_MS = longArrayOf(1_800L, 3_500L)

        /** 车机主动回连时界面不在前台：带到前台后等这么久再拨（界面一般 1 秒内出来；出不来也照拨）。 */
        const val SURFACE_WAIT_MS = 1_500L

        const val TAG = "OpenHC-Wireless"

        /** 与有线共用同一份配对记录：同一台手机有线、无线配一次就行。 */
        const val TRUST_DIR = "trust"

        /** 声音日志里的连接编号：无线的从 1001 起，和有线的 1、2、3… 分开。 */
        const val AUDIO_ID_BASE = 1000

        const val WATCH_SLICE_MS = 60_000L
        const val FOREGROUND_FAILED = "前台服务启动失败"

        /** 一次连接里最多落盘多少条投屏层诊断（再多的只进 logcat，免得把诊断文件挤掉）。 */
        const val MAX_HISIGHT_DIAGS = 80

        /** 画面窗口回来后等这么久还没等到关键帧，就补发一次 PLAY 请手机接着推流；最多补发几次、间隔多久。 */
        const val RESUME_NUDGE_DELAY_MS = 3_000L
        const val RESUME_NUDGE_GAP_MS = 8_000L
        const val MAX_RESUME_NUDGES = 3
    }
}
