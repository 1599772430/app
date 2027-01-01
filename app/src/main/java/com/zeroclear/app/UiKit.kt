package com.zeroclear.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

object Zc {
    const val BG = 0xFF070B14.toInt()
    const val SURFACE = 0xFF0D1524.toInt()
    const val CARD = 0xFF111B2E.toInt()
    const val CARD_ALT = 0xFF172640.toInt()
    const val BORDER = 0xFF22324D.toInt()
    const val CYAN = 0xFF44D8FF.toInt()
    const val BLUE = 0xFF2F7BFF.toInt()
    const val NEG = 0xFFD02A78.toInt()
    const val NEG_DEEP = 0xFF9D1D5C.toInt()
    const val TEXT = 0xFFF3F7FF.toInt()
    const val MUTED = 0xFF8EA3C2.toInt()
    const val GREEN = 0xFF42E6A4.toInt()
    const val AMBER = 0xFFFFC857.toInt()
    const val DANGER = 0xFFFF607D.toInt()
}

fun Context.dp(value: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

fun Context.rounded(
    color: Int,
    radiusDp: Float = 14f,
    strokeColor: Int = Color.TRANSPARENT,
    strokeDp: Float = 0f
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dp(radiusDp.toInt()).toFloat()
    setColor(color)
    if (strokeDp > 0f) setStroke(dp(strokeDp.toInt()).coerceAtLeast(1), strokeColor)
}

fun Context.textView(
    text: String = "",
    sizeSp: Float = 14f,
    color: Int = Zc.TEXT,
    bold: Boolean = false
): TextView = TextView(this).apply {
    this.text = text
    textSize = sizeSp
    setTextColor(color)
    if (bold) setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
    includeFontPadding = false
}

fun Context.actionButton(
    label: String,
    primary: Boolean = false,
    danger: Boolean = false
): Button = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 15f
    gravity = Gravity.CENTER
    includeFontPadding = false
    minHeight = 0
    minimumHeight = 0
    stateListAnimator = null
    setPadding(dp(14), dp(12), dp(14), dp(12))
    if (primary) {
        background = rounded(Zc.CYAN, 14f)
        setTextColor(0xFF03111C.toInt())
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
    } else if (danger) {
        background = rounded(0xFF24121B.toInt(), 14f, Zc.DANGER, 1f)
        setTextColor(Zc.DANGER)
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
    } else {
        background = rounded(Zc.CARD_ALT, 14f, Zc.BORDER, 1f)
        setTextColor(Zc.TEXT)
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
    }
}

fun Context.card(paddingDp: Int = 16): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(paddingDp), dp(paddingDp), dp(paddingDp), dp(paddingDp))
    background = rounded(Zc.CARD, 18f, Zc.BORDER, 1f)
}

fun Context.editBox(hintText: String, lines: Int = 2): EditText = EditText(this).apply {
    hint = hintText
    textSize = 15f
    setTextColor(Zc.TEXT)
    setHintTextColor(0xFF667B9B.toInt())
    minLines = lines
    gravity = Gravity.TOP or Gravity.START
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
    imeOptions = EditorInfo.IME_ACTION_DONE
    isSingleLine = false
    setPadding(dp(12), dp(10), dp(12), dp(10))
    background = rounded(Zc.SURFACE, 12f, Zc.BORDER, 1f)
}

fun Context.valueChip(value: Int, large: Boolean = false): TextView = textView(
    signed(value),
    if (large) 27f else 14f,
    Color.WHITE,
    bold = true
).apply {
    gravity = Gravity.CENTER
    minWidth = if (large) dp(82) else dp(46)
    setPadding(if (large) dp(18) else dp(11), if (large) dp(10) else dp(6), if (large) dp(18) else dp(11), if (large) dp(10) else dp(6))
    background = rounded(if (value < 0) Zc.NEG else if (value > 0) Zc.BLUE else Zc.CARD_ALT, if (large) 16f else 10f)
    elevation = dp(2).toFloat()
}

fun Context.statusPill(label: String, color: Int, small: Boolean = true): TextView = textView(
    label,
    if (small) 11f else 13f,
    color,
    bold = true
).apply {
    setPadding(dp(10), dp(5), dp(10), dp(5))
    background = rounded((color and 0x00FFFFFF) or 0x22000000, 20f, (color and 0x00FFFFFF) or 0x66000000, 1f)
}

fun View.setMargins(left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
    val lp = layoutParams ?: return
    if (lp is ViewGroup.MarginLayoutParams) {
        lp.setMargins(left, top, right, bottom)
        layoutParams = lp
    }
}

fun View.space(top: Int = 0, bottom: Int = 0, left: Int = 0, right: Int = 0): View {
    val v = View(context)
    v.layoutParams = ViewGroup.LayoutParams(0, 0)
    return v.apply { setMargins(left, top, right, bottom) }
}

fun SectionTitle(context: Context, text: String): TextView = context.textView(text, 13f, Zc.MUTED, bold = true).apply {
    letterSpacing = 0.04f
}

fun LinearLayout.addRow(view: View, top: Int = 0, bottom: Int = 0) {
    val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    lp.topMargin = top
    lp.bottomMargin = bottom
    addView(view, lp)
}

fun LinearLayout.addWrapped(view: View, top: Int = 0, bottom: Int = 0) {
    val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    lp.topMargin = top
    lp.bottomMargin = bottom
    addView(view, lp)
}

/**
 * Minimal wrapping container. Used for numbered chips in cards and the overlay so no
 * external flexbox dependency is required.
 */
class FlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ViewGroup(context, attrs) {
    var horizontalSpacing: Int = context.dp(8)
    var verticalSpacing: Int = context.dp(8)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val available = (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        val childWidthSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        } else {
            MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
        }
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var x = 0
        var y = 0
        var lineHeight = 0
        var maxLineWidth = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            measureChild(child, childWidthSpec, childHeightSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > 0 && x + cw > available) {
                x = 0
                y += lineHeight + verticalSpacing
                lineHeight = 0
            }
            x += cw + horizontalSpacing
            lineHeight = maxOf(lineHeight, ch)
            maxLineWidth = maxOf(maxLineWidth, x - horizontalSpacing)
        }
        val contentHeight = if (childCount == 0) 0 else y + lineHeight
        val measuredWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            maxLineWidth + paddingLeft + paddingRight
        } else {
            widthSize
        }
        val measuredHeight = contentHeight + paddingTop + paddingBottom
        setMeasuredDimension(
            measuredWidth,
            resolveSize(measuredHeight, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = paddingLeft
        var y = paddingTop
        var lineHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > paddingLeft && x + cw > paddingLeft + available) {
                x = paddingLeft
                y += lineHeight + verticalSpacing
                lineHeight = 0
            }
            child.layout(x, y, x + cw, y + ch)
            x += cw + horizontalSpacing
            lineHeight = maxOf(lineHeight, ch)
        }
    }
}

fun Context.progressBarTint(color: Int = Zc.CYAN): ColorStateList =
    ColorStateList.valueOf(color)
