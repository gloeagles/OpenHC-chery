package io.github.gcbond.openhc.platform.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.compat.PlatformCompat
import io.github.gcbond.openhc.platform.net.EthernetEndpoint
import io.github.gcbond.openhc.platform.net.NcmDataPath
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.TunSpec
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.platform.net.VpnTunnel
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 一次有线（USB 数据线）连接，从等手机插上到链路断开：
 * ```
 * 等手机 → USB 授权 → 发 carInfo → 等手机切成 USB 网卡 → 再次 USB 授权（同时建 TUN）
 *       → 抢占网卡接口 → onNetworkReady（调用方 bind 监听）→ 开始收发 → … → Ended
 * ```
 * 每个等待阶段都有上限（[WiredTimeouts]），任何时候都可以 [stop]。会话结束后不会自己重来：
 * 手机每次插入只响应一次 carInfo，再连要拔线重插（见 [WiredState.Ended.replugRequired]），由应用层决定何时开新会话。
 *
 * 线程：所有状态变化、广播、超时都在会话自己的工作线程上串行处理，回调也在这个线程上调用。
 * 同一进程里同时只能有一个会话（共用一个 VpnService）；前一个进入 [WiredState.Ended] 之后才能开下一个。
 *
 * 开始之前应用层要准备好：VPN 授权（[VpnConsent]）；清单里的 VpnService 由本模块的清单声明，合并后自动带上。
 */
class WiredSession(
    context: Context,
    private val config: WiredSessionConfig,
    private val callback: Callback,
) {

    interface Callback {
        /** 状态变化。在会话工作线程上依次调用，不要做耗时操作；更新界面请自己切到主线程。 */
        fun onStateChanged(state: WiredState)

        /**
         * USB 网卡和 TUN 都就绪、开始收发之前，在会话工作线程上同步调用一次。
         *
         * 在这里 bind 监听（[WiredNetwork.bindServerSocket]，端口与 carInfo 里的一致），返回之后才开始收发：
         * 手机收到 ARP 应答后几毫秒就发起 TCP 连接，那时还没人监听的话内核会直接回绝（实测）。
         * 如果开会话前已经在通配地址上 bind 好了监听，这里什么都不用做。
         * 可以做阻塞操作，但手机切成 USB 网卡后约 19 秒内没人连上就会放弃，别耽搁太久。
         * 抛异常会让会话以 [WiredEndReason.ERROR] 结束，这次插入的 carInfo 也就用掉了。
         */
        fun onNetworkReady(network: WiredNetwork) {}

        /**
         * 用户态协议栈模式（[WiredSessionConfig.NetworkMode.USER_STACK]）下，USB 网卡就绪时调用。
         *
         * 与 [onNetworkReady] 的区别：这里没有 TUN，[link] 是原始的 USB 网卡数据口，
         * 调用方（UsbSocketRunner）要自己从它读 NTB、拆帧、跑 TCP，并往它写回帧。
         * 本会话不再碰这个链路的数据收发。
         */
        fun onUsbLinkReady(network: WiredNetwork, link: NtbPort) {}
    }

    private enum class Phase { IDLE, WAIT_PHONE, PERMISSION_PHONE, WAIT_NCM, PERMISSION_NCM, CONNECTED, ENDED }

    private val app: Context = context.applicationContext ?: context
    private val permissionAction = app.packageName + ".openhc.WIRED_USB_PERMISSION"
    private val started = AtomicBoolean(false)

    @Volatile
    private var stopRequested = false

    @Volatile
    private var vpnRevoked = false

    @Volatile
    private var handler: Handler? = null

    /** 当前状态（任意线程可读）。 */
    @Volatile
    var state: WiredState = WiredState.Idle
        private set

    // ---------------------------------------------------------------- 以下只在工作线程上访问

    private var thread: HandlerThread? = null
    private var usbManager: UsbManager? = null
    private var phase = Phase.IDLE

    /** 每次换阶段加一；延迟任务到点时核对，阶段变过就作废。 */
    private var phaseToken = 0

    /** 当前关注的设备（设备节点路径，每次插入、每次重新枚举都会变）。 */
    private var target: String? = null
    private var onGranted: ((UsbDevice) -> Unit)? = null
    private var carInfoSent = false

    /** 正在等哪一段的 USB 授权；没有在等时为 null。被拒或超时时据此决定要不要原地重试。 */
    private var permissionStage: UsbStage? = null

    /** 这次等授权已经原地重试了几次。 */
    private var permissionRetries = 0

    /** 上一次真的弹出授权框的时刻（[SystemClock.uptimeMillis]），用来避免前后脚重复弹框。 */
    private var lastPermissionRequestAt = 0L

    /** 发 carInfo 时已经存在的 USB 网卡设备，不是这次切过来的，不去碰。 */
    private var staleNcm: Set<String> = emptySet()
    private var receiverRegistered = false
    private var vpnTunnel: VpnTunnel? = null
    private var usbLink: NcmUsbLink? = null
    private var dataPath: NcmDataPath? = null

    /** 开始会话，立即返回。只能调一次。 */
    fun start() {
        check(started.compareAndSet(false, true)) { "会话只能启动一次" }
        val worker = HandlerThread("OpenHC-Wired").also { it.start() }
        thread = worker
        val h = Handler(worker.looper)
        handler = h
        h.post { begin() }
    }

    /** 结束会话，立即返回；收尾完成后状态变为 [WiredState.Ended]。可在任意线程、重复调用。 */
    fun stop() {
        stopRequested = true
        handler?.post { end(WiredEndReason.STOPPED) }
    }

    /**
     * 应用界面回到前台时调：正在等 USB 授权的话，看一眼现在到底有没有授权。
     *
     * 为什么需要它：车机上插线常被别的应用抢到前台，用户去关掉那个应用时，系统的授权框会被当成「取消」，
     * 或者用户干脆没点。等用户切回 OpenHC，这里立刻补一次：授权其实已经给了就直接继续，
     * 没给就重新弹一次框——不用用户自己发现「卡住了」再去拔线。
     * 不在等授权时什么都不做。可在任意线程调用。
     */
    fun onUiForeground() {
        handler?.post {
            val stage = permissionStage ?: return@post
            if (phase == Phase.ENDED || onGranted == null) return@post
            val usb = usbManager ?: return@post
            val device = findTarget(usb) ?: return@post
            if (hasPermission(usb, device)) {
                log("界面回到前台：USB 授权已经有了（$stage），继续")
                return@post permissionGranted(device)
            }
            log("界面回到前台：还在等 USB 授权（$stage），重新弹一次授权框")
            requestPermissionNow(usb, device, stage, phaseToken)
        }
    }

    /** 当前 [target] 对应的设备；已经拔掉时返回 null。 */
    private fun findTarget(usb: UsbManager): UsbDevice? = try {
        val name = target ?: return null
        usb.deviceList.values.firstOrNull { it.deviceName == name }
    } catch (e: RuntimeException) {
        null
    }

    // ---------------------------------------------------------------- 阶段推进

    private fun begin() {
        if (!ACTIVE.compareAndSet(null, this)) return end(WiredEndReason.BUSY)
        if (stopRequested) return end(WiredEndReason.STOPPED)
        val usb = app.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return end(WiredEndReason.USB_HOST_UNSUPPORTED)
        usbManager = usb
        if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            log("系统没有声明支持 USB 主机模式，照常尝试")
        }
        // 先确认 VPN 授权再发 carInfo：手机每次插入只响应一次 carInfo，不能在建不了 TUN 的情况下把它用掉。
        // 用户态协议栈模式不需要 VPN，跳过这一步（这正是它存在的理由）。
        if (config.networkMode == WiredSessionConfig.NetworkMode.VPN_TUN) {
            when (val consent = VpnConsent.check(app)) {
                VpnConsent.Status.Granted -> Unit
                is VpnConsent.Status.NeedsUserConsent -> return end(WiredEndReason.VPN_CONSENT_REQUIRED)
                is VpnConsent.Status.Unavailable -> return end(WiredEndReason.VPN_UNAVAILABLE, consent.reason)
            }
        }
        registerReceiver()
        enterPhase(Phase.WAIT_PHONE)
        val phoneWaitMs = config.timeouts.phoneWaitMs
        if (phoneWaitMs > 0) {
            handler?.postDelayed({
                if (!carInfoSent && (phase == Phase.WAIT_PHONE || phase == Phase.PERMISSION_PHONE)) {
                    end(WiredEndReason.PHONE_NOT_FOUND)
                }
            }, phoneWaitMs)
        }
        scanDevices()
        handler?.postDelayed(poll, POLL_INTERVAL_MS)
    }

    /**
     * 按当前设备列表推进。插拔广播之外每秒也查一次：有的车机系统不发插入广播，或者广播在注册之前就发过了。
     */
    private fun scanDevices() {
        val usb = usbManager ?: return
        val devices = try {
            usb.deviceList.values.toList()
        } catch (e: RuntimeException) {
            return
        }
        when (phase) {
            Phase.WAIT_PHONE -> {
                val normal = devices.firstOrNull { UsbDescriber.phoneMode(it) == PhoneUsbMode.NORMAL }
                // 接管：上一次插入里 carInfo 已经发出去、手机也切成网卡了，但本进程被杀了（喵驾抢前台后系统清后台）。
                // 这时不能等「普通状态的手机」——它已经不在那个状态了，只会干等到超时。
                val ncm = if (config.resumePort > 0) {
                    devices.firstOrNull { UsbDescriber.phoneMode(it) == PhoneUsbMode.NCM }
                } else {
                    null
                }
                when {
                    normal != null -> beginPhonePermission(normal)
                    ncm != null -> resumeOnNcm(ncm)
                    devices.any { UsbDescriber.phoneMode(it) == PhoneUsbMode.USB_DEBUGGING } ->
                        setState(WiredState.UsbDebuggingOn)
                    else -> setState(WiredState.WaitingForPhone)
                }
            }
            Phase.PERMISSION_PHONE ->
                if (devices.none { it.deviceName == target }) backToWaitPhone("授权前手机被拔掉")
            Phase.WAIT_NCM -> devices.firstOrNull {
                it.deviceName !in staleNcm && UsbDescriber.phoneMode(it) == PhoneUsbMode.NCM
            }?.let { onNcmDevice(it) }
            Phase.PERMISSION_NCM, Phase.CONNECTED ->
                if (devices.none { it.deviceName == target }) end(WiredEndReason.PHONE_UNPLUGGED)
            Phase.IDLE, Phase.ENDED -> Unit
        }
    }

    /**
     * 接管已经切成 USB 网卡的手机：跳过 carInfo，直接要授权、开网络。
     *
     * 前提是调用方把**上一次真正发出去的控制端口**传进 [WiredSessionConfig.resumePort]：
     * 手机是拿 carInfo 里那个端口来连车机的，换成新端口它不会重连。
     */
    private fun resumeOnNcm(device: UsbDevice) {
        log("接管已切成 USB 网卡的手机 ${UsbDescriber.summary(device)}（复用上次的控制端口 ${config.resumePort}）")
        // 这次插入的 carInfo 已经在上一次会话用掉了：后面不管正常收尾还是出错都按「已用过」处理，自动重连才能继续试。
        carInfoSent = true
        // 已经在 NCM 状态了，不需要再发 carInfo；直接走 onNcmDevice 那条路。
        onNcmDevice(device)
    }

    private fun beginPhonePermission(device: UsbDevice) {
        target = device.deviceName
        enterPhase(Phase.PERMISSION_PHONE)
        log("发现手机 ${UsbDescriber.summary(device)} ${device.deviceName}")
        awaitPermission(device, UsbStage.PHONE, config.timeouts.phonePermissionMs) {
            // 手机端 HiCar 开「自动连接」时，USB 刚插上立刻发 carInfo，手机往往会很快切网卡（约 0.1 秒）
            // 但 HiCar 服务还没完全起来，控制握手后马上把 USB 重置掉；等它稳定一下再发，切网卡节奏接近手动点「连接」。
            val token = phaseToken
            log("手机已就绪，等 ${CAR_INFO_WARMUP_MS}ms 让手机端 HiCar 服务稳定后再发 carInfo")
            handler?.postDelayed({
                if (phaseToken != token || phase != Phase.PERMISSION_PHONE) return@postDelayed
                val usb = usbManager ?: return@postDelayed
                if (!isPresent(usb, device)) return@postDelayed backToWaitPhone("发 carInfo 前手机被拔掉")
                sendCarInfo(device)
            }, CAR_INFO_WARMUP_MS)
        }
    }

    private fun backToWaitPhone(reason: String) {
        log(reason)
        target = null
        onGranted = null
        permissionStage = null
        permissionRetries = 0
        enterPhase(Phase.WAIT_PHONE)
        setState(WiredState.WaitingForPhone)
        scanDevices()
    }

    private fun sendCarInfo(device: UsbDevice) {
        val usb = usbManager ?: return
        setState(WiredState.SendingCarInfo)
        staleNcm = ncmDeviceNames(usb)
        val expected = config.carInfo.size
        var result = 0
        for (attempt in 1..CAR_INFO_ATTEMPTS) {
            if (stopRequested) return end(WiredEndReason.STOPPED)
            if (!isPresent(usb, device)) return backToWaitPhone("发 carInfo 前手机被拔掉")
            result = CarInfoSender.send(usb, device, config.carInfoRequest, config.carInfo)
            if (result == expected) break
            // 发送失败（手机还没准备好等）不算用掉了这次插入，可以重发。
            log("carInfo 第 $attempt 次发送失败（返回 $result）")
            if (attempt < CAR_INFO_ATTEMPTS) SystemClock.sleep(CAR_INFO_RETRY_DELAY_MS)
        }
        if (result != expected) return end(WiredEndReason.CAR_INFO_FAILED, "控制传输返回 $result，应为 $expected")
        carInfoSent = true
        log("carInfo 已发出（$result 字节），等手机切成 USB 网卡")
        enterPhase(Phase.WAIT_NCM)
        setState(WiredState.WaitingForPhoneSwitch(slow = false))
        timeout(config.timeouts.phoneSwitchHintMs) { setState(WiredState.WaitingForPhoneSwitch(slow = true)) }
        timeout(config.timeouts.phoneSwitchMs) { end(WiredEndReason.PHONE_DID_NOT_SWITCH) }
        scanDevices()
    }

    private fun onNcmDevice(device: UsbDevice) {
        target = device.deviceName
        enterPhase(Phase.PERMISSION_NCM)
        log("手机已切成 USB 网卡 ${UsbDescriber.summary(device)} ${device.deviceName}")
        setState(WiredState.OpeningNetwork)
        awaitPermission(device, UsbStage.USB_NETWORK, config.timeouts.usbNetworkPermissionMs) { openNetwork(it) }
        // 趁用户看授权框（或系统自动授权）的工夫先把 TUN 建好；授权结果排在这之后处理。
        // 用户态协议栈模式不需要 TUN。
        if (config.networkMode == WiredSessionConfig.NetworkMode.VPN_TUN) ensureTunnel()
    }

    private fun ensureTunnel(): Boolean {
        if (vpnTunnel != null) return true
        val spec = TunSpec(
            address = config.carAddress,
            prefixLength = config.prefixLength,
            network = config.networkAddress,
            mtu = TUN_MTU,
            sessionName = config.vpnSessionName,
            configureIntent = config.vpnConfigureIntent,
        )
        return try {
            vpnTunnel = VpnTunnel.open(app, spec, config.timeouts.vpnEstablishMs, { stopRequested }) {
                // 在主线程上被调用。先置标志：随后数据面会读到 TUN 关闭，收尾时据此报「授权被撤销」。
                vpnRevoked = true
                handler?.post { end(WiredEndReason.VPN_REVOKED) }
            }
            log("TUN 已建好：${config.carAddress.hostAddress}/${config.prefixLength}，只路由这个网段，只对本应用生效")
            true
        } catch (e: IOException) {
            end(if (stopRequested) WiredEndReason.STOPPED else WiredEndReason.VPN_FAILED, e.message)
            false
        }
    }

    private fun openNetwork(device: UsbDevice) {
        val usb = usbManager ?: return
        // TUN 模式必须先有 TUN（在 onNcmDevice 里已经提前建好）；没有说明建失败了，不该走到这里。
        val tunnel = if (config.networkMode == WiredSessionConfig.NetworkMode.VPN_TUN) {
            vpnTunnel ?: return end(WiredEndReason.VPN_FAILED, "TUN 还没建好")
        } else {
            null
        }
        setState(WiredState.OpeningNetwork)
        val link = try {
            NcmUsbLink.open(usb, device, Build.VERSION.SDK_INT) { log(it) }
        } catch (e: IOException) {
            return end(WiredEndReason.USB_NETWORK_UNUSABLE, e.message)
        }
        usbLink = link

        // 用户态协议栈模式：不建 TUN，把链路直接交给上层（UsbSocketRunner 会自己收发帧）。
        if (tunnel == null) {
            return openUserStack(link)
        }

        val endpoint = EthernetEndpoint(config.carAddress.address, config.carMac)
        val path = NcmDataPath(link, tunnel.tunnel, endpoint, dataPathListener)
        dataPath = path
        val network = WiredNetwork(config.carAddress, config.prefixLength, { endpoint.phoneAddress }, { path.stats() })
        try {
            callback.onNetworkReady(network)
        } catch (e: Exception) {
            return end(WiredEndReason.ERROR, "onNetworkReady 出错: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (stopRequested) return end(WiredEndReason.STOPPED)
        path.start()
        enterPhase(Phase.CONNECTED)
        log("开始收发")
        setState(WiredState.Connected(network))
        scheduleStatsLog()
    }

    /**
     * 用户态协议栈模式：把 USB 链路交给上层，由它自己跑 TCP 并收发帧。
     *
     * 这里只负责告诉回调"链路好了"，之后所有数据都由 [Callback.onUsbLinkReady] 的接收者处理。
     * 不建 TUN、不碰内核网络栈，所以不需要任何特权。
     */
    private fun openUserStack(link: NtbPort) {
        val network = WiredNetwork(
            config.carAddress,
            config.prefixLength,
            { null },
            { NcmDataPath.Stats.EMPTY },
        )
        try {
            callback.onUsbLinkReady(network, link)
        } catch (e: Exception) {
            return end(WiredEndReason.ERROR, "onUsbLinkReady 出错: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (stopRequested) return end(WiredEndReason.STOPPED)
        enterPhase(Phase.CONNECTED)
        log("用户态协议栈模式：链路已交给上层，不建 TUN")
        setState(WiredState.Connected(network))
        scheduleStatsLog()
    }

    // ---------------------------------------------------------------- USB 授权

    /**
     * 拿到 [device] 的 USB 授权后调用 [granted]（总是经工作线程排队调用，不会在本方法里直接调）。
     * 没有授权时先等 [WiredTimeouts.permissionGraceMs] 看系统会不会自动授权，再弹授权框。
     *
     * 为什么第二段授权（USB 网卡）被拒或超时不再直接结束会话：车机上插线常被别的应用抢到前台，
     * 用户去关那个应用的工夫，系统的授权框会被当成「取消」，或者等到超时。这时 carInfo 早就发出去了，
     * 一旦按原来的逻辑结束会话，`replugRequired` 就是 true，用户被迫拔线等 5 秒——明明只是切走了一下。
     * 所以这一段失败时先原地再请求一次授权，实在不行才结束。
     */
    private fun awaitPermission(device: UsbDevice, stage: UsbStage, timeoutMs: Long, granted: (UsbDevice) -> Unit) {
        val usb = usbManager ?: return
        onGranted = granted
        permissionStage = stage
        permissionRetries = 0
        val token = phaseToken
        val graceUntil = SystemClock.uptimeMillis() + config.timeouts.permissionGraceMs
        val check = object : Runnable {
            override fun run() {
                if (phaseToken != token) return
                if (hasPermission(usb, device)) return permissionGranted(device)
                if (SystemClock.uptimeMillis() < graceUntil) {
                    handler?.postDelayed(this, GRACE_POLL_MS)
                    return
                }
                requestPermissionNow(usb, device, stage, token)
            }
        }
        handler?.post(check)
        timeout(timeoutMs) {
            // 超时前再查一次：有些车机会在后台悄悄把授权给了，广播却没送到，白等一轮超时太亏。
            if (hasPermission(usb, device)) {
                log("等待 USB 授权超时，但复查发现已经授权（$stage），继续")
                return@timeout permissionGranted(device)
            }
            if (retryPermission(usb, device, stage, token, "等待 USB 授权超时")) return@timeout
            end(WiredEndReason.USB_PERMISSION_TIMEOUT)
        }
    }

    /** 弹一次授权框。 */
    private fun requestPermissionNow(usb: UsbManager, device: UsbDevice, stage: UsbStage, token: Int) {
        if (phaseToken != token) return
        // 刚弹过就不要再弹：回到前台补授权（onUiForeground）和 awaitPermission 自带的检查会前后脚都走到这里，
        // 实测（日志 22:43:29）两次相隔 150ms 弹了两个框，用户点掉一个还以为没生效。
        val now = SystemClock.uptimeMillis()
        if (now - lastPermissionRequestAt < PERMISSION_REQUEST_GAP_MS) return
        lastPermissionRequestAt = now
        setState(WiredState.WaitingForUsbPermission(stage))
        log("请求 USB 授权（$stage）")
        try {
            usb.requestPermission(device, UsbCompat.permissionIntent(app, permissionAction))
        } catch (e: RuntimeException) {
            end(WiredEndReason.ERROR, "请求 USB 授权失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * 第二段授权（USB 网卡）被拒或超时后原地重试。返回 true 表示已经重新发起请求、调用方不要再结束会话。
     *
     * 只有已经发过 carInfo（手机切成网卡了，拔线重插代价很大）时才重试；第一段授权失败时手机还在普通状态，
     * 结束会话不会要求拔线，按原样结束更简单，也免得反复弹框烦人。
     */
    private fun retryPermission(usb: UsbManager, device: UsbDevice, stage: UsbStage, token: Int, why: String): Boolean {
        if (!PermissionRetryPolicy.shouldRetry(stage, carInfoSent, permissionRetries)) {
            if (stage == UsbStage.USB_NETWORK && carInfoSent) {
                log("$why，已重试 $permissionRetries 次仍拿不到授权，放弃")
            }
            return false
        }
        permissionRetries++
        log("$why，原地重试授权（第 $permissionRetries 次，不用拔线）")
        handler?.post { requestPermissionNow(usb, device, stage, token) }
        return true
    }

    private fun onPermissionResult(device: UsbDevice, granted: Boolean) {
        if (onGranted == null || device.deviceName != target) return
        val usb = usbManager ?: return
        // 以系统记录的授权为准：安卓 13 以前动态注册的接收器对别的应用开放，广播里的「已授权」可能是伪造的。
        when {
            hasPermission(usb, device) -> permissionGranted(device)
            !granted -> {
                val stage = permissionStage
                if (stage != null && retryPermission(usb, device, stage, phaseToken, "USB 授权被拒")) return
                end(WiredEndReason.USB_PERMISSION_DENIED)
            }
        }
    }

    private fun permissionGranted(device: UsbDevice) {
        val next = onGranted ?: return
        onGranted = null
        permissionStage = null
        permissionRetries = 0
        next(device)
    }

    // ---------------------------------------------------------------- 事件

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 注册时指定了工作线程的 Handler，这里就在工作线程上。
            if (phase == Phase.ENDED) return
            val device = UsbCompat.deviceExtra(intent) ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanDevices()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> onDetached(device)
                permissionAction ->
                    onPermissionResult(device, intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
    }

    private fun onDetached(device: UsbDevice) {
        if (device.deviceName != target) {
            if (phase == Phase.WAIT_PHONE) scanDevices()
            return
        }
        when (phase) {
            Phase.PERMISSION_PHONE -> backToWaitPhone("授权前手机被拔掉")
            // 手机切成 USB 网卡时，普通状态的设备会先断开、约 1.5 秒后网卡设备出现（实测），这是预期的。
            Phase.WAIT_NCM -> log("普通状态的手机已断开，等 USB 网卡出现")
            Phase.PERMISSION_NCM, Phase.CONNECTED -> end(WiredEndReason.PHONE_UNPLUGGED)
            Phase.IDLE, Phase.WAIT_PHONE, Phase.ENDED -> Unit
        }
    }

    private val dataPathListener = object : NcmDataPath.Listener {
        override fun onLinkDown(reason: NcmDataPath.LinkDown) {
            // 在搬运线程上被调用，转到工作线程收尾（收尾要等搬运线程退出）。
            handler?.post {
                if (phase != Phase.CONNECTED) return@post
                when (reason) {
                    NcmDataPath.LinkDown.USB_LINK_LOST -> end(WiredEndReason.LINK_LOST)
                    NcmDataPath.LinkDown.TUNNEL_CLOSED ->
                        end(if (vpnRevoked) WiredEndReason.VPN_REVOKED else WiredEndReason.TUNNEL_CLOSED)
                    NcmDataPath.LinkDown.INTERNAL_ERROR -> end(WiredEndReason.ERROR, "搬运线程出错")
                }
            }
        }

        override fun onMilestone(milestone: NcmDataPath.Milestone, detail: String) {
            // 这两条是排查「连上就断」的关键：前者说明 USB 读一开始就失败（原因写在 detail 里），
            // 后者说明接口确实被别的进程抢走过、又被我们抢了回来（车机上的系统级投屏应用会这么干）。
            when (milestone) {
                NcmDataPath.Milestone.FIRST_USB_READ_ERROR ->
                    log("USB 读失败（第一次）：$detail")
                NcmDataPath.Milestone.USB_INTERFACE_RECLAIMED ->
                    log("USB 接口被别的进程抢走过，已重新抢回来：$detail")
                else -> log("数据面 $milestone $detail")
            }
        }
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (phase == Phase.ENDED) return
            scanDevices()
            handler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    // ---------------------------------------------------------------- 收尾

    private fun end(reason: WiredEndReason, detail: String? = null) {
        if (phase == Phase.ENDED) return
        enterPhase(Phase.ENDED)
        onGranted = null
        permissionStage = null
        handler?.removeCallbacksAndMessages(null)
        unregisterReceiver()
        // 顺序要紧：先等搬运线程退出，再关 USB 连接和 TUN，最后解除 VPN 服务绑定。
        dataPath?.let { if (!it.stop()) log("搬运线程没有按时退出") }
        dataPath = null
        usbLink?.close()
        usbLink = null
        vpnTunnel?.close()
        vpnTunnel = null
        ACTIVE.compareAndSet(this, null)
        log("会话结束：$reason${detail?.let { "（$it）" } ?: ""}")
        setState(WiredState.Ended(reason, replugRequired = carInfoSent, detail = detail))
        // quitSafely 是 API 18 才有；低版本在 PlatformCompat 里退化成 quit()。
        thread?.let { PlatformCompat.quitThread(it) }
    }

    // ---------------------------------------------------------------- 工具

    private fun enterPhase(next: Phase) {
        phase = next
        phaseToken++
    }

    /** 当前阶段内的延迟任务；阶段变了就不执行。 */
    private fun timeout(delayMs: Long, action: () -> Unit) {
        val token = phaseToken
        handler?.postDelayed({ if (phaseToken == token && phase != Phase.ENDED) action() }, delayMs)
    }

    private fun setState(next: WiredState) {
        if (next == state) return
        state = next
        DiagLog.i(TAG, "状态 $next")
        try {
            callback.onStateChanged(next)
        } catch (e: RuntimeException) {
            DiagLog.e(TAG, "onStateChanged 出错", e)
        }
    }

    private fun scheduleStatsLog() {
        val token = phaseToken
        handler?.postDelayed(object : Runnable {
            override fun run() {
                if (phaseToken != token) return
                dataPath?.let { DiagLog.i(TAG, "流量 ${it.stats()}") }
                handler?.postDelayed(this, STATS_INTERVAL_MS)
            }
        }, STATS_INTERVAL_MS)
    }

    private fun registerReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(permissionAction)
        }
        val h = handler ?: return
        UsbCompat.register(app, receiver, filter, h)
        receiverRegistered = true
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            app.unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            // 已经注销过。
        }
    }

    private fun hasPermission(usb: UsbManager, device: UsbDevice): Boolean = try {
        usb.hasPermission(device)
    } catch (e: RuntimeException) {
        false
    }

    private fun isPresent(usb: UsbManager, device: UsbDevice): Boolean = try {
        usb.deviceList.containsKey(device.deviceName)
    } catch (e: RuntimeException) {
        false
    }

    private fun ncmDeviceNames(usb: UsbManager): Set<String> = try {
        usb.deviceList.values.filter { UsbDescriber.phoneMode(it) == PhoneUsbMode.NCM }.map { it.deviceName }.toSet()
    } catch (e: RuntimeException) {
        emptySet()
    }

    private fun log(message: String) {
        DiagLog.i(TAG, message)
    }

    private companion object {
        const val TAG = "OpenHC-Wired"
        const val POLL_INTERVAL_MS = 1000L
        const val GRACE_POLL_MS = 50L
        const val CAR_INFO_ATTEMPTS = 3
        const val CAR_INFO_RETRY_DELAY_MS = 300L

        /** 手机进入普通状态后先等这么久再发 carInfo，避开 HiCar「自动连接」刚启动时的不稳定窗口。 */
        const val CAR_INFO_WARMUP_MS = 1_800L
        /** 两次弹授权框之间至少隔这么久。系统弹框本身要几百毫秒才出来，太近的重复请求只会叠框。 */
        const val PERMISSION_REQUEST_GAP_MS = 1_500L

        const val STATS_INTERVAL_MS = 10_000L
        const val TUN_MTU = 1500

        /** 同一进程里正在进行的会话。 */
        val ACTIVE = AtomicReference<WiredSession?>(null)
    }
}

/**
 * USB 授权被拒或超时后要不要原地重试。纯逻辑，不碰安卓类。
 *
 * 只对第二段（手机已切成 USB 网卡）重试：那时 carInfo 已经发出去了，按原来的逻辑结束会话会要求拔线重插，
 * 而用户往往只是被别的应用抢了前台、把授权框点没了——原地再弹一次框就能救回来，比拔线友好得多。
 * 第一段失败时手机还在普通状态，结束会话不会要求拔线，反复弹框只会烦人，所以不重试。
 */
object PermissionRetryPolicy {

    /** 最多重试几次。 */
    const val LIMIT = 2

    fun shouldRetry(stage: UsbStage, carInfoSent: Boolean, retried: Int): Boolean =
        stage == UsbStage.USB_NETWORK && carInfoSent && retried < LIMIT
}
