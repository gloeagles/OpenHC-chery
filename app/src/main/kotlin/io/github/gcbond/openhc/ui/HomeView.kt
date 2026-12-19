package io.github.gcbond.openhc.ui

import io.github.gcbond.openhc.relay.RelayDiscovery

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.Step
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.WiredNetworkMode
import io.github.gcbond.openhc.settings.WiredNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessNotice
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

/** 首页上和有线连接有关的操作。 */
internal class HomeActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onRetryNow: () -> Unit,
    val onGrantVpn: () -> Unit,
    val onResetTrustStore: () -> Unit,
    /** 车机上插着手机没在连（点过停止、还没同意 VPN 授权）：给出「连接插着的手机」。 */
    val phonePlugged: () -> Boolean = { false },
)

/** 首页「连接手机」卡片上的无线操作。 */
internal class WirelessActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onShowProjection: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAppSettings: () -> Unit,
    /** 去系统里的「修改系统设置」页（安卓 6～7 用旧接口开热点时）。 */
    val onOpenWriteSettings: () -> Unit = {},
    val onEnableBluetooth: () -> Unit,
    val onResetTrustStore: () -> Unit,
    /** 扫码卡片右上角的快捷切换：在「车机开热点」和「5 GHz 直连」之间换（改设置并重画）。 */
    val onSwitchWirelessMode: (Boolean) -> Unit = {},
    /**
     * 「快速回连」：不弹选手机，直接拨上次连成功的那台（和设置页「让车机连这台手机」同一套动作）。
     * 还没连成功过手机时由调用方提示一句，这里不做判断。
     */
    val onQuickConnect: () -> Unit = {},
)

/** 二维码外面补的白边占边长的比例（约 2 个模块）。 */
private const val QR_EXTRA_QUIET = 0.04f

/**
 * 首页：顶栏左边「设置」、正中深浅色切换、右边应用标记和名称；下面一张「连接手机」卡片，页脚是当前模式和版本。
 * 缺身份参数时卡片上面一条提示。
 *
 * 卡片不分有线、无线：空闲时写两种连法（点「开始连接」扫码、插数据线），按钮是「开始连接」（走无线扫码）；
 * 插线由 MainActivity 直接开始有线（插线优先）。开着「只用数据线连接」时不扫码、没有按钮，插上就连。
 * 有线在进行时卡片显示有线的状态，无线在进行时显示无线的（等扫码时是二维码）。窄屏整页滚动。
 *
 * android4-support 分支：main 的 Compose 版本照搬成普通 View 树。页面分五个区（顶栏、身份提示、提示条、卡片、页脚），
 * 每次状态变化只重建内容真的变了的区；页面尺寸或深浅色变了才整页重建。
 * 本分支没有 WiFi Direct（5 GHz 直连）的后端，扫码卡片右上角不放「热点 / 直连」切换。
 */
internal class HomeView(context: Context) : ScrollView(context) {

    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    // 页面分成固定顺序的五个区，各区内容变了才重建：连接过程中状态一直在变，顶栏、提示条、页脚不跟着重建。
    private val topBarSlot = FrameLayout(context)
    private val identitySlot = FrameLayout(context)
    private val bannerSlot = FrameLayout(context)
    private val cardSlot = FrameLayout(context)
    private val footerSlot = FrameLayout(context)

    /** 二维码编码一次要跑完整套 Reed-Solomon，内容与边长没变就复用上一张（每次重画都生成很浪费）。 */
    private var qrCacheKey: String? = null
    private var qrCacheBitmap: android.graphics.Bitmap? = null

    /** 页面几何与配色（宽、高、深浅色、是否撑满）：一变，全部区都重建。 */
    private var pageKey: String? = null
    private var topBarKey: Boolean? = null
    private var identityKey: String? = null
    private var bannerKey: BannerKey? = null
    private var cardKey: CardKey? = null
    private var footerKey: String? = null

    /** 卡片这次是否撑满剩下的高度（几何的一部分，重建卡片时用）。 */
    private var fillPage = false

    /** 提示条显示什么只由这几项决定（文本、要不要按钮都由它们推出）。 */
    private data class BannerKey(
        val wiredPhase: Phase,
        val wiredNotice: Notice?,
        val wirelessPhase: WirelessPhase,
        val wirelessNotice: WirelessNotice?,
        val autoHold: AutoHold?,
        val wiredOnly: Boolean,
    )

    /** 卡片的全部输入：状态没变就不重建（回调不进键：键相等时状态也相等，旧回调的行为一样）。 */
    private data class CardKey(
        val wired: ConnectionUiState,
        val wireless: WirelessUiState,
        val identityLoaded: Boolean,
        val wiredOnly: Boolean,
        val carHotspot: Boolean,
        val wifiDirect: Boolean,
        val lastPhone: String?,
        val quickConnect: Boolean,
        /** 插着手机没在连时卡片上多一个「连接插着的手机」按钮：插拔变化也要重建。 */
        val phonePlugged: Boolean,
    )

    init {
        setBackgroundColor(Palette.Background)
        isFillViewport = true
        identitySlot.visibility = View.GONE
        bannerSlot.visibility = View.GONE
        root.addView(topBarSlot)
        root.addView(identitySlot)
        root.addView(bannerSlot)
        root.addView(cardSlot)
        root.addView(footerSlot)
        addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    fun render(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identity: IdentityLoader.Result,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        onOpenSettings: () -> Unit,
        onToggleTheme: (Boolean) -> Unit = {},
    ) {
        // 中转/接收模式的首页整页重建（root.removeAllViews）会把下面五个区摘掉；回到车机模式时补回来。
        if (root.getChildAt(0) !== topBarSlot || root.childCount != 5) {
            root.removeAllViews()
            root.addView(topBarSlot)
            root.addView(identitySlot)
            root.addView(bannerSlot)
            root.addView(cardSlot)
            root.addView(footerSlot)
            pageKey = null
            topBarKey = null
            identityKey = null
            bannerKey = null
            cardKey = null
            footerKey = null
        }
        val prefs = WirelessPreferences(context)
        val identityLoaded = identity is IdentityLoader.Result.Loaded
        // 设置是在设置页里改的，回到首页时重新读，拿到的都是新值。
        val wiredOnly = prefs.wiredOnly
        val carHotspot = prefs.carHotspot
        val wifiDirect = prefs.usesWifiDirect
        val widthPx = resources.displayMetrics.widthPixels
        val heightPx = resources.displayMetrics.heightPixels
        val widthDp = widthPx / resources.displayMetrics.density
        val heightDp = heightPx / resources.displayMetrics.density
        compactPage = heightDp < Dimens.CompactHeight
        val compact = compactPage
        val sideDp = if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val side = context.dp(sideDp)
        // 和 main 一样：内容够宽、或者竖屏够高时，连接卡片撑满剩下的高度（内容在卡片里上下居中）；
        // 否则（窄横屏）整页滚动。不撑满的话首页下半屏全是空的，看着比 main 局促。
        val wide = widthDp - sideDp * 2 >= WAY_TILE_MIN
        val fill = wide || heightDp >= widthDp
        val wiredState = wired.withoutIdentityNotice()

        setBackgroundColor(Palette.Background)
        val page = "$widthPx|$heightPx|${Palette.dark}|$fill"
        if (page != pageKey) {
            pageKey = page
            fillPage = fill
            root.setPadding(side, 0, side, 0)
            root.layoutParams = (root.layoutParams as? ViewGroup.LayoutParams)?.apply {
                height = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            } ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            topBarSlot.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 10f else 18f)
            }
            identitySlot.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
            }
            bannerSlot.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
            }
            cardSlot.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (fill) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
                if (fill) 1f else 0f,
            ).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
                bottomMargin = context.dp(if (compact) 8f else 12f)
            }
            footerSlot.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(if (compact) 8f else 14f)
            }
            // 几何变了（多半是旋屏、切深浅色），各区全部重来。
            topBarKey = null
            identityKey = null
            bannerKey = null
            cardKey = null
            footerKey = null
        }

        if (topBarKey != compact) {
            topBarKey = compact
            topBarSlot.removeAllViews()
            topBarSlot.addView(
                topBar(
                    context,
                    start = listOf(
                        topBarButton(context, context.getString(R.string.action_settings), glyph = Glyphs.Gear, onClick = onOpenSettings),
                    ),
                    end = listOf(
                        appMark(context),
                        pageTitle(context, context.getString(R.string.app_name)),
                    ),
                    onToggleTheme = onToggleTheme,
                ),
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        val identityText = when (identity) {
            IdentityLoader.Result.Missing -> context.getString(R.string.home_identity_missing)
            is IdentityLoader.Result.Invalid -> context.getString(R.string.home_identity_invalid, identity.reason)
            is IdentityLoader.Result.Loaded -> null
        }
        if (identityKey != identityText) {
            identityKey = identityText
            identitySlot.removeAllViews()
            if (identityText == null) {
                identitySlot.visibility = View.GONE
            } else {
                identitySlot.visibility = View.VISIBLE
                identitySlot.addView(
                    identityNotice(identityText),
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
        }

        val newBannerKey = BannerKey(wiredState.phase, wiredState.notice, wireless.phase, wireless.notice, wireless.autoHold, wiredOnly)
        if (bannerKey != newBannerKey) {
            bannerKey = newBannerKey
            bannerSlot.removeAllViews()
            val view = homeBanners(wiredState, wireless, wiredOnly, wirelessActions)
            if (view == null) {
                bannerSlot.visibility = View.GONE
            } else {
                bannerSlot.visibility = View.VISIBLE
                bannerSlot.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        val newCardKey = CardKey(
            wiredState, wireless, identityLoaded, wiredOnly, carHotspot, wifiDirect, prefs.lastPhone, prefs.quickConnect,
            actions.phonePlugged(),
        )
        if (cardKey != newCardKey) {
            cardKey = newCardKey
            cardSlot.removeAllViews()
            cardSlot.addView(
                connectCard(
                    wiredState, wireless, identityLoaded, wiredOnly, carHotspot, wifiDirect, actions, wirelessActions, onShowProjection, fillPage,
                    lastPhone = prefs.lastPhone,
                    quickConnect = prefs.quickConnect,
                ),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (fillPage) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val mode = modeSummary(context, prefs)
        if (footerKey != mode) {
            footerKey = mode
            footerSlot.removeAllViews()
            footerSlot.addView(footer(mode), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** 缺连接参数时的提示卡片：醒目的提醒色底，正常时不显示。 */
    private fun identityNotice(text: String): View {
        val inner = context.column()
        inner.addView(
            context.textView(context.getString(R.string.home_identity_title), sizeSp = UiType.status, color = Palette.Warn, bold = true),
        )
        inner.addView(
            context.textView(text, sizeSp = UiType.hint, color = Palette.Text).apply {
                setPadding(0, context.dp(4f), 0, 0)
            },
        )
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.roundedBackground(Palette.WarnBackground, 14f, Palette.WarnBorder)
            setPadding(context.dp(16f), context.dp(10f), context.dp(16f), context.dp(10f))
            addView(inner)
        }
    }

    /**
     * 空闲时要车主注意的事，放在卡片上方的琥珀色提示条里：上次连接为什么结束、为什么开始不了、自动连接缺什么
     * （缺的能直接去处理时带一个按钮）。连接进行中这些写在卡片里。
     */
    private fun homeBanners(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        wiredOnly: Boolean,
        actions: WirelessActions,
    ): View? {
        if (wired.phase != Phase.IDLE || wireless.phase != WirelessPhase.IDLE) return null
        val wiredNotice = wired.notice?.let { noticeText(context, it) }
        val wirelessNotice = wireless.notice?.takeUnless { wiredOnly || it == WirelessNotice.WiredOnly }
            ?.let { wirelessNoticeText(context, it) }
        // 缺身份参数由上面的身份提示卡片说，不重复。
        val hold = wireless.autoHold?.takeIf { !wiredOnly && it.needsAction() && it != AutoHold.IDENTITY_MISSING }
        val holdText = hold?.let { wirelessAutoHoldText(context, it) }
        if (wiredNotice == null && wirelessNotice == null && holdText == null) return null
        val column = context.column()
        fun banner(text: String, action: String? = null, onAction: (() -> Unit)? = null) {
            column.addView(warnBanner(text, action, onAction), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { if (column.childCount > 0) topMargin = context.dp(8f) })
        }
        wiredNotice?.let { banner(it) }
        wirelessNotice?.let { banner(it) }
        if (hold != null && holdText != null) {
            val action: Pair<String?, (() -> Unit)?> = when (hold) {
                AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING ->
                    context.getString(R.string.home_banner_open_settings) to actions.onOpenSettings
                AutoHold.BLUETOOTH_OFF -> context.getString(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
                AutoHold.PERMISSIONS_MISSING -> context.getString(R.string.wireless_action_grant) to actions.onStart
                else -> null to null
            }
            banner(holdText, action.first, action.second)
        }
        return column
    }

    /** 琥珀色细框的一条：左边提醒图标，右边可以带一个按钮。 */
    private fun warnBanner(text: String, action: String?, onAction: (() -> Unit)?): LinearLayout {
        val row = context.row().apply {
            background = context.roundedBackground(Palette.WarnBackground, 14f, Palette.WarnBorder)
            setPadding(context.dp(16f), context.dp(if (compactPage) 8f else 10f), context.dp(16f), context.dp(if (compactPage) 8f else 10f))
        }
        row.addView(
            IconView(context, Glyphs.Alert, Palette.Warn, context.dp(20f)),
            LinearLayout.LayoutParams(context.dp(20f), context.dp(20f)).apply { rightMargin = context.dp(12f) },
        )
        row.addView(
            context.textView(text, sizeSp = if (compactPage) 14f else 15f, color = Palette.Text),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (action != null && onAction != null) {
            row.addView(
                context.textView(action, sizeSp = UiType.action(compactPage), color = Palette.Warn).apply {
                    gravity = Gravity.CENTER
                    background = context.roundedBackground(0x00000000, 12f, Palette.Warn)
                    setPadding(context.dp(16f), context.dp(9f), context.dp(16f), context.dp(9f))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAction() }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = context.dp(12f)
                },
            )
        }
        return row
    }

    /**
     * 首页的卡片：有线在进行就显示有线的状态，无线在进行就显示无线的（等扫码时是二维码），都没有就是两种连法和「开始连接」。
     * 除了等扫码，都是居中排：大图标、状态、一两句说明、按钮。
     */
    private fun connectCard(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        wiredOnly: Boolean,
        carHotspot: Boolean,
        wifiDirect: Boolean,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        fill: Boolean,
        /** 上次连成功的那台手机的蓝牙地址（「快速回连」拨它）。还没连成功过是 null。 */
        lastPhone: String?,
        /** 设置里开着「首页显示『快速回连』」。 */
        quickConnect: Boolean,
    ): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        when {
            wired.phase != Phase.IDLE -> {
                // 要用户动手处理的状态（关 USB 调试、拔线重插、手机迟迟不响应）用提醒色。
                val warning = wired.phase == Phase.USB_DEBUGGING_ON || wired.phase == Phase.REPLUG_REQUIRED ||
                    wired.step == Step.PHONE_SWITCH_SLOW
                centered {
                    inner.addView(statusHead(Glyphs.Plug, phaseTitle(context, wired.phase), if (warning) Palette.Warn else Palette.Text))
                    inner.addView(spacerV(if (compactPage) 14f else 24f))
                    wiredBody(inner, wired, warning)
                    inner.addView(spacerV(if (compactPage) 14f else 24f))
                    inner.addView(buttonRow(wiredButtons(wired, actions, onShowProjection)))
                }
            }
            wireless.phase != WirelessPhase.IDLE -> {
                val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
                if (qr != null) {
                    wirelessScanContent(inner, wireless, qr, wirelessActions)
                } else {
                    inner.addView(statusHead(Glyphs.Wifi, wirelessPhaseTitle(context, wireless), Palette.Text))
                    inner.addView(spacerV(if (compactPage) 14f else 24f))
                    centered { wirelessStatusBody(inner, wireless) }
                    inner.addView(spacerV(if (compactPage) 14f else 24f))
                    inner.addView(buttonRow(wirelessActiveButtons(wireless, wirelessActions)))
                }
            }
            else -> {
                // 空闲：「开始连接」紧跟在两种连法下面，说明放最后（按钮要显眼）。
                inner.addView(ways(wiredOnly, carHotspot, wifiDirect, wirelessActions))
                inner.addView(spacerV(if (compactPage) 14f else 24f))
                centered {
                    inner.addView(buttonRow(idleButtons(wired, wireless, identityLoaded, wiredOnly, actions, wirelessActions, lastPhone, quickConnect)))
                    inner.addView(spacerV(if (compactPage) 7f else 12f))
                    idleLines(inner, wireless, wiredOnly, carHotspot, wifiDirect, lastPhone, quickConnect)
                }
            }
        }
        return cardBox(context, inner, centerVertically = fill)
    }

    /** 把后面往卡片里加的内容整体按居中排（状态页居中，宽屏等扫码时右栏靠左）。 */
    private fun centered(block: () -> Unit) {
        centeredText = true
        try {
            block()
        } finally {
            centeredText = false
        }
    }

    /** 状态页的文字是否居中。 */
    private var centeredText = false

    /** 进行中的状态：大图标，下面状态（「等待插线」「正在连接」「投屏中」……）。 */
    private fun statusHead(glyph: String, title: String, titleColor: Int): LinearLayout {
        val column = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        column.addView(iconTile(context, glyph, large = true))
        column.addView(
            context.textView(title, sizeSp = UiType.cardTitle(compactPage), color = titleColor, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, context.dp(if (compactPage) 10f else 16f), 0, 0)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return column
    }

    /**
     * 空闲：两种连法并排（窄屏上下排；开着「只用数据线连接」时只有插线）。
     * 扫码那张卡片右上角有个切换图标，点一下在「车机开热点」和「5 GHz 直连」之间换，只换标题；
     * 卡片里的说明两种模式共用一条，切换后卡片高度不会变，模式相关的提示放在卡片下方。
     * 「车机自带热点」是车主自己配的，不给一键切换顶掉。
     */
    private fun ways(wiredOnly: Boolean, carHotspot: Boolean, wifiDirect: Boolean, actions: WirelessActions): View {
        val wide = resources.displayMetrics.widthPixels / resources.displayMetrics.density - 2 * Dimens.PageSide >= WAY_TILE_MIN
        val showSwitch = !wiredOnly && !carHotspot
        fun scanTile(): View = wayTile(
            Glyphs.Wifi,
            context.getString(if (wifiDirect) R.string.home_scan_title_direct else R.string.home_scan_title_hotspot),
            context.getString(R.string.home_scan_text),
            switch = if (showSwitch) {
                { actions.onSwitchWirelessMode(!wifiDirect) }
            } else {
                null
            },
        )
        fun cableTile(): View = wayTile(
            Glyphs.Plug,
            context.getString(R.string.home_way_cable_title),
            context.getString(if (wiredOnly) R.string.home_way_cable_text_only else R.string.home_way_cable_text),
        )
        return when {
            wiredOnly -> cableTile().apply {
                layoutParams = LinearLayout.LayoutParams(context.dp(WAY_TILE_MAX), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            // 并排：两张卡片加起来最宽 WAY_TILE_MAX * 2 + 20（和 main 一样），居中，别在宽屏上拉成一整条。
            wide -> LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                // 高度都用 wrap_content：外层容器高度按内容算，子视图 MATCH_PARENT 会塌成 0。
                addView(scanTile(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(spacerH(TILE_GAP_DP))
                addView(cableTile(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }.let { row ->
                // 外面套一层把宽度收到 WAY_TILE_MAX * 2 + 20 以内并居中。
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(row, LinearLayout.LayoutParams(
                        minOf(
                            context.dp(WAY_TILE_MAX * 2 + TILE_GAP_DP),
                            resources.displayMetrics.widthPixels - 2 * context.dp(Dimens.PageSide),
                        ),
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ))
                }
            }
            else -> context.column().apply {
                addView(scanTile(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(cableTile(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(12f)
                })
            }
        }
    }

    /**
     * 一种连法：上面大图标，下面名称和一句话，居中。[switch] 不为空时摆在卡片右上角
     * （扫码那张卡片用它切换热点 / 直连），点它不触发卡片本身的其他行为。
     */
    private fun wayTile(glyph: String, title: String, text: String, switch: (() -> Unit)? = null): View {
        val padV = if (compactPage) 16 else 24
        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = context.roundedBackground(Palette.SegmentBackground, 18f)
            setPadding(context.dp(20f), context.dp(padV.toFloat()), context.dp(20f), context.dp(padV.toFloat()))
            addView(iconTile(context, glyph, large = true))
            addView(
                context.textView(title, sizeSp = UiType.rowTitle(compactPage) * 1.15f, color = Palette.Text, bold = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, context.dp(if (compactPage) 10f else 14f), 0, 0)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                context.textView(text, sizeSp = UiType.rowSummary(compactPage), color = Palette.Muted).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, context.dp(4f), 0, 0)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        if (switch == null) return tile
        // 右上角一个圈起来的互换图标，压在卡片上。
        val side = if (compactPage) 40 else 44
        val button = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = context.roundedBackground(Palette.Tint, side / 2f)
            addView(IconView(context, Glyphs.Swap, Palette.Accent, context.dp(side * 0.5f)))
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(
                if (title == context.getString(R.string.home_scan_title_direct)) {
                    R.string.home_scan_switch_to_hotspot
                } else {
                    R.string.home_scan_switch_to_direct
                },
            )
            setOnClickListener { switch() }
        }
        return android.widget.FrameLayout(context).apply {
            addView(tile, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            addView(button, android.widget.FrameLayout.LayoutParams(context.dp(side.toFloat()), context.dp(side.toFloat()), Gravity.TOP or Gravity.END).apply {
                val m = if (compactPage) 8 else 10
                setMargins(0, context.dp(m.toFloat()), context.dp(m.toFloat()), 0)
            })
        }
    }

    /**
     * 空闲时的小字：车机蓝牙和无线方式，自动连接的情况（只是说明的那些）。要处理的事在上方提示条里。
     * 扫码卡片有切换（热点 / 直连）时，在这里补一句这个模式适合谁：热点模式下用琥珀色提醒鸿蒙 2.0 的手机只能用直连。
     */
    private fun idleLines(
        inner: LinearLayout,
        wireless: WirelessUiState,
        wiredOnly: Boolean,
        carHotspot: Boolean,
        wifiDirect: Boolean,
        lastPhone: String?,
        quickConnect: Boolean,
    ) {
        if (wiredOnly) {
            inner.addView(line(context.getString(R.string.home_connect_wired_only_note), Palette.Muted))
        } else {
            inner.addView(line(context.getString(R.string.wireless_tagline) + " " + wirelessNetworkText(context, wireless, wifiDirect), Palette.Muted))
            // 「快速回连」只在设置里开了才显示，说明也只在这时写：拨的是哪台，连成功过一次以后才写得出名字。
            if (quickConnect) {
                inner.addView(
                    line(
                        if (lastPhone != null) {
                            context.getString(R.string.home_quick_connect_note, PhoneLabel.of(context, lastPhone))
                        } else {
                            context.getString(R.string.home_quick_connect_none)
                        },
                        Palette.Muted,
                    ),
                )
            }
            if (!carHotspot) {
                inner.addView(
                    line(
                        context.getString(if (wifiDirect) R.string.home_scan_direct_note else R.string.home_scan_hotspot_note),
                        if (wifiDirect) Palette.Muted else Palette.Warn,
                    ),
                )
            }
            wireless.autoHold?.takeUnless { it.needsAction() }?.let { wirelessAutoHoldText(context, it) }
                ?.let { inner.addView(line(it, Palette.Muted)) }
        }
    }

    /** 等扫码：状态、二维码、连接码、说明、「停止」。 */
    private fun wirelessScanContent(inner: LinearLayout, state: WirelessUiState, qr: String, actions: WirelessActions) {
        inner.addView(
            context.textView(wirelessPhaseTitle(context, state), sizeSp = UiType.cardTitle(compactPage), color = Palette.Text, bold = true).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val qrHolder = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, context.dp(8f), 0, context.dp(8f))
        }
        // 二维码按卡片宽度算，最大 260dp。
        val widthPx = resources.displayMetrics.widthPixels
        val sidePx = context.dp(if (widthPx / resources.displayMetrics.density >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow)
        val cardPad = context.dp((if (compactPage) Dimens.CardPaddingCompact else Dimens.CardPadding).toFloat())
        val available = (widthPx - sidePx * 2 - cardPad * 2).coerceAtLeast(context.dp(QrPinLayout.MIN_QR))
        val qrPx = minOf(available, context.dp(QrPinLayout.MAX_QR)).coerceAtLeast(context.dp(QrPinLayout.FLOOR_QR))
        qrHolder.addView(ImageView(context).apply {
            setImageBitmap(qrBitmap(qr, qrPx))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.WHITE)
            // 老车机屏幕小，不做平滑，模块边缘保持锐利。
            (drawable as? android.graphics.drawable.BitmapDrawable)?.paint?.isFilterBitmap = false
        }, LinearLayout.LayoutParams(qrPx, qrPx))

        state.pinCode?.let { pin ->
            val widthDp = qrPx / resources.displayMetrics.density
            val (box, gap) = QrPinLayout.pinRow(
                widthDp,
                pin.length,
                if (compactPage) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            if (box > 0f) {
                qrHolder.addView(spacerV(if (compactPage) 10f else 16f))
                qrHolder.addView(pinBoxes(context, pin, box, gap))
            }
        }
        inner.addView(qrHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        centered {
            inner.addView(bodyText(wirelessHint(context, state), Palette.Text2))
            inner.addView(line(context.getString(R.string.home_connect_or_cable), Palette.Muted))
            if (state.addressMismatch) inner.addView(line(context.getString(R.string.wireless_warning_manual_address), Palette.Warn))
            state.notice?.let { inner.addView(line(wirelessNoticeText(context, it), Palette.Warn)) }
            inner.addView(line(wirelessNetworkText(context, state), Palette.Muted))
            inner.addView(spacerV(if (compactPage) 10f else 16f))
            inner.addView(buttonRow(listOf(stopButton(state, actions))))
        }
    }

    private fun qrBitmap(content: String, sizePx: Int): android.graphics.Bitmap {
        val key = "$sizePx:$content"
        qrCacheBitmap?.let { if (qrCacheKey == key) return it }
        return QrCodes.bitmap(content, sizePx).also {
            qrCacheKey = key
            qrCacheBitmap = it
        }
    }

    /** 无线连接中（没有二维码时）的正文：现在在做什么，连接码，要注意的事。 */
    private fun wirelessStatusBody(inner: LinearLayout, state: WirelessUiState) {
        inner.addView(bodyText(wirelessHint(context, state), Palette.Text2))
        inner.addView(line(wirelessNetworkText(context, state), Palette.Muted))
        state.pinCode?.let { pin ->
            val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density - 64f
            val (box, gap) = QrPinLayout.pinRow(
                widthDp,
                pin.length,
                if (compactPage) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            if (box > 0f) {
                inner.addView(pinBoxes(context, pin, box, gap), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(14f) })
            }
        }
        if (state.addressMismatch) inner.addView(line(context.getString(R.string.wireless_warning_manual_address), Palette.Warn))
        state.notice?.let { inner.addView(line(wirelessNoticeText(context, it), Palette.Warn)) }
    }

    /** 有线连接中的正文：现在在做什么，配对时一排连接码，要注意的事。 */
    private fun wiredBody(inner: LinearLayout, state: ConnectionUiState, warning: Boolean) {
        inner.addView(bodyText(phaseHint(context, state), if (warning) Palette.Warn else Palette.Text2))
        val pin = state.pinCode
        if (state.phase == Phase.PAIRING && pin != null) {
            val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density - 64f
            val (box, gap) = QrPinLayout.pinRow(
                widthDp,
                pin.length,
                if (compactPage) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            if (box > 0f) {
                inner.addView(pinBoxes(context, pin, box, gap), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(14f) })
            }
        }
        state.notice?.let { inner.addView(line(noticeText(context, it), Palette.Warn)) }
    }

    private fun stopButton(state: WirelessUiState, actions: WirelessActions): View =
        pillButton(context, context.getString(R.string.action_stop), primary = false, enabled = state.phase != WirelessPhase.STOPPING, onClick = actions.onStop)

    private fun wirelessActiveButtons(state: WirelessUiState, actions: WirelessActions): List<View> {
        val buttons = mutableListOf<View>()
        if (state.phase == WirelessPhase.PROJECTING) {
            buttons += pillButton(context, context.getString(R.string.action_show_projection), onClick = actions.onShowProjection)
        }
        buttons += stopButton(state, actions)
        return buttons
    }

    private fun wiredButtons(state: ConnectionUiState, actions: HomeActions, onShowProjection: () -> Unit): List<View> {
        val buttons = mutableListOf<View>()
        if (state.phase == Phase.PROJECTING) {
            buttons += pillButton(context, context.getString(R.string.action_show_projection), onClick = onShowProjection)
        }
        if (state.phase == Phase.REPLUG_REQUIRED) {
            buttons += pillButton(context, context.getString(R.string.action_retry_now), primary = false, onClick = actions.onRetryNow)
        }
        buttons += pillButton(
            context,
            context.getString(R.string.action_stop),
            primary = false,
            enabled = state.phase != Phase.STOPPING,
            onClick = actions.onStop,
        )
        return buttons
    }

    /** 空闲时的按钮：「快速回连」+「开始连接」；缺权限、蓝牙没开等时换成去处理的按钮。 */
    private fun idleButtons(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        wiredOnly: Boolean,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        lastPhone: String?,
        quickConnect: Boolean,
    ): List<View> {
        if (wired.notice == Notice.VpnConsentRequired) {
            // 「总是 TUN」档下授权是必须的，按钮上就不再写「可选」。
            val tunOnly = WiredNetworkPreferences(context).mode == WiredNetworkMode.TUN
            val label = context.getString(if (tunOnly) R.string.action_grant_vpn_required else R.string.action_grant_vpn)
            return listOf(pillButton(context, label, wide = true, onClick = actions.onGrantVpn))
        }
        if (wired.notice is Notice.TrustStoreCorrupt) {
            return listOf(pillButton(context, context.getString(R.string.action_reset_trust), wide = true, onClick = actions.onResetTrustStore))
        }
        val buttons = mutableListOf<View>()
        // 手机插着却没在连（点过停止、还没同意 VPN 授权、插线时界面没开）：给一个连它的按钮，不用拔了重插。
        if (actions.phonePlugged()) {
            buttons += pillButton(
                context,
                context.getString(R.string.action_connect_plugged),
                primary = wiredOnly,
                wide = wiredOnly,
                onClick = actions.onStart,
            )
        }
        if (!wiredOnly) buttons += wirelessIdleButtons(wireless, identityLoaded, wirelessActions, lastPhone, quickConnect)
        return buttons
    }

    private fun wirelessIdleButtons(
        state: WirelessUiState,
        identityLoaded: Boolean,
        actions: WirelessActions,
        lastPhone: String?,
        quickConnect: Boolean,
    ): List<View> {
        val start = context.getString(R.string.home_connect_start)
        // 「快速回连」：直接拨上次连成功的那台，不弹选手机。还没有连成功过的手机时按钮也在，点了一行提示怎么先连一次。
        val quick = pillButton(
            context,
            context.getString(R.string.home_quick_connect),
            primary = false,
            onClick = actions.onQuickConnect,
        )
        return when (val notice = state.notice) {
            is WirelessNotice.PermissionsDenied -> if (notice.permanently) {
                listOf(
                    pillButton(context, context.getString(R.string.wireless_action_app_settings), onClick = actions.onOpenAppSettings),
                    pillButton(context, start, primary = false, onClick = actions.onStart),
                )
            } else {
                listOf(pillButton(context, context.getString(R.string.wireless_action_grant), onClick = actions.onStart))
            }
            // 「修改系统设置」只能去系统设置页打开：给它自己的按钮，别让车主以为只能干看着。
            WirelessNotice.WriteSettingsRequired -> listOf(
                pillButton(context, context.getString(R.string.wireless_action_app_settings), onClick = actions.onOpenWriteSettings),
                pillButton(context, start, primary = false, onClick = actions.onStart),
            )
            WirelessNotice.BluetoothOff -> listOf(
                pillButton(context, context.getString(R.string.wireless_action_enable_bt), onClick = actions.onEnableBluetooth),
                pillButton(context, start, primary = false, onClick = actions.onStart),
            )
            WirelessNotice.BluetoothAddressMissing ->
                listOf(pillButton(context, context.getString(R.string.wireless_action_fill_bt), onClick = actions.onOpenSettings))
            is WirelessNotice.TrustStoreCorrupt ->
                listOf(pillButton(context, context.getString(R.string.action_reset_trust), onClick = actions.onResetTrustStore))
            // 正常空闲：设置里开了「首页显示『快速回连』」才在左边放它（拨上次那台），右边「开始连接」扫码。
            // 没开时「开始连接」独占一行。
            else -> if (quickConnect) {
                // 两个按钮并排、各占一半：都用 pillButton 的 minWidth 会叠起来超过卡片宽，窄屏上文字被挤成竖排。
                listOf(
                    quickStartRow(
                        quick,
                        pillButton(context, start, enabled = identityLoaded, onClick = actions.onStart),
                    ),
                )
            } else {
                listOf(pillButton(context, start, enabled = identityLoaded, onClick = actions.onStart))
            }
        }
    }

    /**
     * 「快速回连」和「开始连接」跟上面两种连法对齐：
     * 宽屏时两张卡片并排，这排按钮就按同样的总宽、同样的间距各占一半，左右边线和中间缝隙都压在卡片上；
     * 窄屏时卡片是上下两张满宽，按钮也上下排、各自满宽。
     */
    private fun quickStartRow(quick: View, start: View): View {
        val widthPx = resources.displayMetrics.widthPixels
        val sideDp = if (widthPx / resources.displayMetrics.density >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val wide = widthPx / resources.displayMetrics.density - 2 * sideDp >= WAY_TILE_MIN
        // pillButton 自带 minWidth（180/320dp），两个并排会超过卡片宽：把 minWidth 清掉，宽度由这里定死。
        listOf(quick, start).forEach { (it as? TextView)?.minimumWidth = 0 }
        if (!wide) {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(quick, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(start, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(12f)
                })
                // 告诉 buttonRow 这一块要占满卡片宽（否则按钮会缩成自己的最小宽，跟上面两张卡片对不齐）。
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        // 和 ways() 里并排两张卡片用同一个式子算总宽，才能严丝合缝对上。
        val total = minOf(
            context.dp(WAY_TILE_MAX * 2 + TILE_GAP_DP),
            widthPx - 2 * context.dp(sideDp),
        )
        val gap = context.dp(TILE_GAP_DP)
        val each = (total - gap) / 2
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(quick, LinearLayout.LayoutParams(each, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(start, LinearLayout.LayoutParams(each, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = gap })
        }
    }

    /**
     * 中转模式首页：只有无线连接，原来的有线位置换成「接收端列表 + 扫描」，勾选接收设备后才允许开始连接。
     * 正在连 HiCar（非空闲）时沿用原无线卡片（二维码/状态/停止）。
     */
    fun renderRelay(
        wired: ConnectionUiState,
        wireless: WirelessUiState,
        identity: IdentityLoader.Result,
        actions: HomeActions,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        onOpenSettings: () -> Unit,
        onToggleTheme: (Boolean) -> Unit = {},
        wiredIp: String?,
        onOpenUsbTether: () -> Unit,
        receivers: List<RelayDiscovery.ReceiverInfo>,
        scanning: Boolean,
        selectedIp: String?,
        onScan: () -> Unit,
        onSelect: (RelayDiscovery.ReceiverInfo) -> Unit,
    ) {
        val prefs = WirelessPreferences(context)
        val identityLoaded = identity is IdentityLoader.Result.Loaded
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val heightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        compactPage = heightDp < Dimens.CompactHeight
        val compact = compactPage
        val sideDp = if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val side = context.dp(sideDp)
        val wide = widthDp - sideDp * 2 >= WAY_TILE_MIN
        val fill = wide || heightDp >= widthDp
        root.removeAllViews()
        setBackgroundColor(Palette.Background)
        root.setPadding(side, 0, side, 0)
        root.layoutParams = (root.layoutParams as? ViewGroup.LayoutParams)?.apply {
            height = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        } ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(
            topBar(
                context,
                start = listOf(
                    topBarButton(context, context.getString(R.string.action_settings), glyph = Glyphs.Gear, onClick = onOpenSettings),
                ),
                end = listOf(appMark(context), pageTitle(context, context.getString(R.string.app_name))),
                onToggleTheme = onToggleTheme,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 10f else 18f)
            },
        )
        val identityText = when (identity) {
            IdentityLoader.Result.Missing -> context.getString(R.string.home_identity_missing)
            is IdentityLoader.Result.Invalid -> context.getString(R.string.home_identity_invalid, identity.reason)
            is IdentityLoader.Result.Loaded -> null
        }
        identityText?.let { root.addView(identityNotice(it)) }
        val card = when {
            // 中转模式投屏中：本机不显示画面（画面已转发到接收端），只给「中转中 + 停止」，不提供「回到投屏画面」。
            wireless.phase == WirelessPhase.PROJECTING -> relayProjectingCard(selectedIp, wirelessActions.onStop, fill)
            // 扫码/连接中：沿用无线卡片（二维码/进度/停止）——手机扫的是本机二维码。
            wireless.phase != WirelessPhase.IDLE -> connectCard(
                wired.withoutIdentityNotice(), wireless, identityLoaded, false, prefs.carHotspot, prefs.usesWifiDirect,
                actions, wirelessActions, onShowProjection, fill, prefs.lastPhone, quickConnect = false,
            )
            else -> relayConnectCard(wireless, wirelessActions, receivers, scanning, selectedIp, onScan, onSelect, wiredIp, onOpenUsbTether, fill)
        }
        root.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (fill) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
                if (fill) 1f else 0f,
            ).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
                bottomMargin = context.dp(if (compact) 8f else 12f)
            },
        )
        root.addView(
            footer(modeSummary(context, prefs)),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(if (compact) 8f else 14f)
            },
        )
    }

    /** 中转模式投屏中卡片：本机不显示画面，只显示「中转中」状态和停止，避免中转端误显示投屏画面。 */
    private fun relayProjectingCard(selectedIp: String?, onStop: () -> Unit, fill: Boolean): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        inner.addView(statusHead(Glyphs.Wifi, "中转中", Palette.Text))
        inner.addView(spacerV(if (compactPage) 10f else 14f))
        val target = if (selectedIp.isNullOrEmpty()) "接收端" else "接收端（$selectedIp）"
        inner.addView(line("画面与声音已转发到$target，本机不显示画面。", Palette.Muted))
        inner.addView(spacerV(if (compactPage) 14f else 20f))
        inner.addView(buttonRow(listOf(pillButton(context, "停止", primary = false, enabled = true, onClick = onStop))))
        return cardBox(context, inner, centerVertically = fill)
    }

    /** 中转模式空闲卡片：扫描 + 接收端列表（点击勾选）+ 开始连接（需先勾选）。 */
    private fun relayConnectCard(
        wireless: WirelessUiState,
        wirelessActions: WirelessActions,
        receivers: List<RelayDiscovery.ReceiverInfo>,
        scanning: Boolean,
        selectedIp: String?,
        onScan: () -> Unit,
        onSelect: (RelayDiscovery.ReceiverInfo) -> Unit,
        wiredIp: String?,
        onOpenUsbTether: () -> Unit,
        fill: Boolean,
    ): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        inner.addView(statusHead(Glyphs.Wifi, "中转模式", Palette.Text))
        inner.addView(spacerV(if (compactPage) 10f else 14f))
        inner.addView(line("扫描并勾选一台接收设备，再点「开始连接」；手机会自动连到本机。", Palette.Muted))
        // 有线中转：USB 直连时两端要在同一网段——一端开「USB 共享网络」后会自动落到 192.168.42.x。
        if (wiredIp != null) {
            inner.addView(line("有线已就绪：$wiredIp（与接收端同网段即可走有线）", Palette.Text2))
        } else {
            inner.addView(line("有线未就绪：USB 直连请在系统里开启「USB 共享网络」", Palette.Warn))
            inner.addView(spacerV(6f))
            inner.addView(buttonRow(listOf(pillButton(context, "打开 USB 共享设置", primary = false, enabled = true, onClick = onOpenUsbTether))))
        }

        val scanRow = context.row()
        val tip = when {
            scanning -> "扫描中…"
            receivers.isEmpty() -> "未发现接收设备，点右侧扫描"
            else -> "发现 ${receivers.size} 台接收设备"
        }
        scanRow.addView(
            line(tip, if (receivers.isEmpty() && !scanning) Palette.Warn else Palette.Muted),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        scanRow.addView(pillButton(context, if (scanning) "扫描中" else "扫描", primary = false, enabled = !scanning, onClick = onScan))
        inner.addView(scanRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })

        for (r in receivers) {
            val sel = r.ip == selectedIp
            val row = context.row().apply {
                background = context.roundedBackground(
                    if (sel) Palette.WarnBackground else Palette.Background, 12f, if (sel) Palette.Warn else Palette.Muted,
                )
                setPadding(context.dp(12f), context.dp(8f), context.dp(12f), context.dp(8f))
                isClickable = true
                isFocusable = true
                setOnClickListener { onSelect(r) }
            }
            row.addView(
                context.textView("${r.name}  ${r.ip}", sizeSp = UiType.status, color = Palette.Text, bold = sel),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(context.textView("${r.width}x${r.height} @${r.fps}", sizeSp = UiType.hint, color = Palette.Muted))
            inner.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6f)
            })
        }

        inner.addView(spacerV(if (compactPage) 14f else 20f))
        inner.addView(
            buttonRow(
                listOf(
                    pillButton(context, "开始连接", primary = true, enabled = selectedIp != null, wide = true, onClick = wirelessActions.onStart),
                ),
            ),
        )
        if (selectedIp == null) {
            inner.addView(spacerV(6f))
            inner.addView(line("请先扫描并勾选接收设备", Palette.Warn))
        }
        return cardBox(context, inner, centerVertically = fill)
    }

    /** 接收模式首页：镜像中转端的无线入口——显示中转二维码，并可触发中转端的「无线连接 / 快速连接」。 */
    fun renderReceiver(
        wireless: WirelessUiState,
        qr: String?,
        phaseOrdinal: Int,
        relayConnected: Boolean,
        mirrorTitle: String?,
        mirrorDetail: String?,
        mirrorNotice: String?,
        wiredIp: String?,
        canControl: Boolean,
        onWireless: () -> Unit,
        onQuick: () -> Unit,
        onStop: () -> Unit,
        onOpenSettings: () -> Unit,
        onToggleTheme: (Boolean) -> Unit = {},
    ) {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val heightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        compactPage = heightDp < Dimens.CompactHeight
        val compact = compactPage
        val sideDp = if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val side = context.dp(sideDp)
        root.removeAllViews()
        setBackgroundColor(Palette.Background)
        root.setPadding(side, 0, side, 0)
        root.layoutParams = (root.layoutParams as? ViewGroup.LayoutParams)?.apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        } ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root.addView(
            topBar(
                context,
                start = listOf(
                    topBarButton(context, context.getString(R.string.action_settings), glyph = Glyphs.Gear, onClick = onOpenSettings),
                ),
                end = listOf(appMark(context), pageTitle(context, context.getString(R.string.app_name))),
                onToggleTheme = onToggleTheme,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 10f else 18f)
            },
        )
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val shownTitle = if (phaseOrdinal > 0) (mirrorTitle ?: "接收模式") else "接收模式"
        inner.addView(statusHead(Glyphs.Wifi, shownTitle, Palette.Text))
        centered {
            inner.addView(spacerV(if (compactPage) 10f else 14f))
            inner.addView(
                line(
                    if (relayConnected) "当前连接中转端：已连接" else "当前连接中转端：未连接",
                    if (relayConnected) Palette.Text2 else Palette.Warn,
                ),
            )
            inner.addView(
                line(
                    if (wiredIp != null) "本机有线 IP：$wiredIp" else "本机有线 IP：未就绪",
                    Palette.Muted,
                ),
            )
            if (qr != null) {
                inner.addView(spacerV(8f))
                val sidePx = context.dp(sideDp)
                val available = (resources.displayMetrics.widthPixels - sidePx * 2 - context.dp(48f))
                    .coerceAtLeast(context.dp(QrPinLayout.MIN_QR))
                val qrPx = minOf(available, context.dp(QrPinLayout.MAX_QR)).coerceAtLeast(context.dp(QrPinLayout.FLOOR_QR))
                inner.addView(
                    ImageView(context).apply {
                        // 和普通无线页一样按「尺寸+内容」缓存：中转端状态每次刷新都会重画，不要每次重算二维码。
                        setImageBitmap(qrBitmap(qr, qrPx))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    },
                )
            }
            mirrorDetail?.takeIf { it.isNotBlank() }?.let { inner.addView(line(it, Palette.Text2)) }
            mirrorNotice?.takeIf { it.isNotBlank() }?.let { inner.addView(line(it, Palette.Warn)) }
            inner.addView(spacerV(if (compactPage) 12f else 16f))
            if (phaseOrdinal > 0) {
                // 连接中：隐藏「快速连接 / 无线连接」，避免重复点击；只留停止。
                inner.addView(buttonRow(listOf(pillButton(context, "停止", primary = false, enabled = true, onClick = onStop))))
            } else if (canControl) {
                inner.addView(
                    buttonRow(
                        listOf(
                            pillButton(context, "快速连接", primary = true, onClick = onQuick),
                            pillButton(context, "无线连接", primary = false, onClick = onWireless),
                        ),
                    ),
                )
            } else {
                inner.addView(line("在设置里填中转设备 IP 且与其同网段，这里就能镜像中转端的连接入口", Palette.Muted))
            }
        }
        root.addView(
            cardBox(context, inner, centerVertically = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
                bottomMargin = context.dp(if (compact) 8f else 12f)
            },
        )
        root.addView(
            footer(modeSummary(context, WirelessPreferences(context))),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(if (compact) 8f else 14f)
            },
        )
    }

    /** 页脚：左边当前模式，右边版本。 */
    private fun footer(mode: String): View {
        val row = context.row().apply {
            gravity = Gravity.BOTTOM
        }
        row.addView(
            context.textView(
                context.getString(R.string.home_mode, mode),
                sizeSp = UiType.footer(compactPage),
                color = Palette.Muted,
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            context.textView(
                context.getString(R.string.home_version, BuildConfig.VERSION_NAME),
                sizeSp = UiType.footer(compactPage),
                color = Palette.Muted,
            ),
        )
        return row
    }

    // ---------- 小工具 ----------

    private fun spacerV(heightDp: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, context.dp(heightDp))
    }

    private fun spacerH(widthDp: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(context.dp(widthDp), 1)
    }

    /** 一排按钮，居中，按钮之间 12dp。按钮自己要满宽时（窄屏上竖着排的两个按钮）尊重它自己的宽度。 */
    private fun buttonRow(buttons: List<View>): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            buttons.forEachIndexed { index, view ->
                val wantFill = (view.layoutParams as? LinearLayout.LayoutParams)?.width == ViewGroup.LayoutParams.MATCH_PARENT
                addView(
                    view,
                    LinearLayout.LayoutParams(
                        if (wantFill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { if (index > 0) leftMargin = context.dp(12f) },
                )
            }
        }

    /** 卡片里的一两句正文。 */
    private fun bodyText(text: String, color: Int): View =
        context.textView(text, sizeSp = UiType.cardText(compactPage), color = color).apply {
            gravity = if (centeredText) Gravity.CENTER else Gravity.START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    /** 卡片里的一行小字（说明、提醒）。 */
    private fun line(text: String, color: Int): View =
        context.textView(text, sizeSp = UiType.hint, color = color).apply {
            gravity = if (centeredText) Gravity.CENTER else Gravity.START
            setPadding(0, context.dp(8f), 0, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    private companion object {
        /** 两种连法并排要的最小内容宽（dp）。 */
        const val WAY_TILE_MIN = 520f

        /** 只有一种连法时的最大宽（dp）。 */
        const val WAY_TILE_MAX = 380f

        /** 两种连法并排时两张卡片之间的间距（dp）。首页那排按钮用同一个数，才对得上卡片。 */
        const val TILE_GAP_DP = 20f
    }
}

/** 当前模式一句话：「无线 + 有线」或「只用数据线」，后面接自动连接手机的模式。首页页脚和设置页底部共用。 */
internal fun modeSummary(context: Context, prefs: WirelessPreferences): String {
    if (prefs.wiredOnly) return context.getString(R.string.home_mode_wired_only)
    val parts = mutableListOf(context.getString(R.string.home_mode_both))
    when (prefs.autoConnectMode) {
        AutoConnectMode.CLIENT -> parts += context.getString(R.string.home_mode_auto_client)
        AutoConnectMode.OFF -> Unit
    }
    return parts.joinToString(" · ")
}
