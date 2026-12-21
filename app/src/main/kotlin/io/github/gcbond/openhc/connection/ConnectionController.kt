package io.github.gcbond.openhc.connection

import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.NearbySession
import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.auth.AuthMode
import io.github.gcbond.openhc.core.auth.HcError
import io.github.gcbond.openhc.core.auth.ServiceId
import io.github.gcbond.openhc.core.auth.StsComposition
import io.github.gcbond.openhc.core.session.EndReason
import io.github.gcbond.openhc.core.session.ReceiverConfig
import io.github.gcbond.openhc.core.session.ReceiverSession
import io.github.gcbond.openhc.core.session.SessionAction
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLayer
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.relay.RelayServer
import io.github.gcbond.openhc.relay.RemoteAudioSink
import io.github.gcbond.openhc.relay.RemoteVideoSink
import io.github.gcbond.openhc.settings.RelayPreferences
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.media.VideoStallWatch
import io.github.gcbond.openhc.platform.media.VideoStats
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDescriber
import io.github.gcbond.openhc.platform.usb.UsbStage
import io.github.gcbond.openhc.platform.usb.WiredEndReason
import io.github.gcbond.openhc.connection.stack.UsbSocketRunner
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.usb.WiredNetwork
import io.github.gcbond.openhc.platform.usb.WiredSession
import io.github.gcbond.openhc.platform.usb.WiredSessionConfig
import io.github.gcbond.openhc.platform.usb.WiredState
import io.github.gcbond.openhc.platform.usb.WiredTimeouts
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.StsVariantPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.settings.WiredNetworkPreferences
import io.github.gcbond.openhc.settings.WiredRoute
import io.github.gcbond.openhc.settings.WiredRoutePolicy
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 有线投屏的总调度：一次连接从开始到收尾、拔线重插的闸门、界面状态。进程内唯一（应用对象持有），
 * 有连接要求期间由前台服务 [ConnectionService] 保活，切到后台也不断。
 *
 * 一次连接里各零件的接线顺序：
 * 1. 读身份资产、查 VPN 授权、打开信任库、定蓝牙地址和画布、选控制端口，建 [ReceiverConfig]（声明接受触摸）；
 * 2. 起前台服务；用 [SocketRunner] 跑 [ReceiverSession]：控制监听绑通配地址，只接受连到车机 IP 的连接；
 * 3. 收到 ControlListening(端口) 后，用 nearby 按这个端口和配置里同一个蓝牙地址生成 carInfo，开 [WiredSession] 等手机
 *    （监听事先绑在通配地址上，网卡就绪时不用再绑）；
 * 4. 收到 VideoNegotiated 时在协议线程上建 [VideoDecoder] 接到会话的视频回调，之后每帧同步送进解码器；
 * 5. 会话事件、有线状态映射成 [ConnectionSignal]，归并成 [state] 给界面。
 *
 * 收尾（不管哪头先结束，都要带走另一头）：执行器 close（趁链路还在发 TEARDOWN、关全部连接）→ 解码器 close →
 * 稍等让最后几个包经 USB 发出 → 有线会话 stop → 等到它报 Ended 才算结束，之后才能开下一次
 * （同一进程同时只能有一个有线会话）。界面显示最先结束的那一头的原因。
 *
 * 发过 carInfo 的连接结束后不立刻重开：手机约 1.5 秒后才退回普通状态，这时发 carInfo 它不理。
 * 先按 [AUTO_RETRY_DELAYS_MS] 的节奏自动再发，过了前几档就固定每 30 秒一直试（不放弃，直到用户停止）；
 * 手机被拔下 5 秒以上再插回时 [ReplugGate] 会立刻开始下一次，手机中途重新出现也会把等待提前。
 *
 * 线程：除 [sendInput]（主线程，直接投到协议线程）外，调度都在自己的 [HandlerThread] 上串行执行；
 * 公开方法可以在任意线程调用。
 */
class ConnectionController(context: Context) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Connection").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    /** 信任库目录：不参与备份的应用私有目录。第一次取会建目录，所以留到调度线程上用到时再取。 */
    private val trustDir by lazy { io.github.gcbond.openhc.compat.Compat.noBackupDir(app, TRUST_DIR) }

    /** 老系统上信任库的外置备份目录（重装 APK 后从这里恢复配对记录）；安卓 4.4 起为 null。 */
    private val trustBackupDir by lazy { io.github.gcbond.openhc.compat.Compat.legacyTrustBackupDir(app) }

    private val mutableState = MutableStateFlow(ConnectionUiState())

    /** 界面看的连接状态。 */
    val state: StateFlow<ConnectionUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（发送端报告状态对不上、或回控刚就绪时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：用户要求连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    /** 用户要求连接（从开始到停止，含等拔线重插）。 */
    private var connectionWanted = false

    /** 用户在手机插着时点了「停止」：界面回到前台时不再自动开始（见 [startIfPlugged]）。只在调度线程上读写。 */
    private var stoppedWhilePlugged = false
    private var attempt: Attempt? = null
    private var attemptCounter = 0
    private val gate = ReplugGate(REPLUG_ABSENT_MS)
    private var gatePolling = false

    /** 自动重连：已经试了几次、有没有排着队的重试；上次会话结束的时刻（手机重新出现时据此提前重试）。只在调度线程上访问。 */
    private var autoRetries = 0
    private var autoRetryPosted = false
    private var lastFinishAt = 0L

    /**
     * 最近一次有线会话用过的控制端口。会话收尾时清掉持久化的 pendingControlPort（避免下次冷启动误复用），
     * 但在内存里留一会儿：手机断线后若还停在 USB 网卡状态，自动重连要靠它接管（见 [resumableNcmPort]）。
     */
    private var lastWiredPort = 0
    private var lastWiredPortAt = 0L

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /** 首页「开始」。 */
    fun start() = post {
        stoppedWhilePlugged = false
        onStartRequest(StartTrigger.BUTTON)
    }

    /** 应用被「设备接入」拉起（插线）。手机重新枚举也会走到这里，按 [StartPolicy] 忽略。 */
    fun onUsbAttached() = post {
        // 闸门关着时的「接入」多半是手机切换模式的重新枚举（例如用户点了停止之后手机退回普通状态），不算重新插线。
        if (gateOpen()) stoppedWhilePlugged = false
        kickPendingRetry()
        onStartRequest(StartTrigger.USB_ATTACH)
    }

    /**
     * 这次「设备接入」算不算真的插上了手机：没在连接，闸门开着（这次插入没用过，或手机拔下够久）。手机切换模式时的
     * 重新枚举闸门关着，不算。结果在主线程回调。
     */
    fun checkPlug(result: (Boolean) -> Unit) = post {
        val real = attempt == null && !connectionWanted && gateOpen()
        mainHandler.post { result(real) }
    }

    /**
     * 界面回到前台时：手机插着、没在连接、闸门开着、用户也没在这次插入上点过「停止」，就在主线程上调 [start]（当作刚插上）。
     */
    fun startIfPlugged(start: () -> Unit) = post {
        if (!phonePresent()) {
            stoppedWhilePlugged = false
            return@post
        }
        if (attempt == null && !connectionWanted && !stoppedWhilePlugged && gateOpen()) {
            DiagLog.i(TAG, "界面回到前台时手机插着：当作刚插上")
            mainHandler.post(start)
        }
    }

    /** 车机上插着华为 / 荣耀手机（首页据此给出「连接插着的手机」）。任意线程可调。 */
    fun phonePlugged(): Boolean = phonePresent()

    /**
     * 界面回到前台：正在等 USB 授权的话补一次。
     *
     * 车机上插线常被别的应用抢到前台，用户去关掉它时系统的授权框会被当成「取消」，或者用户压根没点。
     * 这里让平台层立刻复查授权、没给就重新弹框，用户不用自己发现「卡住了」再去拔线。
     */
    fun onUiForeground() = post {
        attempt?.wired?.onUiForeground()
    }

    /** 等拔线重插时，用户坚持马上再试（例如手机其实已经换过）。 */
    fun retryNow() = post {
        if (attempt != null) return@post
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /** 首页「停止」：本次连接按顺序收尾，不再自动重连。 */
    fun stop() = post {
        connectionWanted = false
        cancelAutoRetry()
        // 手机还插着时用户点了停止：这次插入不再自动开始，拔下重插（或点开始）再说。
        stoppedWhilePlugged = phonePresent()
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        DiagLog.i(TAG, "用户停止第 ${current.id} 次连接")
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面那边就开始不了（例如用户没同意 VPN 授权）。 */
    fun reportBlocked(notice: Notice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) return@post
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis(), trustBackupDir)?.let {
                DiagLog.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        gate.disarm()
        connectionWanted = true
        beginAttempt()
    }

    /**
     * 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住：
     * 任务里抛出的异常会让整个执行器退出。
     */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.post {
            try {
                current.session.sendInput(input)
            } catch (e: IllegalStateException) {
                // 两边的按下状态对不上（例如回控就绪前的按下没发出去）：清本地状态，下一次按下重新开始。
                DiagLog.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                DiagLog.w(TAG, "触摸不合法，丢弃：${e.message}")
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

    /** 前台服务起不来（例如安卓 14 起前台服务的前置条件不满足）。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        if (current == null) {
            block(Notice.StartFailed(message))
        } else {
            current.causes.onFailure(message)
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        DiagLog.w(TAG, "前台服务被系统结束，停止连接")
        wantsForeground = false
        connectionWanted = false
        val current = attempt
        apply(ConnectionSignal.StopRequested)
        if (current != null) {
            current.causes.onUserStop()
            teardown(current)
        }
    }

    // ---------------------------------------------------------------- 开始

    private fun onStartRequest(trigger: StartTrigger) {
        val decision = StartPolicy.decide(trigger, connectionWanted || attempt != null, gateOpen())
        DiagLog.i(TAG, "开始请求（$trigger）：$decision")
        when (decision) {
            StartDecision.IGNORE -> Unit
            StartDecision.START -> {
                gate.disarm()
                connectionWanted = true
                beginAttempt()
            }
            StartDecision.WAIT_FOR_REPLUG -> {
                connectionWanted = true
                if (!requestForeground()) {
                    block(Notice.StartFailed(FOREGROUND_FAILED))
                    return
                }
                apply(ConnectionSignal.ReplugWaiting(unplugged = gate.phoneAway))
                ensureGatePolling()
            }
        }
    }

    private fun beginAttempt(autoRetry: Boolean = false) {
        if (attempt != null) return
        // 用户重新开始 / 闸门放行：之前的自动重试计数作废，下次断线又从最短的间隔数起。
        if (!autoRetry) cancelAutoRetry()
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return block(Notice.IdentityMissing)
            is IdentityLoader.Result.Invalid -> return block(Notice.IdentityInvalid(loaded.reason))
        }
        // 有线走哪条路由设置决定（自动 / 总是 TUN / 总是用户态协议栈，见 WiredRoutePolicy）。
        // VPN 授权不是前提：自动模式下没授权就降级到用户态协议栈。这里只记一笔，方便对着诊断日志看这次走的是哪条路。
        // 记三态而不只是「有 / 无」：系统不让用 VPN（Unavailable）和「车主还没同意」要分开看，前者点设置里的按钮也没用。
        val consent = VpnConsent.check(app)
        val vpnGranted = consent === VpnConsent.Status.Granted
        val wiredRoute = WiredRoutePolicy.decide(WiredNetworkPreferences(app).mode, vpnGranted)
        val consentText = when (consent) {
            VpnConsent.Status.Granted -> "有"
            is VpnConsent.Status.NeedsUserConsent -> "无（车主还没在系统框里同意，可在设置页点「去授权」）"
            is VpnConsent.Status.Unavailable -> "无（系统不让用：${consent.reason}）"
        }
        DiagLog.i(TAG, "VPN 授权：$consentText；有线方式：${wiredRoute.reason}")
        val trustStore = try {
            FileTrustStore.open(trustDir, trustBackupDir)
        } catch (e: TrustStoreCorruptException) {
            return block(Notice.TrustStoreCorrupt(e.message ?: ""))
        } catch (e: IOException) {
            return block(Notice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
        }
        // 读不到真实蓝牙地址（安卓 6 起普通应用拿不到，老车机也可能没写在属性里）时，不再把
        // 02:00:00:00:00:00 占位值当身份发出去：手机可能不认这台车，首次配对成功后免码回连验签失败（错误 17）。
        // 改用由安卓 ID 推出的固定代用地址，每次连接都一样，手机把车机认成同一台车。手填、系统属性的真实地址优先。
        val bluetooth = BluetoothAddressPolicy.choose(DeviceInfo.systemBluetoothAddress(app), settings.manualBluetoothAddress)
            .let { picked ->
                if (picked.address != null) {
                    picked
                } else {
                    BluetoothChoice(FixedBluetoothAddress(app).address(), BluetoothSource.GENERATED)
                }
            }
        if (bluetooth.source == BluetoothSource.GENERATED) {
            DiagLog.i(
                TAG,
                "车机蓝牙地址没读到，有线连接改用固定代用地址 ${bluetooth.address}（每次连接相同；无线连接仍需真实地址）。" +
                    DeviceInfo.describeForLog(app),
            )
        }
        // 配对记录里存着配对当时用的本机认证身份（由当时的蓝牙地址算出）。蓝牙地址来源在两次连接之间变了
        // （蓝牙开/关、系统属性一时读不到），算出的 deviceId 就跟着变：手机把车机当成另一台车，免码回连失败，
        // 只能删掉手机上的记录重新配对。没手填地址时沿用已配对的身份，车机在手机眼里还是同一台车；
        // 手填地址变了是用户有意换身份（设置页有说明），照新地址算。
        val computedDeviceId = NearbySession.deviceId(identity.host, bluetooth.address)
        val deviceIdOverride = if (bluetooth.source == BluetoothSource.MANUAL) null else storedDeviceId(trustStore, identity)
        // 免码回连被手机验签拒绝后依次换拼法（见 StsVariantPreferences）；首次配对不受影响。
        val stsVariant = StsVariantPreferences(app).current()
        val fullScreen = settings.fullScreen
        val videoPrefs = VideoPreferences(app)
        val screen = DisplayArea.screenFor(app, fullScreen)
        val decoderMaxFps = DisplayPlan.decoderMaxFps(screen, videoPrefs.softwareDecode)
        val autoFpsCap = DisplayPlan.autoMaxFps()
        val display = try {
            DisplayPlan.resolve(
                screen,
                settings.resolution,
                settings.fps,
                settings.uiScalePercent,
                softwareDecode = videoPrefs.softwareDecode,
                decoderMaxFps = decoderMaxFps,
                autoFpsCap = autoFpsCap,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("屏幕参数不对：${e.message}"))
        }
        DisplayArea.activeFullScreen = fullScreen
        val clarity = ClarityPreferences(app).clarity
        // 上次发出去的 carInfo 还没收尾（进程被杀过），或手机还停在 USB 网卡状态：必须复用那个端口，手机是拿它来连的。
        val pendingPort = settings.pendingControlPort
        val resumePort = if (pendingPort > 0) pendingPort else resumableNcmPort()
        val port = if (resumePort > 0) {
            DiagLog.i(TAG, "接管上次没完成的连接：复用控制端口 $resumePort（手机可能已经切成 USB 网卡）")
            resumePort
        } else {
            try {
                pickControlPort()
            } catch (e: IOException) {
                return block(Notice.StartFailed("找不到能用的端口：${e.message}"))
            }
        }
        val audio = AudioPreferences(app).toSettings()
        val micGranted = MicPermission.granted(app)
        val mic = AudioPreferences(app).micSettings(micGranted)
        val config = try {
            ReceiverConfig(
                identity = identity,
                bluetoothAddress = bluetooth.address,
                localIp = CAR_IP,
                controlPort = port,
                display = display.withClarity(clarity),
                authEnvelopeVersion = identity.authEnvelopeVersion,
                trustStore = trustStore,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                audio = audio,
                mic = mic,
                deviceIdOverride = deviceIdOverride,
                stsVariant = stsVariant,
            )
        } catch (e: IllegalArgumentException) {
            return block(Notice.StartFailed("配置不合法：${e.message}"))
        }
        if (!requestForeground()) return block(Notice.StartFailed(FOREGROUND_FAILED))

        val grace = UsbAutoConnectPolicy.permissionGraceMs(UsbAutoConnect.isEnabled(app), settings.usbAttachAccepted)
        val current = Attempt(++attemptCounter, identity, config, grace, resumePort, autoRetry)
        attempt = current
        inputTarget = current
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接：蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…" +
                (if (deviceIdOverride != null && deviceIdOverride != computedDeviceId) {
                    "（沿用配对时的身份，按当前地址算是 ${computedDeviceId.take(4)}…）"
                } else "") +
                "，画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}（界面大小 ${settings.uiScalePercent}%）GOP ${display.gop}" +
                "，解码 ${if (videoPrefs.softwareDecode) "软件" else "硬件优先"}" +
                "（解码器上限 ${decoderMaxFps.let { if (it > 0) "$it 帧" else "查不到" }}" +
                "，自动帧率${if (autoFpsCap > 0) "封顶 $autoFpsCap 帧" else "不封顶"}）" +
                "（全屏${if (DisplayArea.activeFullScreen) "开" else "关，让出底部导航栏 ${DisplayArea.navigationBarHeight(app)} 像素"}），控制端口 $port，" +
                "已配对手机 ${trustStore.peerCount} 台，USB 授权宽限 ${grace}ms，免码签名方案 ${StsComposition.fromCode(stsVariant).label}",
        )
        DiagLog.i(TAG, "第 ${current.id} 次连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        DiagLog.i(TAG, "第 ${current.id} 次连接的声音设置：${audio ?: "关（不声明扬声器）"}")
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接的车机麦克风：" +
                (mic?.toString() ?: if (micGranted) "关（设置里关了，不声明麦克风）" else "不声明（没有录音权限）"),
        )
        // 用户态协议栈模式下 runner 不能启：它会把 session 启动掉（一个 session 只能 start 一次），
        // 而且它监听的端口在内核里，手机经 USB 网卡发来的连接到不了那儿。
        // 那条路要等手机切成 USB 网卡、WiredSession 把链路交上来才建 UsbSocketRunner。
        // 必须用 startWired 里同一个判定结果（设置说了算），不能只看 VPN 授权：
        // 设置选「用户态协议栈」但授权还在时，!vpnGranted 是 false，会先启内核 runner，
        // 接着 startWired 又建 UsbSocketRunner 调 session.start，撞「start 只能调用一次」直接死。
        current.route = wiredRoute
        current.userStackMode = wiredRoute.userStack
        apply(ConnectionSignal.AttemptStarted(current.id))
        if (current.userStackMode) {
            // 用户态协议栈模式下没有内核监听，等不来 ControlListening 事件，必须自己先把有线流程推起来：
            // 发 carInfo 让手机切成 USB 网卡 → 链路交上来 → 才建 UsbSocketRunner（它会调用 session.start，
            // 那个 Listen 动作由它自己在用户态栈上开，端口就是 carInfo 里这个）。
            startWired(current, port)
        } else {
            current.runner.start()
        }
        current.relayServer?.start()
        watchTermination(current)
    }

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: Notice) {
        DiagLog.w(TAG, "不能开始：$notice")
        connectionWanted = false
        apply(ConnectionSignal.Blocked(notice))
        releaseForeground()
    }

    // ---------------------------------------------------------------- 一次连接

    /** 一次连接持有的全部资源。 */
    private inner class Attempt(
        val id: Int,
        val identity: IdentityAssets,
        val config: ReceiverConfig,
        val permissionGraceMs: Long,
        /** 接管上一次没完成的连接时要复用的控制端口；0 表示正常从头开始。 */
        val resumePort: Int = 0,
        /** 自动重连发起的（不是用户点的）：等手机切换的上限更短，见 [AUTO_RETRY_SWITCH_MS]。 */
        val autoRetry: Boolean = false,
    ) {
        /** 这次连接开始的时间，收尾时据此判断它是不是稳定跑过（[HEALTHY_SESSION_MS]）。 */
        val startedAt: Long = SystemClock.elapsedRealtime()

        /** 是否“中转手机”模式：本机不解码/不放音，音视频经 TCP 转发给车机瘦客户端。 */
        val relayEnabled = RelayPreferences(app).isRelay

        /** 中转服务端：车机瘦客户端连进来，收输入、发音视频；非中转模式为 null。 */
        val relayServer: RelayServer? = if (relayEnabled) {
            RelayServer(
                RelayPreferences(app).port,
                onInput = { input -> sendInput(input) },
                onControl = { cmd ->
                    if (cmd == io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP) this@ConnectionController.stop()
                },
                log = { msg -> DiagLog.i(TAG, "[relay] $msg") },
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

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上发给手机。 */
        val keys = MediaKeys.Target("有线 #$id") { key ->
            if (!tearingDown) post { MediaKeys.sendNow("有线 #$id", key, session::sendInput) }
        }

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。车机这边的焦点变化（别的应用抢走焦点等）
         * 投到协议线程上发给手机；媒体焦点拿着与否报给 [MediaKeys]（媒体按钮会话跟着它建和关）。
         * 中转模式下不放声音（audio=null），改由 [remoteAudioSink] 转发给车机。
         */
        val audio: AudioOutput? = if (relayEnabled) null else {
            AudioOutput(
                app, id,
                mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
                tellPhone = { change -> post { session.sendAudioFocus(change) } },
                retryAudio = { post { session.retryAudioSetup(SystemClock.elapsedRealtime()) } },
            )
        }

        /** 车机麦克风入口：麦克风回调在协议线程上，采到的声音经执行器投回协议线程送出；收尾时同样在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, id)
        private val audioListener: AudioStreamListener = audio ?: remoteAudioSink ?: AudioStreamListener.NONE
        val session: ReceiverSession = ReceiverSession(config, sink, audioListener, mic)
        /**
         * 有线连接的用户态协议栈执行器。
         *
         * 只有 [WiredSessionConfig.NetworkMode.USER_STACK] 模式才会创建：那时没有 TUN，
         * 由它自己从 USB 网卡读帧、跑 TCP、把数据交给 [session]。
         * 无线连接和 TUN 模式都是 null，走 [runner]。
         */
        var usbRunner: UsbSocketRunner? = null

        /**
         * 这次连接的有线部分走用户态协议栈。
         *
         * 这时 [runner] 全程不启动：一个 [session] 只能被 start 一次，两个执行器都启会撞车；
         * 而且 [runner] 用的是内核 socket，手机在 USB 网卡上的流量根本到不了它，启了也没用。
         * 协议线程、收发、定时全由 [usbRunner] 一个人管。
         */
        var userStackMode: Boolean = false

        /** 这次连接定的有线路由（设置 + VPN 授权一起决定）；[userStackMode] 与它同源。 */
        var route: WiredRoute = WiredRoute(userStack = false, reason = "")

        /** 本次认证方式（手机握手应答后才有）；免码回连失败时据此判断换不换签名方案。 */
        var authMode: AuthMode? = null

        /** 这次连接已因手机验签拒绝换过签名方案（一条连接只换一次）。 */
        var stsVariantAdvanced: Boolean = false

        val runner: SocketRunner = SocketRunner(
            session,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Session-$id", log = { DiagLog.i(TAG_SESSION, "[$id] $it") }),
        )

        /**
         * 把任务投到当前真正在跑的那个执行器上。
         *
         * 上层（触摸、媒体键、音频焦点、麦克风）只认这个入口，不关心走的是 TUN 还是用户态协议栈。
         * 用户态协议栈模式要等手机切成 USB 网卡、[usbRunner] 建好才开始收任务；在那之前丢掉即可
         * （那时会话还没连上手机，输入本来也没意义）。
         */
        fun post(task: (Long) -> List<SessionOutput>) {
            if (!userStackMode) {
                runner.submit(task)
                return
            }
            (usbRunner ?: return).submit(task)
        }

        init {
            mic.attach { bytes, done ->
                post { now ->
                    done()
                    session.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = EndCauseTracker()
        var wired: WiredSession? = null
        var wiredEnded = false
        var replugRequired = false
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 有线会话在等手机切成 USB 网卡（已发 carInfo）。 */
        var waitingForSwitch = false
        var switchWatchRunning = false
        val switchAbsence = AbsenceTimer()

        /** 等切换时手机已经连续拔下够久：拔线重插的要求已经满足，下一次不用再等。 */
        var replugSatisfied = false

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        /** 这次连接已经落盘的投屏层诊断条数（超过上限后只进 logcat）。在协议线程上。 */
        var hisightDiags: Int = 0

        /** 这次连接已经落盘的会话层 / 设备会话层诊断条数（超过上限后只进 logcat）。在协议线程上。 */
        var sessionDiags: Int = 0

        /** 已经补发过几次「请手机接着推流」的 PLAY，以及上一次补发的时间（毫秒，elapsedRealtime）。 */
        @Volatile
        var resumeNudges: Int = 0

        @Volatile
        var lastResumeNudgeAt: Long = 0L

        /**
         * 保护 [videoDecoder]：协议线程建、调度线程收尾时关，两边都在这把锁里改。收尾在关执行器之前就置了 tearingDown，
         * 但执行器关闭超时、被强行放弃时协议线程可能还在建解码器；靠这把锁保证建了的一定被收尾关掉，收尾之后不再建。
         */
        val decoderLock = Any()

        /** 解码器选项（上屏节拍开关），开始连接时在调度线程上读一次设置。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        @Volatile
        var inputReady = false

        /** 手机是否已经连上控制端口（自动重连接管 USB 网卡时，用它判断要不要限时放弃）。 */
        @Volatile
        var phoneConnected = false

        /** 接管 USB 网卡后的等待看门狗是否已经排过。 */
        var resumeWatchPosted = false
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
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

    /** 会话事件，在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        // 认证层的诊断（身份指纹、签名方案、手机消息码）是排障的关键，必须落到诊断文件里；投屏层的说明（手机发的
        // PAUSE / PLAY 触发、能力选择、码流断档）同样是判断「手机为什么停了」的唯一依据，也落盘，但条数封顶，
        // 免得网络差时把文件挤掉。会话层和设备会话层的说明（哪条连接被手机掐掉、手机又连了一次、业务状态变化）
        // 是判断「手机为什么自己断」的唯一依据，同样落盘、封顶。其它层的诊断量大、只是过程噪声，只进 logcat。
        val persist = event !is SessionEvent.Diagnostic ||
            event.layer == SessionLayer.AUTH ||
            (event.layer == SessionLayer.HISIGHT && current.hisightDiags++ < MAX_HISIGHT_DIAGS) ||
            ((event.layer == SessionLayer.SESSION || event.layer == SessionLayer.DMSDP) &&
                current.sessionDiags++ < MAX_SESSION_DIAGS)
        if (persist) {
            DiagLog.i(TAG_SESSION, "[${current.id}] $event")
        } else {
            DiagLog.d(TAG_SESSION, "[${current.id}] $event")
        }
        when (event) {
            // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
            is SessionEvent.VideoNegotiated -> prepareDecoder(current, event.video)
            // 结束原因按发生的先后记，不等调度线程排到。
            is SessionEvent.Ended -> {
                current.causes.onSessionEnded(event.reason)
                onAuthRejected(current, event.reason)
            }
            is SessionEvent.AuthStarted -> current.authMode = event.mode
            // 回车机桌面（点「车机」图标）：在协议线程上直接投给界面层，不等调度线程。
            is SessionEvent.DeviceSessionReady -> CarHome.onDeviceSessionReady()
            // 点「车机」图标：中转模式让接收端回桌面（本机保持中转），本机直接投屏时才自己回桌面。
            SessionEvent.ProjectionPaused -> if (current.relayEnabled) {
                CarHome.onProjectionPaused("有线 #${current.id}") {
                    // 双通道：即时帧 + 每秒轮询的序号（连接关闭时帧可能丢，序号由接收端轮询兜底）。
                    io.github.gcbond.openhc.relay.RelayHomeSignal.bump()
                    current.relayServer?.sendControl(io.github.gcbond.openhc.relay.RelayProtocol.CMD_REMOTE_HOME)
                }
            } else {
                CarHome.onProjectionPaused("有线 #${current.id}")
            }
            else -> Unit
        }
        post { onSessionEvent(current, event) }
    }

    /**
     * 免码回连被手机以验签失败（错误码 17）拒绝时，换下一种签名原文拼法，下次连接生效。
     * 首次配对输错连接码也会出现 17，但那不是签名的问题，不动设置。
     */
    private fun onAuthRejected(current: Attempt, reason: EndReason) {
        val errorCode = ((reason as? EndReason.AuthFailed)?.failure as? AuthFailure.Peer)?.errorCode
        if (errorCode != HcError.VERIFY_PROOF_FAILED.code || current.authMode != AuthMode.TRUSTED_RECONNECT) return
        if (current.stsVariantAdvanced) return
        current.stsVariantAdvanced = true
        val used = current.config.stsVariant
        val next = StsVariantPreferences(app).advance(used)
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接：手机拒绝了免码回连的签名（错误码 $errorCode），签名方案由「${StsComposition.fromCode(used).label}」" +
                "改为「${StsComposition.fromCode(next).label}」，下次连接生效",
        )
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        // 中转模式：本机不解码，视频帧已在 [ForwardingSink] 旁路给车机，这里什么都不建。
        if (current.relayEnabled) return
        val decoder = synchronized(current.decoderLock) {
            if (current.tearingDown) return
            current.videoDecoder ?: VideoDecoder(DecoderListener(current), current.videoOptions).also {
                current.videoDecoder = it
                current.sink.target = it
                mutableDecoder.value = it
            }
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio?.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val current: Attempt) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt === current) apply(ConnectionSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt === current) apply(ConnectionSignal.DecoderProblem(detail)) }
        }

        /** 每秒一次：手机长时间不再送新帧就在日志里留一行（画面本来不动时手机也不发帧，所以只是记日志）。 */
        override fun onStats(stats: VideoStats) {
            val now = SystemClock.elapsedRealtime()
            if (!current.videoWatch.shouldLog(now)) return
            DiagLog.w(
                TAG,
                "[${current.id}] 手机已 ${current.videoWatch.inputSilenceMillis(now) / 1000} 秒没有送来新画面（连接还在，画面停在最后一帧）；" +
                    "解码器这边：$stats",
            )
        }

        /**
         * 画面窗口回来了、解码器却已经释放（安卓 4.1～4.2 没有占位 Surface，切后台时只能放掉解码器）：
         * 手机要是也停了推流，画面会一直停在最后一帧（2026-12-18 的日志里停了 71 秒）。等几秒还没等到关键帧，
         * 就补发一次 PLAY 请手机接着推流。
         */
        override fun onSurfaceBackWhileWaiting() {
            handler.postDelayed({ nudgeVideoResume(current) }, RESUME_NUDGE_DELAY_MS)
        }
    }

    /**
     * 画面窗口回来后手机一直没送帧：补发一次 PLAY 请它接着推流。
     * 只是请求——手机不应答或拒绝都不影响现有连接（见 [ReceiverSession.requestVideoResume]）。
     */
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
        current.post {
            val outputs = current.session.requestVideoResume()
            val sent = outputs.any { it is SessionAction.Write }
            DiagLog.i(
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

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(ConnectionSignal.Session(event))
        when (event) {
            is SessionEvent.ControlListening -> startWired(current, event.port)
            is SessionEvent.PhoneConnected -> current.phoneConnected = true
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.config.mediaKeyInput, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            is SessionEvent.Ended -> if (current.tearingDown) maybeFinish(current) else teardown(current)
            else -> Unit
        }
    }

    private fun startWired(current: Attempt, port: Int) {
        if (current.tearingDown || current.wired != null) return
        val carInfo = try {
            // 端口取监听实际开在的端口；蓝牙地址和 deviceId 必须和会话配置里的是同一个，几处的身份才同源。
            NearbySession.carInfo(current.identity.host, current.config.bluetoothAddress, CAR_IP, port, current.config.deviceId)
        } catch (e: IllegalArgumentException) {
            current.causes.onFailure("生成 carInfo 失败：${e.message}")
            teardown(current)
            return
        }
        // 走哪条路由在 beginAttempt 里就定了（设置 + 当时的 VPN 授权一起决定），这里复用同一个结果：
        // 重新算一次会在中途授权状态变化时和 userStackMode 分叉，出现「两个执行器都启」的撞车。
        val route = current.route
        val wiredConfig = WiredSessionConfig(
            carInfo = carInfo,
            carAddress = CAR_ADDRESS,
            networkMode = if (route.userStack) {
                WiredSessionConfig.NetworkMode.USER_STACK
            } else {
                WiredSessionConfig.NetworkMode.VPN_TUN
            },
            // 自动重连不用等满 90 秒：手机已经配对过，正常 1～4 秒就切过来；等太久只会拖慢下一次重试。
            timeouts = if (current.autoRetry) {
                WiredTimeouts(permissionGraceMs = current.permissionGraceMs, phoneSwitchMs = AUTO_RETRY_SWITCH_MS)
            } else {
                WiredTimeouts(permissionGraceMs = current.permissionGraceMs)
            },
            vpnSessionName = VPN_SESSION_NAME,
            vpnConfigureIntent = AppIntents.openApp(app),
            resumePort = current.resumePort,
        )
        DiagLog.i(TAG, "有线方式：${route.reason}")
        if (route.userStack) {
            DiagLog.i(TAG, "走用户态协议栈（不建 TUN，不需要特权）")
        }
        // 先记下端口再发 carInfo：万一本进程在手机切成网卡之后被杀，下次启动靠它接管（见 Attempt.resumePort）。
        settings.pendingControlPort = port
        lastWiredPort = port
        lastWiredPortAt = SystemClock.elapsedRealtime()
        val wired = WiredSession(app, wiredConfig, object : WiredSession.Callback {
            override fun onStateChanged(state: WiredState) {
                post { onWiredState(current, state) }
            }

            // 用户态协议栈模式：网卡就绪时把链路接给 UsbSocketRunner，由它自己收发帧。
            override fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {
                val usbRunner = UsbSocketRunner(
                    current.session,
                    { event -> onProtocolEvent(current, event) },
                    link,
                    CAR_ADDRESS.address,
                    UsbSocketRunner.Options(
                        threadName = "OpenHC-UsbStack-${current.id}",
                        log = { DiagLog.i(TAG_SESSION, "[${current.id}] 用户态栈: $it") },
                    ),
                )
                current.usbRunner = usbRunner
                usbRunner.start()
                DiagLog.i(TAG, "用户态协议栈已启动，开始处理手机连接")
            }
        })
        current.wired = wired
        DiagLog.i(TAG, "控制监听已就绪（端口 $port），carInfo ${carInfo.size} 字节已生成，开始等手机")
        wired.start()
    }

    private fun onWiredState(current: Attempt, state: WiredState) {
        if (current !== attempt || current.finished) return
        state.toProgress()?.let { apply(ConnectionSignal.Wired(it)) }
        current.waitingForSwitch = state is WiredState.WaitingForPhoneSwitch
        if (current.waitingForSwitch) watchUnplugWhileSwitching(current)
        if (state is WiredState.Connected && current.autoRetry && current.resumePort > 0 && !current.resumeWatchPosted) {
            current.resumeWatchPosted = true
            handler.postDelayed({ failResumedNcmIfIdle(current) }, AUTO_RESUME_WAIT_MS)
        }
        if (state is WiredState.Ended) {
            current.wiredEnded = true
            current.replugRequired = state.replugRequired
            current.causes.onWiredEnded(state.reason, state.detail)
            if (current.tearingDown) maybeFinish(current) else teardown(current)
        }
    }

    /**
     * 等手机切成 USB 网卡时，平台层对拔线只记一笔、对重插回来的普通状态手机也不理，要等满切换上限（90 秒）才结束。
     * 界面这时让用户「拔线等 5 秒再插」，所以这里自己看两种「等也没用」的情况：
     * - 手机连续不在 [REPLUG_ABSENT_MS]：结束这次连接，这段离开算作已经满足拔线重插，马上开始下一次等插线；
     * - 手机离开过、又以普通状态回来并稳住 [SWITCH_REVERT_MS]（切换被手机放弃了）：立即结束并交给自动重连再发 carInfo。
     * 正常切换只断开一两秒、直接以 USB 网卡出现，不会触发第二条；用户在手机上点「连接」时手机一直在，也不会。
     */
    private fun watchUnplugWhileSwitching(current: Attempt) {
        if (current.switchWatchRunning) return
        current.switchWatchRunning = true
        current.switchAbsence.reset()
        handler.post(object : Runnable {
            /** 这次等切换期间见过手机离开（正常切换的那次断开）。 */
            private var sawAbsence = false

            /** 手机离开后又以普通状态回来的起点；没回来时为 [Long.MIN_VALUE]。 */
            private var revertedSince = Long.MIN_VALUE

            override fun run() {
                if (current.finished || current.tearingDown || !current.waitingForSwitch) {
                    current.switchWatchRunning = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                val present = phonePresent()
                current.switchAbsence.update(present, now)
                if (current.switchAbsence.awayFor(now) >= REPLUG_ABSENT_MS) {
                    current.switchWatchRunning = false
                    DiagLog.i(TAG, "等手机切换时手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上：结束这次连接，重新等插线")
                    current.replugSatisfied = true
                    current.causes.onWiredEnded(WiredEndReason.PHONE_UNPLUGGED, null)
                    apply(ConnectionSignal.StopRequested)
                    teardown(current)
                    return
                }
                if (!present) {
                    sawAbsence = true
                    revertedSince = Long.MIN_VALUE
                } else if (sawAbsence && normalPhonePresent() && !nicPhonePresent()) {
                    if (revertedSince == Long.MIN_VALUE) revertedSince = now
                    if (now - revertedSince >= SWITCH_REVERT_MS) {
                        current.switchWatchRunning = false
                        DiagLog.i(TAG, "等手机切换时手机退回普通状态（切换被放弃）：结束这次连接，交给自动重连再发 carInfo")
                        current.causes.onWiredEnded(WiredEndReason.PHONE_DID_NOT_SWITCH, null)
                        apply(ConnectionSignal.StopRequested)
                        teardown(current)
                        return
                    }
                } else {
                    revertedSince = Long.MIN_VALUE
                }
                handler.postDelayed(this, GATE_POLL_MS)
            }
        })
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-SessionWatch-${current.id}", isDaemon = true) {
            try {
                // 用户态协议栈模式下 runner 根本没启动，等它永远等不到；要等的是真正在跑的那个。
                while (!awaitRunnerTermination(current, WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    /** 等这次连接真正在跑的执行器结束。[current] 里那个是哪个，取决于走的是 TUN 还是用户态协议栈。 */
    private fun awaitRunnerTermination(current: Attempt, sliceMillis: Long): Boolean {
        if (!current.userStackMode) return current.runner.awaitTermination(sliceMillis)
        // usbRunner 是手机切成 USB 网卡之后才建的；在那之前一直等（除非这次连接已经在收尾）。
        val runner = current.usbRunner ?: return current.tearingDown || current.finished
        return runner.awaitTermination(sliceMillis)
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        // 用户态协议栈模式下真正在跑的是 usbRunner，它的失败才是这次连接的失败。
        val failure = if (current.userStackMode) current.usbRunner?.failure else current.runner.failure
        failure?.let {
            DiagLog.e(TAG, "第 ${current.id} 次连接的执行器意外结束", it)
            current.causes.onFailure("执行器意外结束：${it.javaClass.simpleName}：${it.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(ConnectionSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 1. 协议层：链路还在时 TEARDOWN 才发得出去；会话已经结束时立即返回，否则最多阻塞几秒。
        // 用户态协议栈模式下真正在跑协议的是 usbRunner，要关它；runner 从未启动，close 会立即返回。
        current.usbRunner?.close()
        current.runner.close()
        // 声音：执行器已经停了，不会再有音频回调。
        current.audio?.close()
        current.mic.close()
        current.relayServer?.stop()
        // 2. 解码器：执行器已经停了，不会再有帧送进来。
        // 执行器停了就不会再有帧送进来；关闭超时、强行放弃时协议线程可能还在建，见 [Attempt.decoderLock]。
        val decoder = synchronized(current.decoderLock) {
            current.sink.target = null
            mutableDecoder.value = null
            current.videoDecoder.also { current.videoDecoder = null }
        }
        decoder?.close()
        // 3. 有线链路：稍等一下，让 TEARDOWN 和关连接的包经 TUN、USB 发到手机，再停。
        val wired = current.wired
        if (wired != null && !current.wiredEnded) {
            handler.postDelayed({ if (!current.wiredEnded) wired.stop() }, LINK_DRAIN_MS)
            handler.postDelayed({
                if (!current.finished && !current.wiredEnded) {
                    DiagLog.w(TAG, "有线会话 ${WIRED_STOP_TIMEOUT_MS / 1000} 秒内没有结束，不再等（下次开始可能报「已有有线会话」）")
                    current.wiredEnded = true
                    maybeFinish(current)
                }
            }, WIRED_STOP_TIMEOUT_MS)
        }
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown) return
        if (current.userStackMode) {
            // 用户态协议栈模式下 runner 从未启动（它的 isTerminated 永远是 false），要等的是 usbRunner。
            if (current.usbRunner?.isTerminated == false) return
        } else if (!current.runner.isTerminated) {
            return
        }
        if (current.wired != null && !current.wiredEnded) return
        current.finished = true
        lastFinishAt = SystemClock.elapsedRealtime()
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        // 手机要求免码回连、车机上却没有它的信任记录：拔线重插、重试多少次都过不去（手机不会改发 has_pin=true）。
        // 这种情况不能进「拔线重插」那个阶段——那提示会把人引去拔插线，而真正要做的是在手机上删除这台车机重新配对。
        val authNotTrusted = (cause as? EndCause.Session)?.reason.let {
            it is EndReason.AuthFailed && it.failure === AuthFailure.NotTrusted
        }
        val keepConnecting = connectionWanted && current.replugRequired && cause !is EndCause.UserStop && !authNotTrusted
        // 等切换时已经拔下够久：不用再等拔线重插。
        val replugPending = current.replugRequired && !current.replugSatisfied && !authNotTrusted
        // 这次连接稳稳跑过一阵子：算它「连上过」，自动重试的次数清零，下次断线从最短的间隔数起。
        if (SystemClock.elapsedRealtime() - current.startedAt >= HEALTHY_SESSION_MS) cancelAutoRetry()
        DiagLog.i(
            TAG,
            "第 ${current.id} 次连接已收尾：$cause；" + when {
                authNotTrusted -> "手机要求免码回连但车机没有它的配对记录，要在手机上删除这台车机再重新配对"
                !current.replugRequired -> "没有发过 carInfo"
                replugPending -> "这次插入已经用过，先自动重试，不行再拔线等 5 秒"
                else -> "手机已经拔下够久，可以直接再插"
            },
        )
        // 这次连接彻底结束了：持久化的待接管端口不再有效（避免下次冷启动误复用），
        // 但内存里留一会儿，供自动重连接管还没退回普通状态的 USB 网卡手机。
        val finishedPort = settings.pendingControlPort
        settings.pendingControlPort = 0
        if (finishedPort > 0 && current.replugRequired) {
            lastWiredPort = finishedPort
            lastWiredPortAt = lastFinishAt
        }
        if (replugPending) gate.arm(SystemClock.elapsedRealtime(), phonePresent())
        if (!keepConnecting) connectionWanted = false
        apply(ConnectionSignal.AttemptFinished(cause, replugPending, keepConnecting))
        if (!keepConnecting) {
            releaseForeground()
            cancelAutoRetry()
        } else if (!replugPending) {
            beginAttempt()
        } else {
            scheduleAutoRetry()
        }
        ensureGatePolling()
    }

    // ---------------------------------------------------------------- 拔线重插

    private fun gateOpen(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (gate.isArmed) gate.onPresence(phonePresent(), now)
        return gate.isOpen(now)
    }

    /** 闸门关着时每半秒查一次手机在不在：用户没在连接时也查，好判断下一次插线是不是拔够了时间。 */
    private fun ensureGatePolling() {
        if (gatePolling || !gate.isArmed) return
        gatePolling = true
        handler.post(gatePoll)
    }

    private val gatePoll = object : Runnable {
        override fun run() {
            gatePolling = false
            if (!gate.isArmed) return
            val now = SystemClock.elapsedRealtime()
            val present = phonePresent()
            gate.onPresence(present, now)
            if (gate.isOpen(now)) {
                gate.disarm()
                DiagLog.i(TAG, "手机已拔下 ${REPLUG_ABSENT_MS / 1000} 秒以上，可以重新连接")
                if (connectionWanted && attempt == null) beginAttempt()
                return
            }
            if (connectionWanted && attempt == null) apply(ConnectionSignal.ReplugWaiting(unplugged = !present))
            gatePolling = true
            handler.postDelayed(this, GATE_POLL_MS)
        }
    }

    // ---------------------------------------------------------------- 自动重连

    /**
     * 发过 carInfo 的会话被手机结束之后，如果手机还插在车上（普通状态），隔几秒自动再发一次 carInfo。
     *
     * 拔线重插那条路（闸门）只在手机连续不在 5 秒以上时放行；实测手机结束会话后常常一两秒就重新枚举回
     * 普通状态，闸门永远等不到，只能靠车主自己发现断线、点「立即重试」。
     * 前几档按 [AUTO_RETRY_DELAYS_MS] 走；之后固定每 30 秒再试，不放弃——手机锁屏、HiCar 被杀后重启、
     * 车主过一阵才点手机上的确认框，都能等到自动连上，不用拔插数据线。只有用户停止或手机拔走才结束。
     */
    private fun scheduleAutoRetry() {
        if (autoRetryPosted || !connectionWanted || attempt != null || !gate.isArmed) return
        val delay = AUTO_RETRY_DELAYS_MS.getOrElse(autoRetries) { AUTO_RETRY_DELAYS_MS.last() }
        autoRetryPosted = true
        DiagLog.i(TAG, "自动重连：${delay / 1000} 秒后重试（第 ${autoRetries + 1} 次）")
        handler.postDelayed(autoRetry, delay)
    }

    private val autoRetry = object : Runnable {
        override fun run() {
            autoRetryPosted = false
            if (!connectionWanted || attempt != null || !gate.isArmed) return
            // 手机真被拔走了：交给闸门轮询（连续不在 5 秒后它自己开始新连接），这里不抢。
            if (gate.isOpen(SystemClock.elapsedRealtime())) return
            val normal = normalPhonePresent()
            val nic = nicPhonePresent()
            if (!normal && !nic) {
                // 手机不在普通/网卡状态（多半正被拔走）：发 carInfo 手机不会理，等下一档。
                DiagLog.i(TAG, "自动重连：手机不在普通状态，下一档再试")
                autoRetries++
                scheduleAutoRetry()
                return
            }
            if (!normal) {
                // 手机还停在 USB 网卡状态：发 carInfo 它不会理，只能用上次 carInfo 里的控制端口接管。
                val resumePort = resumableNcmPort()
                if (resumePort <= 0) {
                    DiagLog.i(TAG, "自动重连：手机在 USB 网卡状态，但没有可复用的控制端口，下一档再试")
                    autoRetries++
                    scheduleAutoRetry()
                    return
                }
                autoRetries++
                DiagLog.i(TAG, "自动重连：手机在 USB 网卡状态，复用控制端口 $resumePort 接管（第 $autoRetries 次）")
            } else {
                autoRetries++
                DiagLog.i(TAG, "自动重连：再发一次 carInfo（第 $autoRetries 次）")
            }
            gate.disarm()
            beginAttempt(autoRetry = true)
        }
    }

    /** 自动重连接管了 USB 网卡，但手机迟迟没连回控制端口：结束这次，让下一档重试，别一直占着。 */
    private fun failResumedNcmIfIdle(current: Attempt) {
        if (current !== attempt || current.finished || current.tearingDown) return
        if (current.phoneConnected || current.wiredEnded) return
        DiagLog.i(TAG, "自动重连：接管 USB 网卡后 ${AUTO_RESUME_WAIT_MS}ms 手机还没连回来，结束这次连接，留给下一档重试")
        // 这一路网卡没有手机流量，多半 HiCar 服务正在重启：别再反复用这个死端口接管，等手机退回普通状态后重发 carInfo。
        lastWiredPort = 0
        current.causes.onFailure("接管 USB 网卡后手机没有连回来")
        apply(ConnectionSignal.StopRequested)
        teardown(current)
    }

    /**
     * 手机重新出现在 USB 总线上（重新插上、或重新枚举回普通状态）时，如果正等着自动重试、
     * 手机已经能收 carInfo，就把等待提前到现在：拔了又马上插回的车主不用再等满一档。
     * 刚结束不到 [REATTACH_MIN_MS] 时不动，避免和手机自己的收尾/重启抢。
     */
    private fun kickPendingRetry() {
        if (!connectionWanted || attempt != null || !autoRetryPosted) return
        val normal = normalPhonePresent()
        val nic = nicPhonePresent()
        val ncmResumePort = if (!normal && nic) resumableNcmPort() else 0
        if (!normal && ncmResumePort <= 0) return
        // 普通状态要等手机自己的收尾；USB 网卡状态多半是刚才断线重枚举，越早接管越可能赶上手机重连。
        val minWait = if (normal) REATTACH_MIN_MS else RESUMED_NCM_REATTACH_MIN_MS
        if (SystemClock.elapsedRealtime() - lastFinishAt < minWait) return
        handler.removeCallbacks(autoRetry)
        if (normal) {
            DiagLog.i(TAG, "自动重连：手机重新出现，提前再试一次")
        } else {
            DiagLog.i(TAG, "自动重连：手机以 USB 网卡状态重新出现，提前用端口 $ncmResumePort 接管")
        }
        handler.post(autoRetry)
    }

    /** 撤掉排队的自动重连、清零次数（用户重新开始 / 停止时，以及连接稳定跑过一阵之后）。 */
    private fun cancelAutoRetry() {
        handler.removeCallbacks(autoRetry)
        autoRetryPosted = false
        autoRetries = 0
    }

    /** 手机正处在能收 carInfo 的普通状态。 */
    private fun normalPhonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) == PhoneUsbMode.NORMAL }
        } catch (e: RuntimeException) {
            false
        }
    }

    /** 手机正以 USB 网卡状态插着（它已经把切换做完了）。 */
    private fun nicPhonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) == PhoneUsbMode.NCM }
        } catch (e: RuntimeException) {
            false
        }
    }

    /**
     * 手机当前只有 USB 网卡状态、没有普通状态时，返回最近一次有线会话用过的控制端口供接管。
     * 过期或没有可用端口时返回 0。
     */
    private fun resumableNcmPort(): Int {
        val port = lastWiredPort
        if (port <= 0) return 0
        if (SystemClock.elapsedRealtime() - lastWiredPortAt > RESUME_PORT_TTL_MS) return 0
        return if (nicPhonePresent() && !normalPhonePresent()) port else 0
    }

    /** 车机上插着处于可用状态（普通、USB 调试、USB 网卡）的华为 / 荣耀手机。 */
    private fun phonePresent(): Boolean {
        val usb = usbManager ?: return false
        return try {
            usb.deviceList.values.any { UsbDescriber.phoneMode(it) in PRESENT_MODES }
        } catch (e: RuntimeException) {
            false
        }
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        // 先置位：服务起来时据此决定留在前台还是退出。
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            DiagLog.e(TAG, "起不了前台服务", e)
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

    private fun apply(signal: ConnectionSignal) {
        val before = mutableState.value
        val after = ConnectionReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            DiagLog.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post(block)
    }

    private fun WiredState.toProgress(): WiredProgress? = when (this) {
        WiredState.Idle -> null
        WiredState.WaitingForPhone -> WiredProgress.WaitingForPhone
        WiredState.UsbDebuggingOn -> WiredProgress.UsbDebuggingOn
        is WiredState.WaitingForUsbPermission -> WiredProgress.WaitingForUsbPermission(forNetwork = stage == UsbStage.USB_NETWORK)
        WiredState.SendingCarInfo -> WiredProgress.SendingCarInfo
        is WiredState.WaitingForPhoneSwitch -> WiredProgress.WaitingForPhoneSwitch(slow)
        WiredState.OpeningNetwork -> WiredProgress.OpeningNetwork
        is WiredState.Connected -> WiredProgress.NetworkReady
        is WiredState.Ended -> WiredProgress.Ended(reason, replugRequired, detail)
    }

    /** 选一个空闲端口作控制监听端口（配置要求具体端口）。之后执行器在同一端口上开监听，中间被占的概率可以忽略。 */
    @Throws(IOException::class)
    private fun pickControlPort(): Int {
        // 不能用 use{}：ServerSocket 实现 Closeable 是 API 19 才有，安卓 4.1 上会 ClassCastException。
        val probe = ServerSocket()
        try {
            probe.reuseAddress = true
            probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
            return probe.localPort
        } finally {
            try {
                probe.close()
            } catch (ignored: IOException) {
            }
        }
    }

    /**
     * 信任库里最近一次配对用的本机身份文本（64 位大写十六进制）；没有或形状不对时为 null。
     * 只读，不改库；形状校验是对着 deviceId 的线上格式兜底，库被手改过也不会把坏值带进会话。
     */
    private fun storedDeviceId(store: FileTrustStore, identity: IdentityAssets): String? = try {
        store.findAnyLocalIdentity(ServiceId.of(identity.authService))
            ?.authId
            ?.toString(Charsets.US_ASCII)
            ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'A'..'F' } }
    } catch (e: RuntimeException) {
        null
    }

    companion object {
        private const val TAG = "OpenHC-Connection"
        private const val TAG_SESSION = "OpenHC-Session"

        /** 车机在 USB 网卡上的地址：carInfo 里这个字段定长 14 个字符，取 192.168.66.x 里正好 14 个字符的一个。 */
        const val CAR_IP = "192.168.66.150"
        private val CAR_ADDRESS =
            InetAddress.getByAddress(CAR_IP.split('.').map { it.toInt().toByte() }.toByteArray()) as Inet4Address

        private const val VPN_SESSION_NAME = "OpenHC"
        private const val TRUST_DIR = "trust"

        /** 执行器收尾后再等这么久才停有线链路，让 TEARDOWN 等最后几个包经 USB 发出去。 */
        private const val LINK_DRAIN_MS = 200L

        /** 停有线会话后等它报结束的上限。 */
        private const val WIRED_STOP_TIMEOUT_MS = 15_000L

        /** 手机要连续拔下这么久，才自动开始下一次连接。 */
        private const val REPLUG_ABSENT_MS = 5_000L

        /**
         * 自动重连的等待表（毫秒）：发过 carInfo 的会话被手机结束后，按这个节奏自动再发 carInfo。
         * 前两次密一点（手机刚退回普通状态时最容易恢复），后面拉长，给手机留时间（锁屏、HiCar 被杀后重启）。
         * 用完表之后固定用最后一档（30 秒）一直试，不放弃。
         * 338：首档 8→5 秒、封顶 60→30 秒——实车日志里断开后再连上要等 40～80 秒，一半耗在等下一档上；
         * 30 秒封顶让 HiCar 晚恢复时最多半分钟就能接上。
         * 351：首档 5→3 秒——手机锁屏后自己断掉 USB，车机这边只能等它重新枚举回普通状态（约 1.5 秒）再发 carInfo；
         * 3 秒留了余量，再早发手机不理，白等一整档（自动重试等手机切换的上限是 45 秒）。
         */
        private val AUTO_RETRY_DELAYS_MS = longArrayOf(3_000L, 10_000L, 20_000L, 30_000L)

        /** 手机重新出现（USB 接入）时，距上次会话结束不足这么久就先不提前重试，避开手机自己的收尾。 */
        private const val REATTACH_MIN_MS = 3_000L

        /** 手机以 USB 网卡状态重新出现时，不用等手机退回普通状态，稍等一下就可以用原端口接管。 */
        private const val RESUMED_NCM_REATTACH_MIN_MS = 300L

        /** 自动重连接管 USB 网卡后，等手机重新连上控制端口的上限。 */
        private const val AUTO_RESUME_WAIT_MS = 2_000L

        /** 会话结束后控制端口在内存里保留这么久，供自动重连接管还停在 USB 网卡状态的手机。 */
        private const val RESUME_PORT_TTL_MS = 120_000L

        /** 自动重试的这次连接等手机切换的上限（正常 1～4 秒就切过来，等满 90 秒只会拖慢下一档）。 */
        private const val AUTO_RETRY_SWITCH_MS = 45_000L

        /** 一次连接里最多落盘多少条投屏层诊断（再多的只进 logcat，免得把诊断文件挤掉）。 */
        private const val MAX_HISIGHT_DIAGS = 80

        /** 一次连接里最多落盘多少条会话层 / 设备会话层诊断（再多的只进 logcat）。 */
        private const val MAX_SESSION_DIAGS = 60

        /** 画面窗口回来后等这么久还没等到关键帧，就补发一次 PLAY 请手机接着推流。 */
        private const val RESUME_NUDGE_DELAY_MS = 3_000L

        /** 两次补发之间的间隔，以及一次连接里最多补发几次。 */
        private const val RESUME_NUDGE_GAP_MS = 8_000L
        private const val MAX_RESUME_NUDGES = 3

        /**
         * 等手机切换时，手机离开又回来、在普通状态稳住这么久，就认定切换被手机放弃（正常切换回来时已经是 USB 网卡）。
         * 实车日志里放弃切换的手机 1～2 秒内就回普通状态，这里留 3 秒余量防误判。
         */
        private const val SWITCH_REVERT_MS = 3_000L

        /** 一次连接安宁跑过这么久就算「连上过」：自动重试的次数清零。 */
        private const val HEALTHY_SESSION_MS = 60_000L
        private const val GATE_POLL_MS = 500L
        private const val WATCH_SLICE_MS = 60_000L

        private const val FOREGROUND_FAILED = "前台服务启动失败"

        private val PRESENT_MODES = setOf(PhoneUsbMode.NORMAL, PhoneUsbMode.USB_DEBUGGING, PhoneUsbMode.NCM)
    }
}
