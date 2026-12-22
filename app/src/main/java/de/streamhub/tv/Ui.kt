package de.streamhub.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.FrameLayout
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

internal object Ui {
    const val BG = 0xFF0B1017.toInt()
    const val PANEL = 0xFF161E29.toInt()
    const val BLUE = 0xFF9CD9E8.toInt()
    const val TEXT = Color.WHITE
    const val MUTED = 0xFFA0ADBC.toInt()
    const val SOFT = 0xFFD4DDE4.toInt()
    const val BORDER = 0xFF2C3946.toInt()
    const val FOCUS = 0xFF9AF2D6.toInt()
    const val FOCUS_FILL = 0xFF21634F.toInt()

    /** High-contrast DPAD focus treatment shared by all StreamHUB screens. */
    fun focusCard(card: FrameLayout, radiusDp: Float = 15f, scale: Float = 1.055f,
        changed: ((Boolean) -> Unit)? = null) {
        card.isFocusable = true
        card.isClickable = true
        card.setOnFocusChangeListener { view, focused ->
            changed?.invoke(focused)
            card.foreground = if (focused) {
                bg(0x159AF2D6, radiusDp, FOCUS, card.context).apply {
                    setStroke(card.context.dp(4), FOCUS)
                }
            } else bg(Color.TRANSPARENT, radiusDp, Color.TRANSPARENT, card.context)
            view.animate().cancel()
            view.animate().scaleX(if (focused) scale else 1f)
                .scaleY(if (focused) scale else 1f).setDuration(165).start()
            view.elevation = if (focused) card.context.dp(26).toFloat() else 0f
        }
        card.foreground = bg(Color.TRANSPARENT, radiusDp, Color.TRANSPARENT, card.context)
    }

    fun Context.dp(value: Int): Int = (resources.displayMetrics.density * value + 0.5f).toInt()

    fun bg(color: Int, radiusDp: Float = 16f, stroke: Int? = null, context: Context): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = context.resources.displayMetrics.density * radiusDp
            if (stroke != null) setStroke(context.dp(2), stroke)
        }

    fun gradient(context: Context, colors: IntArray, radiusDp: Float = 18f, orientation: GradientDrawable.Orientation =
        GradientDrawable.Orientation.LEFT_RIGHT): GradientDrawable =
        GradientDrawable(orientation, colors).apply {
            cornerRadius = context.resources.displayMetrics.density * radiusDp
        }

    fun text(context: Context, text: String, size: Float = 18f, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            includeFontPadding = true
            gravity = Gravity.CENTER_VERTICAL
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        }

    fun button(context: Context, label: String, compact: Boolean = false, onClick: () -> Unit): TextView =
        actionButton(context, label, compact, false, false, false, onClick)

    fun primaryButton(context: Context, label: String, onClick: () -> Unit): TextView =
        actionButton(context, label, false, true, false, false, onClick)

    fun navButton(context: Context, label: String, selected: Boolean, onClick: () -> Unit): TextView =
        actionButton(context, label, true, false, true, selected, onClick)

    private fun actionButton(context: Context, label: String, compact: Boolean,
        primary: Boolean, navigation: Boolean, selected: Boolean, onClick: () -> Unit): TextView {
        val button = text(context, label, if (compact) 14f else 16f, TEXT, true)
        button.isFocusable = true
        button.isClickable = true
        button.gravity = if (navigation) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
        button.maxLines = if (navigation) 1 else 2
        button.ellipsize = android.text.TextUtils.TruncateAt.END
        button.setPadding(context.dp(12), context.dp(5), context.dp(12), context.dp(5))
        fun paint(focused: Boolean) {
            val fill = when {
                focused && primary -> Color.WHITE
                focused -> FOCUS
                primary -> FOCUS
                selected -> 0xFF244339.toInt()
                navigation -> Color.TRANSPARENT
                else -> PANEL
            }
            val stroke = when {
                focused -> Color.WHITE
                selected -> FOCUS
                navigation -> Color.TRANSPARENT
                else -> BORDER
            }
            button.background = bg(fill, 9f, stroke, context).apply {
                setStroke(context.dp(if (focused) 2 else 1), stroke)
            }
            button.setTextColor(if (focused || primary) BG else if (selected) FOCUS else TEXT)
        }
        paint(false)
        button.setOnFocusChangeListener { view, hasFocus ->
            paint(hasFocus)
            view.animate().cancel()
            val scale = if (hasFocus && !navigation) 1.035f else 1f
            view.animate().scaleX(scale).scaleY(scale).setDuration(155).start()
            view.elevation = if (hasFocus) context.dp(10).toFloat() else 0f
        }
        button.setOnClickListener { onClick() }
        return button
    }

    fun vertical(context: Context) = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun horizontal(context: Context) = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    fun lp(w: Int = ViewGroup.LayoutParams.WRAP_CONTENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LinearLayout.LayoutParams(w, h)
}

/**
 * Built-in cinematic abstract artwork. No third-party poster CDN, no tracking,
 * no remote image dependencies and no copyright-protected film imagery.
 */
internal class CinematicArtwork(
    context: Context,
    private val seed: String,
    private val category: String,
    private val hero: Boolean = false
) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val palette = when (category) {
        "Anime" -> intArrayOf(0xFF081A35.toInt(), 0xFF183F69.toInt(), 0xFF572E76.toInt())
        "Filme" -> intArrayOf(0xFF141529.toInt(), 0xFF4A294F.toInt(), 0xFF955039.toInt())
        "Serien" -> intArrayOf(0xFF091E28.toInt(), 0xFF16516B.toInt(), 0xFF126158.toInt())
        "Mischportale" -> intArrayOf(0xFF171624.toInt(), 0xFF593044.toInt(), 0xFF684F74.toInt())
        else -> intArrayOf(0xFF10243E.toInt(), 0xFF253B6C.toInt(), 0xFF6A315B.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 1f || h < 1f) return
        val variation = (seed.hashCode().toLong() and 0x7fffffff).toFloat() / Int.MAX_VALUE
        p.shader = LinearGradient(0f, h, w, 0f, palette, null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, p)
        p.shader = RadialGradient(w * (0.50f + variation * .33f), h * .39f,
            min(w, h) * (if (hero) 1.3f else .78f), intArrayOf(0x99CFA8F4.toInt(), 0x005C97C6), null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, p)
        p.shader = null

        // Glowing horizon
        p.color = 0x3365CDFF
        p.strokeWidth = if (hero) 4f else 2f
        canvas.drawLine(0f, h * .68f, w, h * .48f, p)

        // Layered glass-like cinematic shapes
        val offset = variation * w * .20f
        val shards = listOf(
            floatArrayOf(.13f, .20f, .62f, .08f, .53f, .80f),
            floatArrayOf(.52f, .14f, 1.07f, .25f, .77f, 1.05f),
            floatArrayOf(-.14f, .60f, .30f, .37f, .40f, 1.10f)
        )
        shards.forEachIndexed { index, a ->
            val path = Path().apply {
                moveTo(w*a[0]+offset, h*a[1])
                lineTo(w*a[2]+offset, h*a[3])
                lineTo(w*a[4]+offset, h*a[5])
                close()
            }
            p.color = when(index) { 0 -> 0x336BB6FF; 1 -> 0x32F3B2D3; else -> 0x343CA9DB }
            canvas.drawPath(path,p)
        }

        p.color = 0x26FFFFFF
        p.style = Paint.Style.STROKE
        p.strokeWidth = if (hero) 3f else 2f
        val radius = min(w,h) * .32f
        canvas.drawCircle(w * .70f, h * .42f, radius,p)
        canvas.drawCircle(w * .70f, h * .42f, radius * .76f,p)
        p.style = Paint.Style.FILL

        // Graphic architectural silhouettes give every tile its own poster identity.
        val count = if (hero) 14 else 7
        val blockWidth = w / count
        for (i in 0 until count) {
            val heightFraction = .10f + (((i * 13 + seed.length * 7) % 11) / 11f) * .25f
            p.color = if (i % 3 == 0) 0x99232942.toInt() else 0xC60A1020.toInt()
            canvas.drawRect(i*blockWidth-2f, h*(1f-heightFraction), (i+1)*blockWidth+1f, h, p)
        }
        p.color = 0x24FFFFFF
        val label = seed.take(1).uppercase()
        p.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        p.textAlign = Paint.Align.CENTER
        p.textSize = min(w, h) * (if (hero) .72f else .95f)
        canvas.drawText(label, w * (if (hero) .76f else .53f), h * .69f, p)
    }
}
