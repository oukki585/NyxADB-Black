package oukki.nyx.adb

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.TextView

// Палитра в стиле Android 4 (Holo): чёрный фон, голубой акцент, острые углы
const val BLUE = 0xFF33B5E5.toInt()
const val BLACK = 0xFF000000.toInt()
const val GRAY_DARK = 0xFF1A1A1A.toInt()
const val GRAY_LINE = 0xFF404040.toInt()
const val TEXT_DIM = 0xFF9A9A9A.toInt()

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun View.dp(value: Int): Int = context.dp(value)

/** Прямоугольник без скруглений с рамкой. */
fun rectShape(fill: Int, stroke: Int, strokeWidth: Int): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        setStroke(strokeWidth, stroke)
        cornerRadius = 0f
    }

/** Плоская кнопка Holo: тёмная, при нажатии заливается голубым. */
class HoloButton(context: Context, label: String) : TextView(context) {
    init {
        text = label.uppercase()
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 14f
        minHeight = dp(48)
        setPadding(dp(16), 0, dp(16), 0)
        isClickable = true
        isFocusable = true
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rectShape(BLUE, BLUE, dp(1)))
            addState(intArrayOf(android.R.attr.state_selected), rectShape(BLUE, BLUE, dp(1)))
            addState(intArrayOf(), rectShape(GRAY_DARK, GRAY_LINE, dp(1)))
        }
    }
}

/** Переключатель OFF | ON в стиле Holo. Сам не переключается: состояние задаёт код. */
class HoloToggle(context: Context, big: Boolean = false) : LinearLayout(context) {
    private val offCell = cell(context.getString(R.string.off), big)
    private val onCell = cell(context.getString(R.string.on), big)

    /** Вызывается с желаемым состоянием при нажатии. */
    var onToggle: ((Boolean) -> Unit)? = null

    var checked: Boolean = false
        set(value) {
            field = value
            refresh()
        }

    init {
        orientation = HORIZONTAL
        background = rectShape(BLACK, BLUE, dp(1))
        val w = dp(if (big) 84 else 56)
        val h = dp(if (big) 56 else 40)
        addView(offCell, LayoutParams(w, h))
        addView(onCell, LayoutParams(w, h))
        isClickable = true
        setOnClickListener { onToggle?.invoke(!checked) }
        refresh()
    }

    private fun cell(label: String, big: Boolean) = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = if (big) 16f else 13f
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun refresh() {
        onCell.setBackgroundColor(if (checked) BLUE else BLACK)
        onCell.setTextColor(if (checked) Color.BLACK else TEXT_DIM)
        offCell.setBackgroundColor(if (checked) BLACK else GRAY_LINE)
        offCell.setTextColor(if (checked) TEXT_DIM else Color.WHITE)
    }
}

/** Заголовок секции: голубой текст капсом и тонкая линия под ним. */
fun sectionHeader(context: Context, title: String): View {
    val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val label = TextView(context).apply {
        text = title.uppercase()
        setTextColor(BLUE)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(24), 0, dp(4))
    }
    val line = View(context).apply { setBackgroundColor(BLUE) }
    box.addView(label)
    box.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)))
    return box
}

/** Отступы под системные панели и клавиатуру (работает и при сквозном режиме Android 15+). */
fun View.applyInsetsAsPadding() {
    setOnApplyWindowInsetsListener { v, insets ->
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        } else {
            @Suppress("DEPRECATION")
            v.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom
            )
        }
        insets
    }
    requestApplyInsets()
}
