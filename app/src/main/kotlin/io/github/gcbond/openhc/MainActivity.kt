package io.github.gcbond.openhc

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.bluetooth.BluetoothPower
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.media.CallVolumeGate
import io.github.gcbond.openhc.platform.media.CallVolumeKeys
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.LogExport
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.settings.WiredNetworkMode
import io.github.gcbond.openhc.settings.WiredNetworkPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.HomeActions
import io.github.gcbond.openhc.ui.HomeView
import io.github.gcbond.openhc.ui.SettingsView
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在 [ConnectionController] 和前台服务里，界面关掉不影响。
 *
 * android4-support 分支：从 ComponentActivity + Compose 改成系统 [Activity] + 原生 View。
 * 状态仍由 StateFlow 推过来，这里订阅后在主线程重画当前页面。
 * 权限申请从 registerForActivityResult 改成 requestPermissions / startActivityForResult（兼容安卓 4.1）。
 *
 * 插线拉起、开机自动打开、开机静默连接的逻辑与原版一致，见各方法上的说明。
 */
class MainActivity : Activity() {

    /**
     * 开始有线的来由。START：点了按钮；BOOT：开机等插线；USB_ATTACHED：系统按「设备接入」拉起（闸门关着的重新枚举也会来）；
     * PLUGGED：确认真插上了手机（界面开着时的设备接入、或回到前台时手机插着），插线优先。
     */
    private enum class StartKind { START, USB_ATTACHED, BOOT, PLUGGED }

    private enum class Screen { HOME, SETTINGS, PROJECTION }

    private lateinit var settings: AppSettings
    private var pendingStart: StartKind? = null

    /** 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。 */
    private var settingsOnEntry: Map<PendingSetting, String>? = null

    private val controller: ConnectionController get() = (application as OpenHcApp).connection
    private val wireless: WirelessController get() = (application as OpenHcApp).wireless

    private lateinit var wirelessStart: WirelessStartFlow

    private lateinit var root: FrameLayout
    private var homeView: HomeView? = null
    private var relayReceivers: List<io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo> = emptyList()
    private var relayScanning = false
    private var relaySelected: io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo? = null
    private var receiverDiscovery: io.github.gcbond.openhc.relay.RelayDiscoveryServer? = null
    private var relayControlServer: io.github.gcbond.openhc.relay.RelayControlServer? = null
    private var relayControlClient: io.github.gcbond.openhc.relay.RelayControlClient? = null
    @Volatile private var relayRemoteQr: String? = null
    @Volatile private var relayRemotePhase: Int = 0
    /** 接收端已处理到的「回桌面」事件序号（-1 表示还没收到过第一份状态）。 */
    private var relaySeenHomeSeq = -1
    /** 与中转端控制长连接是否已建立。 */
    @Volatile private var relayControlConnected = false
    /** 中转端连接页当前显示的文字（镜像到接收端首页）。 */
    @Volatile private var relayMirrorTitle: String? = null
    @Volatile private var relayMirrorDetail: String? = null
    @Volatile private var relayMirrorNotice: String? = null

    /** 是否因为点了「车机」回到桌面、投屏被手机暂停（回前台时要重启一次恢复画面）。 */
    private var relayPaused = false

    /** USB 插上后是否已尝试过自动开 USB 共享（拔线复位）。 */
    private var usbTetherAttempted = false

    /** 中转手机插上 USB（作为接收端的 USB 宿主）时，自动尝试开 USB 共享网络，让两端自动同网段。 */
    private val usbStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action != "android.hardware.usb.action.USB_STATE") return
            val connected = intent.getBooleanExtra("connected", false)
            if (!connected) {
                usbTetherAttempted = false
                return
            }
            if (io.github.gcbond.openhc.settings.RelayPreferences(this@MainActivity).mode !=
                io.github.gcbond.openhc.settings.RelayPreferences.MODE_RELAY
            ) return
            if (io.github.gcbond.openhc.relay.RelayDiscovery.localWiredIps().isNotEmpty()) return
            if (usbTetherAttempted) return
            usbTetherAttempted = true
            // 普通应用通常没有 TETHER_PRIVILEGED，自动开失败就引导去系统设置手动开一次。
            if (!tryStartUsbTethering()) openUsbTetherSettings()
        }
    }

    /** 接收端投屏页点「车机」回了桌面：标记暂停，等回到前台再重启投屏，避免在桌面后台重启导致断开。 */
    private val relayPausedReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_PAUSED) {
                relayPaused = true
                relayViewing = false
            }
        }
    }
    private var relayViewing = false
    private var relayNoReceiverStopped = false
    private var settingsView: SettingsView? = null
    private var projectionView: ProjectionView? = null
    private var projectionFrame: FrameLayout? = null
    private var projectionOverlay: TextView? = null

    /** 中转端要求「重启连接」时延后 700ms 执行的任务：界面销毁时要撤掉，不能在已销毁的 Activity 上再操作无线连接/界面。 */
    private var relayRestartTask: Runnable? = null
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 同一轮事件里的多次状态变化只重画一次（见 [scheduleRender]）。 */
    private var renderPosted = false
    private val renderRunnable = Runnable {
        renderPosted = false
        renderCurrent()
    }

    private var screen = Screen.HOME
    private var projectionWireless = false
    private var autoShownAttempt = 0
    private var autoShownWireless = 0

    private lateinit var identity: IdentityLoader.Result
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 接收模式：留在首页显示「等待中转勾选」的提示，并开发现服务；被勾选(收到「请连接」)后才进瘦客户端推画面。
        if (io.github.gcbond.openhc.settings.RelayPreferences(this).mode == io.github.gcbond.openhc.settings.RelayPreferences.MODE_RECEIVER) {
            startReceiverDiscovery()
        }
        settings = AppSettings(this)
        // 深浅色：开了「跟随时间」按钟点，否则用设置里存着的那套（默认深色），页面重画时才读 Palette。
        io.github.gcbond.openhc.ui.Palette.dark = effectiveDark()
        identity = IdentityLoader.load(this)
        wirelessStart = WirelessStartFlow(this) { wireless }

        root = FrameLayout(this).apply { setBackgroundColor(io.github.gcbond.openhc.ui.Palette.Background) }
        setContentView(root)

        if (savedInstanceState == null) handleLaunch(intent)
        observe()
        ContextCompat.registerReceiver(
            this, relayPausedReceiver,
            android.content.IntentFilter(io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_PAUSED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registerReceiver(usbStateReceiver, android.content.IntentFilter("android.hardware.usb.action.USB_STATE"))
        logStartupTiming()
        maybeHintSoundOff()
    }

    /**
     * 首次发现「把手机的声音放到车机上」被关着时提醒一次（只提醒一次）。
     *
     * 只在车主自己从桌面打开应用时提醒：插线被系统拉起、开机自动打开时弹框会挡住正在进行的连接。
     */
    private fun maybeHintSoundOff() {
        if (settings.soundOffHintShown) return
        if (intent?.action != Intent.ACTION_MAIN) return
        if (AudioPreferences(this).enabled) return
        settings.soundOffHintShown = true
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.sound_off_hint_title)
            .setMessage(R.string.sound_off_hint_message)
            .setPositiveButton(R.string.sound_off_hint_ok, null)
            .show()
    }

    /**
     * 打开界面用了多久：进程启动（Application 类加载）到 onCreate 完成、再到首帧画出来。
     * 车机慢（安卓 4.2 上 MultiDex 和类校验都慢），这两个数能从日志里直接看出「黑屏等待」慢在哪一段。
     */
    private fun logStartupTiming() {
        DiagLog.i(TAG, "界面已创建（自进程启动 ${android.os.SystemClock.uptimeMillis() - OpenHcApp.startUptime} ms）")
        android.view.Choreographer.getInstance().postFrameCallback {
            DiagLog.i(TAG, "首帧已绘制（自进程启动 ${android.os.SystemClock.uptimeMillis() - OpenHcApp.startUptime} ms）")
        }
    }

    /**
     * 订阅三份状态（有线、无线、各自的解码器与触摸重置计数）。
     * 每次变化都重画当前页面：页面结构简单，整体重建比做增量更新可靠，也不会有漏更新。
     */
    private fun observe() {
        val j = Job()
        job = j
        val s = CoroutineScope(Dispatchers.Main + j)
        scope = s
        s.launch { controller.state.collect { scheduleRender() } }
        s.launch { wireless.state.collect { scheduleRender() } }
        s.launch { controller.decoder.collect { scheduleRender() } }
        s.launch { wireless.decoder.collect { scheduleRender() } }
        s.launch { controller.touchResets.collect { scheduleRender() } }
        s.launch { wireless.touchResets.collect { scheduleRender() } }
        renderCurrent()
    }

    /**
     * 把重画推迟到下一轮消息队列：开始投屏时解码器、会话状态、画面尺寸常常在同一轮里连着变，
     * 逐份重画会把整页（包括 SurfaceView 所在的投屏页）重建好几次。
     */
    private fun scheduleRender() {
        if (renderPosted) return
        renderPosted = true
        root.post(renderRunnable)
    }

    override fun onStart() {
        super.onStart()
        logLifecycle("onStart")
    }

    override fun onStop() {
        logLifecycle("onStop")
        super.onStop()
    }

    /**
     * 生命周期打点。排查「画面突然没了 / 界面被挤到后台」时，靠它确认界面到底是哪一步离开前台的，
     * 以及那一刻投屏视图还在不在窗口上。
     */
    private fun logLifecycle(stage: String) {
        DiagLog.i(
            TAG,
            "界面生命周期：$stage（当前页 $screen，投屏视图${if (projectionView?.parent != null) "在窗口上" else "不在窗口上"}）",
        )
    }

    /** Activity 已经销毁/正在收尾：后台线程回到主线程后据此直接放弃更新界面。 */
    private fun activityGone(): Boolean =
        isFinishing || (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed)

    override fun onDestroy() {
        logLifecycle("onDestroy")
        job?.cancel()
        root.removeCallbacks(renderRunnable)
        relayRestartTask?.let { uiHandler.removeCallbacks(it) }
        relayRestartTask = null
        try { unregisterReceiver(relayPausedReceiver) } catch (_: IllegalArgumentException) {}
        try { unregisterReceiver(usbStateReceiver) } catch (_: IllegalArgumentException) {}
        projectionView?.attachDecoder(null)
        super.onDestroy()
    }

    /**
     * 决定现在显示哪一页。
     *
     * 自动切投屏：任何一边进入投屏就切到投屏页；用户按返回回首页后，同一次连接不再强拉回去（用 attempt 记）。
     * 投屏结束回首页；要输连接码时也从设置页回首页。
     */
    private fun renderCurrent() {
        val wired = controller.state.value
        val w = wireless.state.value
        // 中转模式本机不出画面（画面经 relay 交给接收端）：不自动切投屏页，也不停留在投屏页。
        val relayMode = io.github.gcbond.openhc.settings.RelayPreferences(this).isRelay

        if (!relayMode && w.phase == WirelessPhase.PROJECTING && autoShownWireless != w.attempt) {
            autoShownWireless = w.attempt
            projectionWireless = true
            screen = Screen.PROJECTION
        }
        if (!relayMode && wired.phase == Phase.PROJECTING && autoShownAttempt != wired.attempt) {
            autoShownAttempt = wired.attempt
            projectionWireless = false
            screen = Screen.PROJECTION
        }
        if (screen == Screen.PROJECTION) {
            val still = !relayMode &&
                (if (projectionWireless) w.phase == WirelessPhase.PROJECTING else wired.phase == Phase.PROJECTING)
            if (!still) screen = Screen.HOME
        }
        if (wired.phase == Phase.PAIRING && screen == Screen.SETTINGS) screen = Screen.HOME

        when (screen) {
            Screen.HOME -> showHome(wired, w)
            Screen.SETTINGS -> showSettings()
            Screen.PROJECTION -> showProjection()
        }
    }

    private fun showHome(
        wired: io.github.gcbond.openhc.connection.ConnectionUiState,
        w: io.github.gcbond.openhc.wireless.WirelessUiState,
    ) {
        detachProjection()
        val view = homeView ?: HomeView(this).also { homeView = it }
        val relay = io.github.gcbond.openhc.settings.RelayPreferences(this)
        val wiredIp = io.github.gcbond.openhc.relay.RelayDiscovery.localWiredIps().firstOrNull()
        if (relay.mode == io.github.gcbond.openhc.settings.RelayPreferences.MODE_RECEIVER) {
            startReceiverDiscovery()
            ensureRelayControlClient()
            view.renderReceiver(
                wireless = w,
                qr = relayRemoteQr,
                phaseOrdinal = relayRemotePhase,
                relayConnected = relayControlConnected,
                mirrorTitle = relayMirrorTitle,
                mirrorDetail = relayMirrorDetail,
                mirrorNotice = relayMirrorNotice,
                wiredIp = wiredIp,
                canControl = true,
                onWireless = { relayControlClient?.sendCommand(io.github.gcbond.openhc.relay.RelayControlConst.CMD_START) },
                onQuick = { relayControlClient?.sendCommand(io.github.gcbond.openhc.relay.RelayControlConst.CMD_QUICK) },
                onStop = { relayControlClient?.sendCommand(io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP) },
                onOpenSettings = ::openSettings,
                onToggleTheme = ::applyTheme,
            )
            setContent(view)
            return
        }
        if (relay.mode == io.github.gcbond.openhc.settings.RelayPreferences.MODE_RELAY) {
            ensureRelayControlServer()
            // 中转模式下若触发了回连/连接，但没有勾选可用接收端，就停止连接并提示。
            val sel = io.github.gcbond.openhc.settings.RelayPreferences(this).selectedIp
            val phase = wireless.state.value.phase
            if (sel.isNotEmpty()) {
                relayNoReceiverStopped = false
            } else if (phase != WirelessPhase.IDLE && phase != WirelessPhase.STOPPING && !relayNoReceiverStopped) {
                relayNoReceiverStopped = true
                wireless.stop()
                android.widget.Toast.makeText(this, "没有可用的接收端，已停止连接", android.widget.Toast.LENGTH_LONG).show()
            }
            view.renderRelay(
                wired = wired, wireless = w, identity = identity,
                actions = HomeActions(
                    onStart = { requestStart(StartKind.START) },
                    onStop = { controller.stop() },
                    onRetryNow = { controller.retryNow() },
                    onGrantVpn = { requestStart(StartKind.START) },
                    onResetTrustStore = { controller.resetTrustStoreAndStart() },
                    phonePlugged = { controller.phonePlugged() },
                ),
                wirelessActions = WirelessActions(
                    onStart = { wirelessStart.start() },
                    onStop = { wireless.stop() },
                    onShowProjection = {
                        if (w.phase == WirelessPhase.PROJECTING) {
                            projectionWireless = true; screen = Screen.PROJECTION; renderCurrent()
                        }
                    },
                    onOpenSettings = ::openSettings,
                    onOpenAppSettings = { wirelessStart.openAppSettings() },
                    onOpenWriteSettings = { wirelessStart.openWriteSettings() },
                    onEnableBluetooth = { wirelessStart.requestEnableBluetooth() },
                    onResetTrustStore = { wireless.resetTrustStoreAndStart() },
                    onSwitchWirelessMode = { direct ->
                        val p = io.github.gcbond.openhc.settings.WirelessPreferences(this)
                        p.wifiDirect = direct
                        p.carHotspot = false
                        renderCurrent()
                    },
                    onQuickConnect = { quickConnect() },
                ),
                onShowProjection = {
                    if (wired.phase == Phase.PROJECTING) {
                        projectionWireless = false; screen = Screen.PROJECTION; renderCurrent()
                    }
                },
                onOpenSettings = ::openSettings,
                onToggleTheme = ::applyTheme,
                wiredIp = wiredIp,
                onOpenUsbTether = ::openUsbTetherSettings,
                receivers = relayReceivers,
                scanning = relayScanning,
                selectedIp = relaySelected?.ip,
                onScan = { startRelayScan() },
                onSelect = { info ->
                    relaySelected = info
                    val rp = io.github.gcbond.openhc.settings.RelayPreferences(this)
                    rp.selectedIp = info.ip
                    rp.recvWidth = info.width
                    rp.recvHeight = info.height
                    rp.recvFps = info.fps
                    rp.recvClarity = info.clarity
                    rp.recvDpi = info.dpi
                    rp.recvDensity = info.density.toFloat()
                    renderCurrent()
                },
            )
            setContent(view)
            return
        }
        view.render(
            wired = wired,
            wireless = w,
            identity = identity,
            actions = HomeActions(
                onStart = { requestStart(StartKind.START) },
                onStop = { controller.stop() },
                onRetryNow = { controller.retryNow() },
                onGrantVpn = { requestStart(StartKind.START) },
                onResetTrustStore = { controller.resetTrustStoreAndStart() },
                phonePlugged = { controller.phonePlugged() },
            ),
            wirelessActions = WirelessActions(
                onStart = { wirelessStart.start() },
                onStop = { wireless.stop() },
                onShowProjection = {
                    if (w.phase == WirelessPhase.PROJECTING) {
                        projectionWireless = true
                        screen = Screen.PROJECTION
                        renderCurrent()
                    }
                },
                onOpenSettings = ::openSettings,
                onOpenAppSettings = { wirelessStart.openAppSettings() },
                onOpenWriteSettings = { wirelessStart.openWriteSettings() },
                onEnableBluetooth = { wirelessStart.requestEnableBluetooth() },
                onResetTrustStore = { wireless.resetTrustStoreAndStart() },
                // 首页扫码卡片右上角的快捷切换：改设置（车机自带热点是车主配的，切过去就当没选它）再重画。
                onSwitchWirelessMode = { direct ->
                    val prefs = io.github.gcbond.openhc.settings.WirelessPreferences(this)
                    prefs.wifiDirect = direct
                    prefs.carHotspot = false
                    renderCurrent()
                },
                // 首页「快速回连」：和设置页「让车机连这台手机」同一个动作，只是不用手选——直接拨上次连成功的那台。
                onQuickConnect = { quickConnect() },
            ),
            onShowProjection = {
                if (wired.phase == Phase.PROJECTING) {
                    projectionWireless = false
                    screen = Screen.PROJECTION
                    renderCurrent()
                }
            },
            onOpenSettings = ::openSettings,
            onToggleTheme = ::applyTheme,
        )
        setContent(view)
    }

    /**
     * 顶上的太阳 / 月亮切换：设置里记下来并关掉「跟随时间」（手动选的那套优先），重画当前页
     * （配色是 `get()` 属性，重画时才读）。
     */
    private fun applyTheme(dark: Boolean) {
        settings.darkTheme = dark
        settings.themeAuto = false
        io.github.gcbond.openhc.ui.Palette.dark = dark
        renderCurrent()
    }

    /** 现在该用深色还是浅色：开了「跟随时间」按钟点（6 点～18 点浅色），否则用车主选的那套。 */
    private fun effectiveDark(): Boolean {
        if (!settings.themeAuto) return settings.darkTheme
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return hour !in 6..17
    }

    /**
     * 首页「快速回连」：和设置页「让车机连这台手机」走同一套（[WirelessStartFlow.reconnect]），
     * 区别只是不用车主手选——直接拨上次连成功的那台手机。
     *
     * 还没连成功过任何手机时不拨：先提示用「开始连接」扫码连一次，之后这个按钮就有目标了。
     */
    private fun quickConnect() {
        val last = WirelessPreferences(this).lastPhone
        if (last == null) {
            Toast.makeText(this, R.string.home_quick_connect_none, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, getString(R.string.home_quick_connect_toast, PhoneLabel.of(this, last)), Toast.LENGTH_LONG).show()
        wirelessStart.reconnect(last, "首页快速回连")
    }

    /** 中转模式：开控制服务（39102），接收端首页连它来镜像无线入口/二维码、远程开始停止。 */
    private fun ensureRelayControlServer() {
        if (relayControlServer != null) return
        relayControlServer = io.github.gcbond.openhc.relay.RelayControlServer(
            onCommand = { cmd ->
                when (cmd) {
                    io.github.gcbond.openhc.relay.RelayControlConst.CMD_START -> runOnUiThread { wirelessStart.start() }
                    io.github.gcbond.openhc.relay.RelayControlConst.CMD_QUICK -> runOnUiThread { quickConnect() }
                    io.github.gcbond.openhc.relay.RelayControlConst.CMD_RESTART -> runOnUiThread {
                        // 接收端从桌面回来：重启一次连接，让手机重新推流（暂停后无法由车机侧恢复画面）。
                        // 已配对过手机就快速回连（不用再扫码）；没有目标才走扫码流程。
                        wireless.stop()
                        relayRestartTask?.let { uiHandler.removeCallbacks(it) }
                        val task = Runnable {
                            relayRestartTask = null
                            if (!activityGone()) {
                                if (io.github.gcbond.openhc.settings.WirelessPreferences(this).lastPhone != null) {
                                    quickConnect()
                                } else {
                                    wirelessStart.start()
                                }
                            }
                        }
                        relayRestartTask = task
                        uiHandler.postDelayed(task, 700)
                    }
                    io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP -> runOnUiThread { wireless.stop() }
                }
                val ws = wireless.state.value
                io.github.gcbond.openhc.relay.ControlState(
                    ws.phase.ordinal,
                    ws.qrCode?.takeIf { ws.phase == WirelessPhase.WAITING_FOR_SCAN },
                    io.github.gcbond.openhc.relay.RelayHomeSignal.current(),
                    io.github.gcbond.openhc.ui.wirelessPhaseTitle(this, ws),
                    io.github.gcbond.openhc.ui.wirelessHint(this, ws),
                    ws.notice?.let { io.github.gcbond.openhc.ui.wirelessNoticeText(this, it) },
                )
            },
            log = { android.util.Log.i("OpenHC-Relay", it) },
        ).also { it.start() }
    }

    /** 接收模式：连中转控制服务，拿中转端的二维码/状态来镜像显示。 */
    private fun ensureRelayControlClient() {
        if (relayControlClient != null) return
        val ip = io.github.gcbond.openhc.settings.RelayPreferences(this).serverIp.ifEmpty { "192.168.43.1" }
        relayControlClient = io.github.gcbond.openhc.relay.RelayControlClient(
            ip,
            onState = { phase, qr, homeSeq, title, detail, notice ->
                android.util.Log.i("OpenHC-Relay", "控制状态 phase=$phase qrLen=${qr?.length ?: 0} homeSeq=$homeSeq")
                runOnUiThread {
                    // 点了「车机」图标：中转端把序号 +1，接收端轮询到变化就让投屏页回设备桌面。
                    if (relaySeenHomeSeq < 0) {
                        relaySeenHomeSeq = homeSeq
                    } else if (homeSeq > relaySeenHomeSeq) {
                        relaySeenHomeSeq = homeSeq
                        // 只要中转端报告了新的「回桌面」事件就广播；投屏页在跑时收到即回桌面（不在则无影响）。
                        sendBroadcast(
                            android.content.Intent(io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_HOME)
                                .setPackage(packageName),
                        )
                    }
                    // 中转端连接页的标题/说明/错误原样镜像过来。
                    val mirrorChanged = title != relayMirrorTitle || detail != relayMirrorDetail || notice != relayMirrorNotice
                    relayMirrorTitle = title
                    relayMirrorDetail = detail
                    relayMirrorNotice = notice
                    if (phase != relayRemotePhase || qr != relayRemoteQr || mirrorChanged) {
                        relayRemotePhase = phase
                        relayRemoteQr = qr
                        renderCurrent()
                    }
                    // 中转端已进入投屏：接收端自动进瘦客户端连 relay(39100) 收流显示。
                    val ip = io.github.gcbond.openhc.settings.RelayPreferences(this).serverIp.ifEmpty { "192.168.43.1" }
                    if (phase == WirelessPhase.PROJECTING.ordinal && !relayViewing && !relayPaused) {
                        relayViewing = true
                        val i = android.content.Intent(this, io.github.gcbond.openhc.relay.RelayClientActivity::class.java)
                        i.putExtra("relay_ip", ip)
                        startActivity(i)
                    } else if (phase == WirelessPhase.IDLE.ordinal) {
                        relayPaused = false
                        // 中转端停止/断开：让接收端投屏页立刻退出，别停在最后一帧（STOP 帧可能因连接关闭丢失，这里兜底）。
                        if (relayViewing) {
                            relayViewing = false
                            sendBroadcast(
                                android.content.Intent(io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_STOPPED)
                                    .setPackage(packageName),
                            )
                        }
                    }
                }
            },
            onConnected = { ok ->
                runOnUiThread {
                    if (ok != relayControlConnected) {
                        relayControlConnected = ok
                        renderCurrent()
                    }
                }
            },
            log = { android.util.Log.i("OpenHC-Relay", it) },
        ).also { it.start() }
    }

    /** 接收模式：开发现服务等待中转扫描/勾选；收到「请连接」后就进瘦客户端并连中转。 */
    private fun startReceiverDiscovery() {
        if (receiverDiscovery != null) return
        receiverDiscovery = io.github.gcbond.openhc.relay.RelayDiscoveryServer(
            infoProvider = {
                val clarity = io.github.gcbond.openhc.settings.ClarityPreferences(this).clarity.ordinal
                val videoPrefs = io.github.gcbond.openhc.settings.VideoPreferences(this)
                try {
                    val screen = io.github.gcbond.openhc.connection.DisplayArea.screenFor(this, settings.fullScreen)
                    val d = io.github.gcbond.openhc.connection.DisplayPlan.resolve(
                        screen, settings.resolution,
                        settings.fps, settings.uiScalePercent,
                        softwareDecode = videoPrefs.softwareDecode,
                        decoderMaxFps = io.github.gcbond.openhc.connection.DisplayPlan.decoderMaxFps(screen, videoPrefs.softwareDecode),
                    )
                    io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo(
                        "", android.os.Build.MODEL ?: "接收端", d.width, d.height, d.fps, clarity, d.dpi, d.density,
                    )
                } catch (_: Exception) {
                    val dm = resources.displayMetrics
                    io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo(
                        "", android.os.Build.MODEL ?: "接收端", dm.widthPixels, dm.heightPixels, 60, clarity,
                    )
                }
            },
            onConnect = { relayIp ->
                // 记下中转端在本网段的 IP：投屏页用它连 relay（有线/多网卡场景尤其关键）。
                io.github.gcbond.openhc.settings.RelayPreferences(this).serverIp = relayIp
                // 不再在“刚点无线连接/被勾选”时就进投屏页：那时还没扫码、没推流，会盖住首页二维码。
                // 进投屏页统一由中转端 RelayControl 的 PROJECTING 状态驱动（见 ensureRelayControlClient 的 onState）。
                android.util.Log.i("OpenHC-Relay", "中转端已就绪，等其开始推流后再自动进入投屏：$relayIp")
            },
            log = { android.util.Log.i("OpenHC-Relay", it) },
        ).also { it.start() }
    }

    /** 扫描同网段开了「接收模式」的设备（后台线程扫，完成后重画首页）。 */
    private fun startRelayScan() {
        if (relayScanning) return
        relayScanning = true
        renderCurrent()
        Thread({
            val list = try { io.github.gcbond.openhc.relay.RelayDiscovery.scan() } catch (_: Exception) { emptyList() }
            runOnUiThread {
                relayScanning = false
                if (!activityGone()) {
                    relayReceivers = list
                    renderCurrent()
                }
            }
        }, "RelayScan").start()
    }

    /** 尝试反射开启 USB 共享网络（需要系统 TETHER_PRIVILEGED 权限，普通应用通常会被拒）。 */
    private fun tryStartUsbTethering(): Boolean {
        return try {
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val cbClass = Class.forName("android.net.ConnectivityManager\$OnStartTetheringCallback")
            // Android 7 这个回调是 abstract class，Proxy 只支持 interface；没有系统权限时本来也会被拒，传 null 即可。
            val cb: Any? = if (cbClass.isInterface) {
                java.lang.reflect.Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { _, _, _ -> null }
            } else {
                null
            }
            val m = android.net.ConnectivityManager::class.java.getMethod(
                "startTethering", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, cbClass,
            )
            m.invoke(cm, 1 /* TETHERING_USB */, false, cb)
            android.util.Log.i("OpenHC-Relay", "已请求开启 USB 共享网络")
            true
        } catch (e: Exception) {
            android.util.Log.w("OpenHC-Relay", "自动开启 USB 共享失败：${e.message}")
            false
        }
    }

    /** 打开系统的网络共享设置：USB 直连做有线中转时，在这里开启「USB 共享网络」(RNDIS)，两端会自动同网段。 */
    private fun openUsbTetherSettings() {
        // 不同 ROM 的网络共享入口不一样：逐级回退，至少能到无线设置/总设置里找到「USB 共享网络」。
        val actions = listOf(
            "android.settings.TETHER_SETTINGS",
            android.provider.Settings.ACTION_WIRELESS_SETTINGS,
            android.provider.Settings.ACTION_SETTINGS,
        )
        for (a in actions) {
            try {
                startActivity(android.content.Intent(a))
                return
            } catch (e: Exception) {
                android.util.Log.w("OpenHC-Relay", "打开 $a 失败：${e.message}")
            }
        }
    }

    /** 打开设置页：先记下「下次连接才生效」各项此刻的值，回来时对比。 */    private fun openSettings() {
        settingsOnEntry = pendingSettingsSnapshot()
        screen = Screen.SETTINGS
        renderCurrent()
    }

    /**
     * 从设置页回首页：有连接正用着旧设置（已经连上，或者已经开始、还在等手机）时，把改了、但要重新连接才生效的项列出来
     * 提醒一下；没在连接时下一次连接自然按新设置，不提醒。
     */
    private fun closeSettings() {
        val before = settingsOnEntry
        settingsOnEntry = null
        wireless.onSettingsClosed()
        screen = Screen.HOME
        renderCurrent()
        if (before == null) return
        val app = application as OpenHcApp
        val wired = app.connection.state.value
        val w = app.wireless.state.value
        val changed = ReconnectReminder.changed(
            before,
            pendingSettingsSnapshot(),
            wiredActive = ReconnectReminder.wiredUsesOldSettings(wired.phase),
            wirelessActive = ReconnectReminder.wirelessUsesOldSettings(w.phase),
        )
        if (changed.isNotEmpty()) showReconnectReminder(changed, w.phase == WirelessPhase.PROJECTING)
    }

    /** 「下次连接才生效」各项的当前值。键和设置页上显示的名字对得上。 */
    private fun pendingSettingsSnapshot(): Map<PendingSetting, String> {
        val audio = AudioPreferences(this)
        val wirelessPrefs = WirelessPreferences(this)
        return PendingSetting.values().associateWith { key ->
            when (key) {
                PendingSetting.FPS -> settings.fps.toString()
                PendingSetting.UI_SCALE -> settings.uiScalePercent.toString()
                PendingSetting.CLARITY -> ClarityPreferences(this).clarity.name
                PendingSetting.FULL_SCREEN -> settings.fullScreen.toString()
                PendingSetting.MEDIA_KEYS -> MediaKeyPreferences(this).enabled.toString()
                PendingSetting.BLUETOOTH_ADDRESS -> settings.manualBluetoothAddress.orEmpty()
                PendingSetting.AUDIO_ENABLED -> audio.enabled.toString()
                PendingSetting.AUDIO_DELAY -> audio.delayMillis.toString()
                PendingSetting.NAVIGATION_STREAM -> audio.navigationStream.toString()
                PendingSetting.MEDIA_STREAM -> audio.mediaStream.toString()
                PendingSetting.WIRELESS_MODE -> wirelessPrefs.carHotspot.toString()
                PendingSetting.CAR_HOTSPOT_NAME -> wirelessPrefs.carHotspotName
                PendingSetting.CAR_HOTSPOT_PASSWORD -> wirelessPrefs.carHotspotPassword
                PendingSetting.CAR_HOTSPOT_BAND -> wirelessPrefs.carHotspotFiveGhz.toString()
            }
        }
    }

    /** 设置页上这一项的名字。 */
    private fun PendingSetting.label(): Int = when (this) {
        PendingSetting.FPS -> R.string.settings_fps
        PendingSetting.UI_SCALE -> R.string.settings_ui_scale
        PendingSetting.CLARITY -> R.string.settings_clarity
        PendingSetting.FULL_SCREEN -> R.string.settings_full_screen
        PendingSetting.MEDIA_KEYS -> R.string.settings_media_keys
        PendingSetting.BLUETOOTH_ADDRESS -> R.string.settings_bt
        PendingSetting.AUDIO_ENABLED -> R.string.settings_audio_enabled
        PendingSetting.AUDIO_DELAY -> R.string.settings_audio_delay
        PendingSetting.NAVIGATION_STREAM -> R.string.settings_audio_navigation_stream
        PendingSetting.MEDIA_STREAM -> R.string.settings_audio_media_stream
        // android4 分支没有 main 的三种无线方式，只有「车机自带热点」一个开关，名字用它的。
        PendingSetting.WIRELESS_MODE -> R.string.settings_car_hotspot
        PendingSetting.CAR_HOTSPOT_NAME -> R.string.settings_car_hotspot_name
        PendingSetting.CAR_HOTSPOT_PASSWORD -> R.string.settings_car_hotspot_password
        PendingSetting.CAR_HOTSPOT_BAND -> R.string.settings_car_hotspot_5g
    }

    /** 列出改了、但要重新连接才生效的项。 */
    private fun showReconnectReminder(changed: List<PendingSetting>, projecting: Boolean) {
        val names = changed.joinToString("\n") { "· " + getString(it.label()) }
        val message = getString(R.string.settings_reconnect_reminder_message, names) +
            if (projecting) "\n\n" + getString(R.string.settings_reconnect_reminder_projection) else ""
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.settings_reconnect_reminder_title)
            .setMessage(message)
            .setPositiveButton(R.string.settings_reconnect_reminder_ok, null)
            .show()
    }

    private fun showSettings() {
        detachProjection()
        val view = settingsView ?: SettingsView(this).also { settingsView = it }
        // 设置页导入了新的配对身份：重新读一遍，首页的提示跟着变。
        view.onIdentityChanged = {
            identity = IdentityLoader.load(this)
            renderCurrent()
        }
        // 设置页的「主题跟随时间」开关：开了就立刻按现在的钟点换一套。
        view.onThemeAutoChanged = { auto ->
            settings.themeAuto = auto
            io.github.gcbond.openhc.ui.Palette.dark = effectiveDark()
            renderCurrent()
        }
        view.render(
            settings = settings,
            systemBluetoothAddress = DeviceInfo.systemBluetoothAddress(this),
            // 「自动读取」按钮：用户手动触发。先直接读一遍——属性、地址文件、系统设置这几类来源不依赖蓝牙服务，
            // 蓝牙关着也读得到；一个能用的都没有时，再在后台把蓝牙打开（最多等 6 秒）读第二遍，
            // 因为安卓 6 以前蓝牙关着时系统接口不给地址。读到的候选值交给车主挑。
            onReadCandidates = { done ->
                Toast.makeText(this, R.string.settings_bt_reading, Toast.LENGTH_SHORT).show()
                Thread({
                    var found = DeviceInfo.bluetoothAddressCandidates(this)
                    if (found.none { it.usable }) {
                        val adapter = BluetoothStatus.adapter(this)
                        if (adapter != null && BluetoothStatus.state(adapter) != BluetoothStatus.State.ON) {
                            val on = BluetoothPower.enableAndWait(adapter)
                            DiagLog.i(
                                "OpenHC-App",
                                if (on) {
                                    "自动读取蓝牙地址：不依赖蓝牙的来源都没有值，车机蓝牙已打开，再读一遍"
                                } else {
                                    "自动读取蓝牙地址：不依赖蓝牙的来源都没有值，车机蓝牙也打不开（可能由另一个模块管理），照常返回"
                                },
                            )
                            found = DeviceInfo.bluetoothAddressCandidates(this)
                        }
                    }
                    runOnUiThread { if (!activityGone()) done(found) }
                }, "openhc-bt-read").start()
            },
            // 设置页「让车机连这台手机」：先回首页（连接码、进度都在首页显示），再让车机主动拨这台手机。
            onReconnectPhone = { address ->
                screen = Screen.HOME
                renderCurrent()
                wirelessStart.reconnect(address)
            },
            onBack = {
                wireless.onSettingsClosed()
                screen = Screen.HOME
                renderCurrent()
            },
            onToggleTheme = ::applyTheme,
        )
        setContent(view)
    }

    private fun showProjection() {
        val decoder = if (projectionWireless) wireless.decoder.value else controller.decoder.value
        val state = if (projectionWireless) wireless.state.value.projection else controller.state.value
        val resets = if (projectionWireless) wireless.touchResets.value else controller.touchResets.value

        val view = projectionView ?: ProjectionView(this).also { projectionView = it }
        val frame = projectionFrame ?: FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            projectionFrame = this
        }
        // 只在刚进投屏页时把视图挂上去；投屏中的状态变化（画面尺寸、首帧、回控就绪）只更新内容。
        // 以前每份状态都换一个新 FrameLayout 重新挂 SurfaceView，Surface 被反复销毁重建，会黑闪、白解一段码。
        if (view.parent !== frame) {
            (view.parent as? ViewGroup)?.removeView(view)
            frame.addView(view, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        view.fullScreen = io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen
        view.immersive = true
        view.setVideoSize(state.videoWidth, state.videoHeight)
        view.onInput = { input: HiSightInput ->
            if (projectionWireless) wireless.sendInput(input) else controller.sendInput(input)
        }
        view.attachDecoder(decoder)
        // touchResets 变了就重置一次触摸状态（发送端报告触摸对不上时）。
        if (view.tag != resets) {
            view.tag = resets
            view.resetTouches()
        }

        val message = when {
            state.decoderProblem != null -> getString(R.string.projection_decoder_problem, state.decoderProblem)
            !state.firstFrame -> getString(R.string.projection_waiting_frame)
            else -> ""
        }
        val overlay = projectionOverlay ?: TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 15f
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
            frame.addView(
                this,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(12)
                    topMargin = dp(12)
                },
            )
            projectionOverlay = this
        }
        if (overlay.text != message) overlay.text = message
        overlay.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        setContent(frame)
    }

    /** 换页时把投屏视图从窗口上摘下来（Surface 还给解码器前要先断开）。 */
    private fun detachProjection() {
        projectionView?.let { view ->
            if (view.parent != null) (view.parent as ViewGroup).removeView(view)
            view.attachDecoder(null)
        }
    }

    private fun setContent(view: android.view.View) {
        if (root.childCount == 1 && root.getChildAt(0) === view) return
        root.removeAllViews()
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        logLifecycle("onResume")
        // 「跟随时间」开着时，跨过 6 点 / 18 点回到前台就换一套配色。
        val dark = effectiveDark()
        if (io.github.gcbond.openhc.ui.Palette.dark != dark) {
            io.github.gcbond.openhc.ui.Palette.dark = dark
            renderCurrent()
        }
        // 从桌面回来：中转端仍在持续推流，直接重新进投屏页重连 relay 拿画面，不重启中转端连接。
        if (relayPaused) {
            relayPaused = false
            if (relayRemotePhase == WirelessPhase.PROJECTING.ordinal) {
                relayViewing = true
                val i = android.content.Intent(this, io.github.gcbond.openhc.relay.RelayClientActivity::class.java)
                i.putExtra("relay_ip", io.github.gcbond.openhc.settings.RelayPreferences(this).serverIp.ifEmpty { "192.168.43.1" })
                startActivity(i)
            }
        }
        // 手机点「车机」图标暂停投屏时要回车机桌面，只在界面在前台时处理（见 CarHome）。
        io.github.gcbond.openhc.connection.CarHome.attach(this)
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        root.post {
            val bar = navigationBarHeight()
            if (bar > 0) io.github.gcbond.openhc.connection.DisplayArea.measuredNavigationBarHeight = bar
        }
        wireless.onAppForeground()
        // 正在等 USB 授权时被别的应用抢走前台，回来要补一次：授权其实给了就直接继续，没给就重新弹框。
        // 必须排在 startIfPlugged 之前——它只在「没在连接」时才动手，等授权时是有连接的。
        controller.onUiForeground()
        // 回到前台时手机插着、没在连接、也没在这次插入上点过停止：当作刚插上（插线优先）。
        // 还没同意过 VPN 授权时不自动弹授权框（拒绝后每次回到前台都会弹），等用户点首页的按钮。
        // 不需要 VPN 授权也能连（没有授权就走用户态协议栈），所以插着就自动开始。
        controller.startIfPlugged { requestStart(StartKind.PLUGGED) }
    }

    override fun onPause() {
        logLifecycle("onPause")
        io.github.gcbond.openhc.connection.CarHome.detach(this)
        super.onPause()
    }

    private fun navigationBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [io.github.gcbond.openhc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumeKey(event)) return true
        return io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // 音量键按下时已经调过（见 handleVolumeKey），抬起也吃掉，免得系统再调一次。
        if (CallVolumeKeys.isVolumeKey(keyCode) && CallVolumeGate.active()) return true
        return io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)
    }

    /**
     * 通话声音在响时，车机音量键改成调通话音量。
     *
     * 为什么要在界面里接住：通话那一路的音轨在 `STREAM_VOICE_CALL` 上，而我们没走通话模式，车机的音量键
     * 只调 `STREAM_MUSIC`，通话中按音量键完全没反应（rk3399 实测）。车机音量键是物理按键，只会派给前台窗口，
     * 所以只能在前台窗口这一层拦。
     *
     * 只在按下（且不是自动重复）时调一次，抬起直接吃掉；不接住时返回 false，交还系统照常调媒体音量。
     */
    private fun handleVolumeKey(event: KeyEvent): Boolean {
        if (!CallVolumeKeys.isVolumeKey(event.keyCode)) return false
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val adjust = CallVolumeKeys.adjust(inCall = CallVolumeGate.active(), keyCode = event.keyCode) ?: return false
        val manager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            manager.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, adjust, AudioManager.FLAG_SHOW_UI)
            DiagLog.i(
                TAG,
                "通话中按音量键：调到通话音量 ${if (adjust > 0) "加" else "减"}，现在 " +
                    "${manager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/" +
                    "${manager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}",
            )
            true
        } catch (e: RuntimeException) {
            DiagLog.w(TAG, "通话中按音量键没调成（${e.javaClass.simpleName}：${e.message}），交还系统")
            false
        }
    }

    /**
     * 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
     *
     * android4-support 分支：安卓 4.x 没有 OnBackPressedDispatcher / 预测性返回，只能走这个旧回调。
     * lint 的 GestureBackNavigation 是针对新系统的提醒，这里按设计忽略。
     */
    @Deprecated("安卓 4.x 上没有 OnBackPressedDispatcher")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        when (screen) {
            Screen.SETTINGS -> closeSettings()
            Screen.PROJECTION -> {
                screen = Screen.HOME
                renderCurrent()
            }
            Screen.HOME -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            if (BootStart.waitForCable(this)) {
                DiagLog.i(TAG, "开机自动打开：开始等插线")
                requestStart(StartKind.BOOT)
            } else {
                DiagLog.i(TAG, "开机自动打开：不等插线（插线时由系统拉起本应用再开始有线），无线自动连手机")
            }
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            DiagLog.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            handleUsbAttach(intent)
        }
    }

    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // 任务最初是插线拉起的话，从「最近任务」重开时系统会把那次的 Intent 再给一遍，那不是插线。
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // 被「设备接入」拉起，说明用户在系统框里同意过用本应用打开手机：之后有线会话先等系统自动授权。
        settings.usbAttachAccepted = true
        DiagLog.i(TAG, "插线拉起")
        // 这次「接入」是不是真的插上了手机（不是手机切换模式时的重新枚举）：真插上了就插线优先，让无线让出。
        controller.checkPlug { real ->
            if (real) requestStart(StartKind.PLUGGED) else requestStart(StartKind.USB_ATTACHED)
        }
    }

    private fun requestStart(kind: StartKind) {
        // 真插上了手机（插线优先）：手机已经经蓝牙连上无线就不管插线（多半是在充电），无线照常用；
        // 还在等手机（扫码、等回连、车机在拨）就让给有线。其它来由（点开始、开机等插线）照原规则：无线在进行就不开始。
        val blocked = if (kind == StartKind.PLUGGED) wireless.phoneOnWireless else wireless.blocksWired
        if (blocked) {
            // 两种连接同时只能有一种：插线拉起时只记一笔，用户点开始时给出原因。
            DiagLog.i(TAG, "无线连接正在进行，不开始有线连接（$kind）")
            if (kind == StartKind.START) {
                controller.reportBlocked(Notice.StartFailed(getString(R.string.wireless_notice_wireless_active)))
            }
            return
        }
        pendingStart = kind
        askNextPermission()
    }

    /** 开始前的运行时权限按顺序问，每样只自动问一次；问完（同意与否）接着 [continueStart]。 */
    private fun askNextPermission() {
        if (pendingStart == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
            return
        }
        val audio = AudioPreferences(this)
        if (audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        continueStart()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_NOTIFICATION -> askNextPermission()
            REQ_MIC -> {
                if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                    DiagLog.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                    Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
                }
                askNextPermission()
            }
            // 无线连接/车机主动拨号前申请的权限：给了就接着开始。
            WirelessStartFlow.REQUEST_CODE -> wirelessStart.onPermissionResult()
        }
    }

    private fun continueStart() {
        val kind = pendingStart ?: return
        pendingStart = null
        // 开始连接一般不问 VPN 授权：有线在没有授权时会自己改走用户态协议栈（不建 TUN、不需要任何特权），
        // 功能一样，没必要为了这件事打断用户。
        // 例外是设置里选了「总是 TUN」：那一档没有授权就完全连不上（用户明确要 TUN，不能偷偷降级），
        // 这时直接拉起系统授权页，否则「授权 VPN（必须）」按钮点了等于什么都没发生。
        if (WiredNetworkPreferences(this).mode == WiredNetworkMode.TUN) {
            when (VpnConsent.request(this, REQ_VPN)) {
                VpnConsent.Status.Granted -> dispatch(kind)
                is VpnConsent.Status.NeedsUserConsent -> {
                    // 等 onActivityResult 回来再 dispatch；期间用户再点开始不算数，先记着。
                    pendingStart = kind
                }
                is VpnConsent.Status.Unavailable -> {
                    controller.reportBlocked(Notice.VpnUnavailable(getString(R.string.vpn_dialog_missing)))
                }
            }
            return
        }
        dispatch(kind)
    }

    @Deprecated("安卓 4.x 上没有 Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 设置页「导出日志」：系统「另存为」界面选完目录回来，把日志写进去。
        if (requestCode == LogExport.REQ_SAVE) {
            val uri = if (resultCode == RESULT_OK) data?.data else null
            Toast.makeText(this, LogExport.finishSave(this, uri), Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == io.github.gcbond.openhc.ui.REQ_VPN_FROM_SETTINGS) {
            // 设置页的「去授权」回来了：只更新设置页显示，不开始连接。
            val granted = resultCode == RESULT_OK && VpnConsent.isGranted(this)
            DiagLog.i(TAG, if (granted) "设置页：用户同意了 VPN 授权，有线连接将走 TUN" else "设置页：用户没有同意 VPN 授权")
            renderCurrent()
            return
        }
        if (requestCode != REQ_VPN) return
        // 「授权 VPN（必须）」按钮拉起的系统授权页回来了：同意就直接开始这次连接（pendingStart 是点按钮时记下的）。
        // 不同意就留在首页，提示还是「需要授权」——那一档没有授权确实连不上。
        val kind = pendingStart
        pendingStart = null
        if (resultCode == RESULT_OK && VpnConsent.isGranted(this)) {
            DiagLog.i(TAG, "用户同意 VPN 授权：有线连接走 TUN")
            if (kind != null) dispatch(kind)
            renderCurrent()
        } else {
            DiagLog.i(TAG, "用户没有同意 VPN 授权")
            controller.reportBlocked(Notice.VpnConsentRequired)
        }
    }

    private fun dispatch(kind: StartKind) {
        // 真插上了手机（插线优先）：无线还在等手机（扫码等待、车机在拨）就让给有线。
        if (kind == StartKind.PLUGGED) wireless.yieldToWired()
        when (kind) {
            StartKind.START, StartKind.BOOT -> controller.start()
            StartKind.USB_ATTACHED, StartKind.PLUGGED -> controller.onUsbAttached()
        }
    }

    private companion object {
        const val TAG = "OpenHC-App"
        const val REQ_NOTIFICATION = 1001
        const val REQ_MIC = 1002
        const val REQ_VPN = 1003
    }
}
