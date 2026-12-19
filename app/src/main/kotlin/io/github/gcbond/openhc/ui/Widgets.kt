package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

// 界面的配色、字号和公共控件。
//
// android4-support 分支：原来是 Compose 的 Material3 主题 + 一堆自定义 composable，现在全部换成
// 系统 View + 手写 drawable。不依赖任何 UI 库，minSdk 16 就能跑。
// 配色、尺寸、字号和 main 分支对齐（深色 / 浅色两套，顶上太阳 / 月亮切换），只是换成普通 View。

/**
 * 配色。深色、浅色两套，[dark] 由 [MainActivity][io.github.gcbond.openhc.MainActivity] 按设置写入，
 * 顶上太阳 / 月亮切换后重画整页。色值和 main 分支的 Palette 一致。
 *
 * 注意：这些是 `get()` 属性，读的时候才取当前值 —— 页面重建时才读，所以切主题后重画就能换过来。
 */
internal object Palette {
    /** 当前是不是深色。 */
    @Volatile
    var dark: Boolean = true

    private fun pick(darkColor: Int, lightColor: Int): Int = if (dark) darkColor else lightColor

    /** 页面底色。 */
    val Background: Int get() = pick(0xFF0D1117.toInt(), 0xFFF2F4F7.toInt())

    /** 卡片、分组框。 */
    val Card: Int get() = pick(0xFF161B22.toInt(), 0xFFFFFFFF.toInt())

    /** 卡片描边：浅色时白卡片放在浅灰底上要一圈细线，深色时不画。 */
    val CardBorder: Int get() = pick(0x00000000, 0xFFE3E7ED.toInt())

    val Text: Int get() = pick(0xFFF0F3F7.toInt(), 0xFF0F172A.toInt())

    /** 比正文淡一档、仍要读的文字（卡片里的一句话说明）。 */
    val Text2: Int get() = pick(0xFFC9D1DC.toInt(), 0xFF334155.toInt())

    /** 次要文字：说明、页脚。 */
    val Muted: Int get() = pick(0xFFA0A9B8.toInt(), 0xFF556070.toInt())

    /** 小标题、图标。 */
    val Accent: Int get() = pick(0xFF7FB0FF.toInt(), 0xFF1D4ED8.toInt())

    /** 图标底下的浅色方块。 */
    val Tint: Int get() = pick(0x292563EB, 0x1A2563EB)

    /** 要用户注意的：缺东西、出错、需要重开才生效。 */
    val Warn: Int get() = pick(0xFFF4B740.toInt(), 0xFF9A6200.toInt())
    val WarnBackground: Int get() = pick(0x1AF4B740, 0xFFFFF6E0.toInt())
    val WarnBorder: Int get() = pick(0x59F4B740, 0xFFF2C76B.toInt())

    /** 好的状态（开着、已连上）的小圆点。 */
    val Positive: Int get() = pick(0xFF3DD68C.toInt(), 0xFF16A34A.toInt())

    /** 主按钮、开关打开、选项选中。上面的字用 [OnAccent]。 */
    val On: Int get() = 0xFF2563EB.toInt()
    val OnAccent: Int get() = Color.WHITE
    val SwitchOff: Int get() = pick(0xFF3A4352.toInt(), 0xFFCBD2DC.toInt())

    /** 次要按钮（「设置」「返回」「停止」、行内小按钮）的底色和字色。 */
    val Button: Int get() = pick(0xFF262E3B.toInt(), 0xFFE8ECF1.toInt())
    val ButtonText: Int get() = pick(0xFFF0F3F7.toInt(), 0xFF0F172A.toInt())

    /** 分段选择、声道一排的底槽。 */
    val SegmentBackground: Int get() = pick(0xFF0D1117.toInt(), 0xFFEEF1F5.toInt())
    val Divider: Int get() = pick(0xFF232A35.toInt(), 0xFFE8ECF1.toInt())

    /** 连接码方框。 */
    val PinBox: Int get() = pick(0xFF262E3B.toInt(), 0xFFE8ECF1.toInt())
    val PinText: Int get() = pick(0xFFF0F3F7.toInt(), 0xFF0F172A.toInt())

    /** 弹出框的底色。 */
    val Raised: Int get() = pick(0xFF1E2530.toInt(), 0xFFFFFFFF.toInt())

    /** 设置页左边目录里选中的那一项。 */
    val NavSelected: Int get() = pick(0xFF1E2530.toInt(), 0xFFDCE7FD.toInt())
    val NavSelectedText: Int get() = pick(0xFFFFFFFF.toInt(), 0xFF1E3A8A.toInt())

    /** 太阳、月亮选中时的颜色。 */
    val Sun: Int get() = 0xFFD97706.toInt()
    val Moon: Int get() = 0xFFFFD27A.toInt()
}

/** 公共尺寸（dp 转 px 用 [dp]）。 */
internal object Dimens {
    /** 页面左右留白（宽屏）。 */
    const val PageSide = 32f

    /** 页面左右留白（窄屏）。 */
    const val PageSideNarrow = 16f

    /** 视口宽度到这个值算宽屏。 */
    const val WIDE_PAGE_MIN = 600f

    /** 高度低于这个值算「矮屏」（横屏车机常见）。 */
    const val CompactHeight = 560f

    const val CardRadius = 20f
    const val CardPadding = 24f
    const val CardPaddingCompact = 16f
}

/**
 * 各处字号（sp）。和 main 分支的 UiType 一致：只定字号、粗细，颜色由调用处给。
 * 参数 [compact] 是「矮屏」，收一档。
 */
internal object UiType {
    fun title(compact: Boolean) = if (compact) 20f else 24f
    const val topButton = 17f
    fun pill(compact: Boolean) = if (compact) 17f else 19f
    fun action(compact: Boolean) = if (compact) 14f else 15f

    // 首页卡片
    fun cardTitle(compact: Boolean) = if (compact) 22f else 26f
    fun cardText(compact: Boolean) = if (compact) 15f else 17f
    fun cardHeader(compact: Boolean) = if (compact) 13f else 15f
    const val status = 19f
    const val hint = 14f
    fun message(compact: Boolean) = if (compact) 17f else 20f
    fun footer(compact: Boolean) = if (compact) 12f else 13f

    // 设置页
    fun groupTitle(compact: Boolean) = if (compact) 13f else 14f
    fun nav(compact: Boolean) = if (compact) 15f else 17f
    fun rowTitle(compact: Boolean) = if (compact) 16f else 18f
    fun rowSummary(compact: Boolean) = if (compact) 13f else 14f
    fun rowDesc(compact: Boolean) = if (compact) 13f else 14f
    fun rowNote(compact: Boolean) = if (compact) 13f else 14f
    fun option(compact: Boolean) = if (compact) 14f else 16f
    fun value(compact: Boolean) = if (compact) 14f else 15f
    fun chevron(compact: Boolean) = if (compact) 18f else 20f
}

internal fun Context.dp(value: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()

internal fun Context.sp(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

/** 当前页面是不是矮屏（横屏车机常见）。页面重建时由根布局按实际高度算好写进来。 */
internal var compactPage: Boolean = false

/** 圆角实心背景。 */
internal fun Context.roundedBackground(
    color: Int,
    radiusDp: Float,
    strokeColor: Int? = null,
    strokeDp: Float = 1f,
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dp(radiusDp).toFloat()
    setColor(color)
    if (strokeColor != null && Color.alpha(strokeColor) != 0) setStroke(dp(strokeDp), strokeColor)
}

/** 造一个统一风格的文字控件。 */
internal fun Context.textView(
    text: CharSequence,
    sizeSp: Float = 15f,
    color: Int = Palette.Text,
    bold: Boolean = false,
): TextView = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    if (bold) setTypeface(typeface, Typeface.BOLD)
    includeFontPadding = false
}

/** 纵向排布。 */
internal fun Context.column(): LinearLayout =
    LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

/** 横向排布。 */
internal fun Context.row(): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

/** 页面标题（首页的应用名、设置页的「设置」）：单行，矮屏收一档。 */
internal fun pageTitle(context: Context, text: String): TextView =
    context.textView(text, sizeSp = UiType.title(compactPage), color = Palette.Text, bold = true).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

/**
 * 顶栏按钮（「设置」「返回」）：图标加字的圆角按钮。
 * [glyph] 为空时只写字（老样式，日志弹框等处还在用）。
 */
internal fun topBarButton(
    context: Context,
    text: String,
    glyph: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): LinearLayout {
    val row = context.row().apply {
        background = context.roundedBackground(Palette.Button, 14f)
        val padV = context.dp(if (compactPage) 10f else 13f)
        setPadding(context.dp(if (glyph != null) 14f else 18f), padV, context.dp(18f), padV)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        if (onLongClick != null) {
            isLongClickable = true
            setOnLongClickListener { onLongClick(); true }
        }
    }
    if (glyph != null) {
        row.addView(
            IconView(context, glyph, Palette.ButtonText, context.dp(22f)),
            LinearLayout.LayoutParams(context.dp(22f), context.dp(22f)).apply { rightMargin = context.dp(8f) },
        )
    }
    row.addView(context.textView(text, sizeSp = UiType.topButton, color = Palette.ButtonText).apply { maxLines = 1 })
    return row
}

/** 首页左上角的应用标记：蓝底圆角方块里「HC」。 */
internal fun appMark(context: Context): TextView {
    val side = if (compactPage) 36 else 42
    return context.textView("HC", sizeSp = if (compactPage) 14f else 16f, color = Palette.OnAccent, bold = true).apply {
        gravity = Gravity.CENTER
        background = context.roundedBackground(Palette.On, 12f)
        layoutParams = LinearLayout.LayoutParams(context.dp(side.toFloat()), context.dp(side.toFloat()))
    }
}

/**
 * 卡片容器：圆角底 + 描边 + 内边距。
 * [centerVertically] 时内容在卡片里上下居中（首页撑满一屏时用，和 main 的 Hero 一样）。
 */
internal fun cardBox(context: Context, content: LinearLayout, centerVertically: Boolean = false): LinearLayout {
    val pad = if (compactPage) Dimens.CardPaddingCompact else Dimens.CardPadding
    return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        if (centerVertically) gravity = Gravity.CENTER_VERTICAL
        background = context.roundedBackground(Palette.Card, Dimens.CardRadius, Palette.CardBorder)
        setPadding(context.dp(pad), context.dp(pad), context.dp(pad), context.dp(pad))
        addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}

/** 卡片左上角的图标：浅蓝方块里一个线条图标。 */
internal fun iconTile(context: Context, glyph: String, large: Boolean = false): LinearLayout {
    val tile = when {
        large && !compactPage -> 72
        large || !compactPage -> 56
        else -> 44
    }
    val radius = if (large) 20f else 16f
    return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = context.roundedBackground(Palette.Tint, radius)
        val inner = (tile * 0.54f).toInt()
        addView(
            IconView(context, glyph, Palette.Accent, context.dp(inner.toFloat())),
            LinearLayout.LayoutParams(context.dp(inner.toFloat()), context.dp(inner.toFloat())),
        )
        layoutParams = LinearLayout.LayoutParams(context.dp(tile.toFloat()), context.dp(tile.toFloat()))
    }
}

/**
 * 大按钮：连接相关的主要操作（开始、回到投屏画面）蓝底白字，次要的（停止）灰底。
 * [wide] 时更宽（首页空闲的「开始连接」用）。
 */
internal fun pillButton(
    context: Context,
    text: String,
    primary: Boolean = true,
    enabled: Boolean = true,
    wide: Boolean = false,
    onClick: () -> Unit,
): TextView = context.textView(text, sizeSp = UiType.pill(compactPage), color = if (primary) Palette.OnAccent else Palette.ButtonText, bold = true).apply {
    gravity = Gravity.CENTER
    val padH = if (wide) context.dp(28f) else context.dp(24f)
    setPadding(padH, context.dp(if (compactPage) 10f else 13f), padH, context.dp(if (compactPage) 10f else 13f))
    background = context.roundedBackground(if (primary) Palette.On else Palette.Button, 16f)
    minWidth = context.dp(if (wide) (if (compactPage) 240f else 320f) else (if (compactPage) 140f else 180f))
    // 车机屏多是 1024x600 的电阻/电容屏，手指按不准：按钮至少 48dp 高（安卓的推荐触控高度）。
    minHeight = context.dp(48f)
    alpha = if (enabled) 1f else 0.4f
    isEnabled = enabled
    isClickable = enabled
    isFocusable = enabled
    setOnClickListener { if (enabled) onClick() }
}

/** 小号操作按钮（设置行右侧、弹框里：保存、清除、试听、知道了等）。 */
internal fun actionButton(
    context: Context,
    text: String,
    kind: ActionKind = ActionKind.NORMAL,
    enabled: Boolean = true,
    onClick: () -> Unit,
): TextView {
    val bg = when (kind) {
        ActionKind.NORMAL -> Palette.Button
        ActionKind.PRIMARY -> Palette.On
        ActionKind.DANGER -> Palette.Warn
    }
    val foreground = when (kind) {
        ActionKind.NORMAL -> Palette.ButtonText
        ActionKind.PRIMARY -> Palette.OnAccent
        ActionKind.DANGER -> Palette.Background
    }
    return context.textView(text, sizeSp = UiType.action(compactPage), color = foreground).apply {
        gravity = Gravity.CENTER
        setPadding(context.dp(18f), context.dp(10f), context.dp(18f), context.dp(10f))
        background = context.roundedBackground(bg, 12f)
        // 同 pillButton：设置行右侧的小按钮也至少 48dp 高，老车机屏上好按。
        minHeight = context.dp(48f)
        alpha = if (enabled) 1f else 0.4f
        isEnabled = enabled
        isClickable = enabled
        isFocusable = enabled
        setOnClickListener { if (enabled) onClick() }
    }
}

/** 行内小按钮的种类。 */
internal enum class ActionKind { NORMAL, PRIMARY, DANGER }

/** 小标题（分组名、卡片名）。 */
internal fun cardHeading(context: Context, text: String): TextView =
    context.textView(text, sizeSp = UiType.cardHeader(compactPage), color = Palette.Muted, bold = true)

/**
 * 分组框：组名 + 一组行，行之间画细线（第一条不画）。
 * [showTitle] 为假时不写组名（设置页左边有目录时，目录已经写了分类名）。
 */
internal fun settingsGroup(
    context: Context,
    title: String,
    rows: List<View>,
    showTitle: Boolean = true,
): LinearLayout {
    val inner = context.column()
    if (showTitle && title.isNotEmpty()) {
        inner.addView(cardHeading(context, title).apply {
            setPadding(context.dp(4f), 0, 0, context.dp(if (compactPage) 6f else 8f))
        })
    }
    val body = context.column().apply {
        background = context.roundedBackground(Palette.Card, Dimens.CardRadius, Palette.CardBorder)
    }
    rows.forEachIndexed { index, row ->
        if (index > 0) body.addView(divider(context))
        body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    inner.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    return inner
}

/** 大选项卡片里的一个选项：名称、一句话说明。 */
internal class CardOption(val title: String, val text: String, val tag: String? = null)

/** 选项卡片并排的最小内容宽（和 main 的 CARD_CHOICE_ACROSS_MIN 一致）。 */
private const val CARD_CHOICE_ACROSS_MIN = 520f

/**
 * 组里的一行大选项（和 main 的 CardChoiceRow 对应）：名称、一句话，下面几张并排的选项卡片，
 * 每张写名称和适合什么情况。内容不够宽时卡片竖着排。
 *
 * 选中的选项有自己的设置时（[detail] 对它返回内容），卡片下面接一块和选中卡片同色的面板，
 * 表明这些设置属于它。[detail] 在每次重建时按选中项重新取。
 */
internal fun cardChoiceRow(
    context: Context,
    title: String,
    options: List<CardOption>,
    selected: Int,
    description: String?,
    detail: ((Int) -> View?)? = null,
    onSelect: (Int) -> Unit,
): View {
    val inner = context.column()
    inner.addView(context.textView(title, sizeSp = UiType.rowTitle(compactPage), color = Palette.Text))
    if (description != null) {
        inner.addView(
            context.textView(description, sizeSp = UiType.rowSummary(compactPage), color = Palette.Muted).apply {
                setPadding(0, context.dp(3f), 0, 0)
            },
        )
    }

    val cards = options.mapIndexed { index, option ->
        optionCard(context, option, index == selected) { if (index != selected) onSelect(index) }
    }
    val widthDp = context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density
    val across = widthDp >= CARD_CHOICE_ACROSS_MIN
    val holder = if (across) {
        context.row().apply {
            cards.forEachIndexed { index, card ->
                addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) leftMargin = context.dp(12f)
                })
            }
        }
    } else {
        context.column().apply {
            cards.forEachIndexed { index, card ->
                addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = context.dp(8f)
                })
            }
        }
    }
    inner.addView(holder, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = context.dp(if (compactPage) 8f else 12f) })

    detail?.invoke(selected)?.let { panel ->
        inner.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = context.roundedBackground(Palette.Tint, 14f)
                setPadding(0, 0, 0, 0)
                addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6f)
            },
        )
    }
    // 行内边距和 settingsRow 一致：自绘的行（分段选择、地址、声道等）文字左边界才对得上。
    return inner.apply { rowPadding(context) }
}

/** 一张选项卡片：名称 +（可选）小标签 + 一句话；选中的用主色描边、浅蓝底。 */
private fun optionCard(context: Context, option: CardOption, selected: Boolean, onClick: () -> Unit): LinearLayout =
    LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = if (selected) {
            context.roundedBackground(Palette.Tint, 14f, Palette.On, 2f)
        } else {
            context.roundedBackground(0x00000000, 14f, Palette.SwitchOff, 2f)
        }
        setPadding(
            context.dp(14f),
            context.dp(if (compactPage) 10f else 14f),
            context.dp(14f),
            context.dp(if (compactPage) 10f else 14f),
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }

        val head = context.row()
        head.addView(
            context.textView(option.title, sizeSp = UiType.rowTitle(compactPage), color = Palette.Text, bold = selected),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (option.tag != null) {
            head.addView(
                context.textView(option.tag, sizeSp = UiType.footer(compactPage), color = Palette.Text2).apply {
                    gravity = Gravity.CENTER
                    background = context.roundedBackground(Palette.Button, 8f)
                    setPadding(context.dp(8f), context.dp(2f), context.dp(8f), context.dp(2f))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = context.dp(8f)
                },
            )
        }
        addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            context.textView(option.text, sizeSp = UiType.rowSummary(compactPage), color = Palette.Muted).apply {
                setPadding(0, context.dp(4f), 0, 0)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }

/** 选项面板里的一行说明：[warn] 时琥珀色；否则普通说明色。 */
internal fun detailNote(context: Context, text: String, warn: Boolean = false): TextView =
    context.textView(text, sizeSp = UiType.rowNote(compactPage), color = if (warn) Palette.Warn else Palette.Muted).apply {
        setPadding(context.dp(14f), context.dp(10f), context.dp(14f), context.dp(10f))
    }

/** 分组里行与行之间的细线（左侧缩进，和 main 一样）。 */
internal fun divider(context: Context): View = View(context).apply {
    setBackgroundColor(Palette.Divider)
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, context.dp(1f) / 2)).apply {
        leftMargin = context.dp(16f)
    }
}

/** 行内容的左右上下内边距（和 main 的 rowPadding 一致）。 */
internal fun View.rowPadding(context: Context) {
    val v = context.dp(if (compactPage) 12f else 16f)
    setPadding(v, v, v, v)
}

/** 分组里的一行：标题 + 一句话 + 说明 + 提示，右侧控件。整行可点。 */
internal fun settingsRow(
    context: Context,
    title: String,
    description: String? = null,
    trailing: View? = null,
    summary: String? = null,
    note: String? = null,
    noteWarn: Boolean = true,
    onClick: (() -> Unit)? = null,
): LinearLayout {
    val left = context.column()
    left.addView(context.textView(title, sizeSp = UiType.rowTitle(compactPage), color = Palette.Text))
    if (summary != null) {
        left.addView(
            context.textView(summary, sizeSp = UiType.rowSummary(compactPage), color = Palette.Muted).apply {
                setPadding(0, context.dp(3f), 0, 0)
            },
        )
    }
    if (description != null) {
        left.addView(
            context.textView(description, sizeSp = UiType.rowDesc(compactPage), color = Palette.Text2).apply {
                setPadding(0, context.dp(4f), 0, 0)
            },
        )
    }
    if (note != null) {
        left.addView(
            context.textView(note, sizeSp = UiType.rowNote(compactPage), color = if (noteWarn) Palette.Warn else Palette.Muted, bold = noteWarn).apply {
                setPadding(0, context.dp(4f), 0, 0)
            },
        )
    }
    return context.row().apply {
        addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing != null) {
            addView(trailing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = context.dp(16f)
            })
        }
        rowPadding(context)
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }
}

/** 一行说明文字（次要色）。 */
internal fun rowDescription(context: Context, text: String, warn: Boolean = false): TextView =
    context.textView(text, sizeSp = UiType.hint, color = if (warn) Palette.Warn else Palette.Muted).apply {
        setPadding(0, context.dp(4f), 0, context.dp(4f))
    }

/**
 * 开关行。安卓 4.1 的 Switch 控件长得比较旧，这里用自绘的「胶囊开关」保持一致外观。
 */
internal fun switchRow(
    context: Context,
    title: String,
    description: String? = null,
    checked: Boolean,
    summary: String? = null,
    note: String? = null,
    noteWarn: Boolean = true,
    onChange: (Boolean) -> Unit,
): LinearLayout {
    val toggle = PillSwitchView(context).apply {
        isChecked = checked
        setOnCheckedChange { onChange(it) }
    }
    return settingsRow(context, title, description, toggle, summary = summary, note = note, noteWarn = noteWarn)
}

/**
 * 自绘胶囊开关：关是灰色空心，开是蓝色实心 + 白色圆点。
 * 用 [View] 手绘，避免老版本 Switch 的样式差异。
 */
internal class PillSwitchView(context: Context) : View(context) {
    var isChecked: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private var listener: ((Boolean) -> Unit)? = null

    /** 复用画笔和矩形：开关很常重画，别在 onDraw 里每次 new。 */
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val box = android.graphics.RectF()

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener {
            isChecked = !isChecked
            listener?.invoke(isChecked)
        }
    }

    fun setOnCheckedChange(l: (Boolean) -> Unit) {
        listener = l
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(context.dp(48f), context.dp(28f))
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        val r = h / 2f
        // 只有 RectF 版 drawRoundRect 是 API 1 就有的；float 版（和 Path.addRoundRect）要 API 21，
        // 安卓 4.1 上会 NoSuchMethodError。
        if (isChecked) {
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Palette.On
            box.set(0f, 0f, w, h)
            canvas.drawRoundRect(box, r, r, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(w - r, r, r - context.dp(3f), paint)
        } else {
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = context.dp(1.5f).toFloat()
            paint.color = Palette.SwitchOff
            val inset = paint.strokeWidth / 2f
            box.set(inset, inset, w - inset, h - inset)
            canvas.drawRoundRect(box, r, r, paint)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = Palette.SwitchOff
            canvas.drawCircle(r, r, r - context.dp(4f), paint)
        }
    }
}

/**
 * 分段选择（一排互斥选项）。
 *
 * 安卓 4.1 没有 Material 的 SegmentedButton，这里用一排 TextView 手写：
 * 选中的那个用主色底，其余透明。
 */
internal fun segmented(
    context: Context,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
): LinearLayout {
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = context.roundedBackground(Palette.SegmentBackground, 10f)
        setPadding(context.dp(3f), context.dp(3f), context.dp(3f), context.dp(3f))
    }
    options.forEachIndexed { index, label ->
        val cell = context.textView(
            label,
            sizeSp = UiType.option(compactPage),
            color = if (index == selected) Palette.OnAccent else Palette.Muted,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(context.dp(10f), context.dp(9f), context.dp(10f), context.dp(9f))
            if (index == selected) background = context.roundedBackground(Palette.On, 8f)
            isClickable = true
            isFocusable = true
            setOnClickListener { if (index != selected) onSelect(index) }
        }
        row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }
    return row
}

/** 连接码方框：一位一个框，字高约为方框的八成。 */
internal fun pinBoxes(context: Context, pin: String, boxDp: Float, gapDp: Float): LinearLayout {
    val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    pin.forEachIndexed { index, ch ->
        row.addView(context.textView(ch.toString(), sizeSp = boxDp * 0.8f, color = Palette.PinText).apply {
            gravity = Gravity.CENTER
            background = context.roundedBackground(Palette.PinBox, 12f)
        }, LinearLayout.LayoutParams(context.dp(boxDp), context.dp(boxDp)).apply {
            if (index > 0) leftMargin = context.dp(gapDp * 2f)
        })
    }
    return row
}

/** 整页纵向滚动容器。 */
internal fun scrollPage(context: Context, content: View): ScrollView =
    ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(Palette.Background)
        addView(content)
    }
