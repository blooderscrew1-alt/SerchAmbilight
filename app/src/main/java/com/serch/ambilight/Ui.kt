package com.serch.ambilight

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

object Palette {
    val BG = 0xFF070B14.toInt()
    val CARD = 0xFF101827.toInt()
    val CARD2 = 0xFF162033.toInt()
    val STROKE = 0xFF243247.toInt()
    val TEXT = 0xFFE8EEF9.toInt()
    val MUTED = 0xFF8FA3BF.toInt()
    val DIM = 0xFF667C99.toInt()
    val ACCENT = 0xFF38BDF8.toInt()
    val ACCENT2 = 0xFF8B5CF6.toInt()
    val GREEN = 0xFF34D399.toInt()
    val RED = 0xFFF87171.toInt()
    val GOLD = 0xFFFBBF24.toInt()
    val INK = 0xFF04121A.toInt()
}

fun Context.dp(value: Float): Int =
    (value * resources.displayMetrics.density + 0.5f).toInt()

fun Context.dp(value: Int): Int = dp(value.toFloat())

fun rounded(color: Int, radius: Int, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radius.toFloat()
        if (strokeWidth > 0 && stroke != 0) setStroke(strokeWidth, stroke)
    }
}

fun focusBackground(
    normal: Int,
    focused: Int,
    radius: Int,
    stroke: Int = Palette.STROKE,
    focusStroke: Int = Palette.ACCENT,
    focusWidth: Int = 2
): StateListDrawable {
    return StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_focused),
            rounded(focused, radius, focusStroke, focusWidth)
        )
        addState(intArrayOf(), rounded(normal, radius, stroke, 1))
    }
}

fun Context.labelText(
    value: String,
    size: Float = 14f,
    color: Int = Palette.TEXT,
    bold: Boolean = false
): TextView {
    return TextView(this).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
    }
}

fun Context.sectionTitle(value: String): TextView {
    return labelText(value.uppercase(), 11f, Palette.MUTED, true).apply {
        letterSpacing = 0.12f
        setPadding(0, dp(4), 0, dp(6))
    }
}

fun Context.card(padding: Int = 16, radius: Int = 18): LinearLayout {
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Palette.CARD, dp(radius), Palette.STROKE, dp(1))
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }
}

fun Context.primaryButton(text: String, onClick: () -> Unit): TextView =
    styledButton(text, true, onClick)

fun Context.ghostButton(text: String, onClick: () -> Unit): TextView =
    styledButton(text, false, onClick)

private fun Context.styledButton(text: String, primary: Boolean, onClick: () -> Unit): TextView {
    val tv = labelText(text, 14f, if (primary) Palette.INK else Palette.TEXT, true)
    tv.gravity = Gravity.CENTER
    tv.isFocusable = true
    tv.isClickable = true
    tv.setPadding(dp(18), dp(12), dp(18), dp(12))
    tv.background = if (primary) {
        focusBackground(Palette.ACCENT, 0xFF7DD3FC.toInt(), dp(14), 0, Color.WHITE, dp(2))
    } else {
        focusBackground(Palette.CARD2, 0xFF1E3A5F.toInt(), dp(14), Palette.STROKE, Palette.ACCENT, dp(2))
    }
    tv.setOnClickListener { onClick() }
    tv.setOnFocusChangeListener { view, focused ->
        view.animate()
            .scaleX(if (focused) 1.04f else 1f)
            .scaleY(if (focused) 1.04f else 1f)
            .setDuration(110)
            .start()
    }
    return tv
}

fun Context.tabButton(text: String, active: Boolean, onClick: () -> Unit): TextView {
    val tv = labelText(text, 14f, if (active) Palette.INK else Palette.MUTED, true)
    tv.gravity = Gravity.CENTER
    tv.isFocusable = true
    tv.isClickable = true
    tv.setPadding(dp(20), dp(11), dp(20), dp(11))
    tv.background = if (active) {
        rounded(Palette.ACCENT, dp(12), 0, 0)
    } else {
        focusBackground(Palette.CARD, 0xFF1B2B42.toInt(), dp(12), Palette.STROKE, Palette.ACCENT, dp(2))
    }
    tv.setOnClickListener { onClick() }
    return tv
}

fun Context.effectCard(
    name: String,
    subtitle: String,
    active: Boolean,
    accent: Int,
    onClick: () -> Unit
): LinearLayout {
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = true
        isClickable = true
        setPadding(dp(13), dp(11), dp(13), dp(11))
        background = if (active) {
            focusBackground(
                0xFF122A3E.toInt(), 0xFF173B56.toInt(), dp(14),
                accent, Color.WHITE, dp(2)
            )
        } else {
            focusBackground(Palette.CARD2, 0xFF1B2B42.toInt(), dp(14), Palette.STROKE, accent, dp(2))
        }
        setOnClickListener { onClick() }
        setOnFocusChangeListener { view, focused ->
            view.animate()
                .scaleX(if (focused) 1.05f else 1f)
                .scaleY(if (focused) 1.05f else 1f)
                .setDuration(110)
                .start()
        }
    }
    val title = labelText(name, 14f, if (active) Palette.TEXT else 0xFFC7D5EA.toInt(), true)
    val sub = labelText(subtitle, 10f, Palette.DIM, false).apply {
        setPadding(0, dp(3), 0, 0)
    }
    root.addView(title)
    root.addView(sub)
    return root
}

class SliderRow(
    val root: LinearLayout,
    val bar: SeekBar,
    val valueText: TextView,
    private val min: Int,
    private val step: Int
) {
    val value: Int
        get() = min + bar.progress * step
}

fun Context.sliderRow(
    label: String,
    min: Int,
    max: Int,
    value: Int,
    step: Int = 1,
    suffix: String = "",
    onChange: (Int) -> Unit
): SliderRow {
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val head = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val title = labelText(label, 12f, Palette.MUTED, true)
    val valueText = labelText(display(value, suffix), 12f, Palette.ACCENT, true)
    head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

    val bar = SeekBar(this).apply {
        this.max = ((max - min) / step).coerceAtLeast(1)
        progress = ((value - min) / step).coerceIn(0, this.max)
        isFocusable = true
        isFocusableInTouchMode = false
        // Incremento fino (1 paso) para control exacto con mando/teclado.
        keyProgressIncrement = 1
        setPadding(0, dp(4), 0, 0)
        progressTintList = ColorStateList.valueOf(Palette.ACCENT)
        thumbTintList = ColorStateList.valueOf(Palette.ACCENT)
    }

    fun setValue(v: Int) {
        val clamped = v.coerceIn(min, max)
        val p = ((clamped - min) / step).coerceIn(0, bar.max)
        if (bar.progress != p) bar.progress = p else {
            valueText.text = display(clamped, suffix)
            onChange(clamped)
        }
    }

    fun stepButton(symbol: String, delta: Int): TextView {
        val b = labelText(symbol, 16f, Palette.TEXT, true)
        b.gravity = Gravity.CENTER
        b.isFocusable = true
        b.isClickable = true
        b.minWidth = dp(30)
        b.setPadding(dp(10), dp(2), dp(10), dp(2))
        b.background = focusBackground(Palette.CARD2, 0xFF1E3A5F.toInt(), dp(8), Palette.STROKE, Palette.ACCENT, dp(2))
        b.setOnClickListener { setValue(min + bar.progress * step + delta) }
        b.setOnFocusChangeListener { view, focused ->
            view.animate().scaleX(if (focused) 1.08f else 1f).scaleY(if (focused) 1.08f else 1f).setDuration(100).start()
        }
        return b
    }

    val minus = stepButton("−", -step)
    val plus = stepButton("+", step)
    head.addView(minus)
    valueText.gravity = Gravity.CENTER
    valueText.minWidth = dp(42)
    head.addView(valueText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        marginStart = dp(4); marginEnd = dp(4)
    })
    head.addView(plus)

    bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            val v = min + progress * step
            valueText.text = display(v, suffix)
            onChange(v)
        }

        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    })

    root.addView(head)
    root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    return SliderRow(root, bar, valueText, min, step)
}

class ToggleRow(val root: LinearLayout, val valueText: TextView) {
    var checked: Boolean = false
        internal set

    fun set(value: Boolean, notify: Boolean = false, onChange: ((Boolean) -> Unit)? = null) {
        checked = value
        valueText.text = if (value) "ON" else "OFF"
        valueText.setTextColor(if (value) Palette.GREEN else Palette.DIM)
        root.background = if (value) {
            focusBackground(0xFF0F2A24.toInt(), 0xFF143A31.toInt(), root.context.dp(14), Palette.GREEN, Palette.GREEN, root.context.dp(2))
        } else {
            focusBackground(Palette.CARD2, 0xFF1B2B42.toInt(), root.context.dp(14), Palette.STROKE, Palette.ACCENT, root.context.dp(2))
        }
        if (notify) onChange?.invoke(value)
    }
}

fun Context.toggleRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
): ToggleRow {
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isClickable = true
        setPadding(dp(14), dp(12), dp(14), dp(12))
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }
    val title = labelText(label, 13f, Palette.TEXT, false)
    val value = labelText("", 12f, Palette.GREEN, true)
    root.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    root.addView(value)
    val row = ToggleRow(root, value)
    row.set(checked)
    root.setOnClickListener {
        row.set(!row.checked, notify = true, onChange = onChange)
    }
    return row
}

fun Context.inputRow(
    label: String,
    value: String,
    hint: String,
    numeric: Boolean = false,
    onDone: (String) -> Unit
): LinearLayout {
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(labelText(label, 12f, Palette.MUTED, true))
    val edit = EditText(this).apply {
        setText(value)
        this.hint = hint
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.DIM)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isSingleLine = true
        isFocusable = true
        isFocusableInTouchMode = true
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = focusBackground(Palette.CARD2, 0xFF1B2B42.toInt(), dp(12), Palette.STROKE, Palette.ACCENT, dp(2))
        inputType = if (numeric) {
            InputType.TYPE_CLASS_NUMBER
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        setOnFocusChangeListener { _, focused ->
            if (!focused) onDone(text.toString())
        }
    }
    root.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(6)
    })
    return root
}

fun Context.divider(): View {
    return View(this).apply {
        setBackgroundColor(Palette.STROKE)
    }.also {
        it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        }
    }
}

fun Context.spacer(height: Int): View {
    return View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(height))
    }
}

fun Context.badge(text: String, color: Int): TextView {
    val tv = labelText(text, 11f, color, true)
    tv.gravity = Gravity.CENTER
    tv.setPadding(dp(10), dp(5), dp(10), dp(5))
    tv.background = rounded((color and 0x00FFFFFF) or 0x22000000, dp(999), color, dp(1))
    return tv
}

fun Context.scrollColumn(): Pair<ScrollView, LinearLayout> {
    val scroll = ScrollView(this).apply {
        isFillViewport = true
        clipToPadding = false
        setPadding(dp(22), dp(6), dp(22), dp(26))
        isVerticalScrollBarEnabled = false
    }
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    scroll.addView(column, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    return scroll to column
}

fun LinearLayout.addCard(view: View, top: Int = 10) {
    addView(view, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = context.dp(top) })
}

private fun display(value: Int, suffix: String): String =
    if (suffix.isEmpty()) value.toString() else "$value$suffix"
