package cc.duo.torrent

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*

internal enum class Kind(val title: String, val icon: Int, val accent: Int) {
    VIDEO("Видео", R.drawable.video, 0xDA5529),
    AUDIO("Аудио", R.drawable.audio, 0xCA4763),
    IMAGE("Фото", R.drawable.photo, 0x18846E),
    ARCHIVE("Архивы", R.drawable.archive, 0xC2861E),
    OTHER("Другое", R.drawable.file, 0x2982A4),
    GROUP("Папка", R.drawable.folder, 0x3D737B);

    companion object {
        fun from(name: String, mime: String = mimeFor(name)): Kind = when {
            mime.startsWith("video/") -> VIDEO
            mime.startsWith("audio/") -> AUDIO
            mime.startsWith("image/") -> IMAGE
            name.substringAfterLast('.').lowercase() in listOf("zip", "rar", "gz", "7z", "tar", "xz") -> ARCHIVE
            else -> OTHER
        }
    }
}

internal fun countText(n: Int, one: String, few: String, many: String): String {
    val word = when {
        n % 100 in 11..14 -> many
        n % 10 == 1 -> one
        n % 10 in 2..4 -> few
        else -> many
    }
    return "$n $word"
}

internal fun fileCount(n: Int) = countText(n, "файл", "файла", "файлов")
internal fun limitText(n: Int) = if (n == 0) "Без лимита" else "$n МиБ"

internal abstract class Design : Activity() {
    val dark by lazy {
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
    val stacked get() = resources.configuration.screenWidthDp < 350 || resources.configuration.fontScale > 1.18
    val page by lazy { color(0xf3f3ef, 0x121516) }
    val surface by lazy { color(0xffffff, 0x1e2224) }
    val ink by lazy { color(0x1b2022, 0xf5f4ee) }
    val muted by lazy { color(0x596063, 0xb6bdbe) }
    val hairline by lazy { color(0xdfe1dd, 0x383f41) }
    val accent by lazy { color(0xb83305, 0xff9b71) }
    val soft by lazy { color(0xffebe1, 0x422b23) }
    val green by lazy { color(0x006d70, 0x83ddd8) }
    val danger by lazy { color(0xb33144, 0xff9cae) }
    val primary = 0xffc93b0a.toInt()
    val sun = 0xffffac69.toInt()
    val white = Color.WHITE
    val smoke = 0xffced4d5.toInt()

    private fun color(light: Int, night: Int) = Color.BLACK or (if (dark) night else light)
    fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5).toInt()
    fun rounded(fill: Int, radius: Int = 11) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }
    fun View.pad(x: Int, y: Int = x) = setPadding(dp(x), dp(y), dp(x), dp(y))
    fun View.tap(fill: Int = Color.TRANSPARENT, radius: Int = 10, run: () -> Unit) {
        background = RippleDrawable(ColorStateList.valueOf(0x29e85c22), rounded(fill, radius),
            rounded(white, radius))
        setOnClickListener { run() }
        isFocusable = true
    }

    fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    fun <T : View> LinearLayout.put(
        view: T, top: Int = 0, left: Int = 0, flex: Boolean = false,
        h: Int = WRAP_CONTENT, w: Int? = null,
    ): T {
        val width = w ?: when {
            orientation == LinearLayout.VERTICAL -> MATCH_PARENT
            flex -> 0
            else -> WRAP_CONTENT
        }
        val height = if (flex && orientation == LinearLayout.VERTICAL) 0 else h
        addView(view, LinearLayout.LayoutParams(width, height, if (flex) 1f else 0f).apply {
            topMargin = dp(top)
            marginStart = dp(left)
        })
        return view
    }

    fun LinearLayout.card(top: Int = 12) = put(column().apply {
        background = rounded(surface, 14)
        pad(16)
    }, top)

    fun label(value: String = "", sp: Int = 14, tint: Int = muted, bold: Boolean = false) =
        TextView(this).apply {
            textSize = sp.toFloat()
            setTextColor(tint)
            text = value
            if (bold) typeface = Typeface.create(if (sp >= 20) "sans-serif" else "sans-serif-medium",
                if (sp >= 20) Typeface.BOLD else Typeface.NORMAL)
            includeFontPadding = false
            if (sp >= 20) letterSpacing = -0.035f
        }

    fun TextView.limit(lines: Int = 1) {
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
    }

    fun icon(res: Int, tint: Int, size: Int = 22) = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(tint)
        scaleType = ImageView.ScaleType.FIT_CENTER
        minimumWidth = dp(size)
        minimumHeight = dp(size)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun iconAction(res: Int, desc: String, tint: Int = ink, fill: Int = Color.TRANSPARENT,
                   run: () -> Unit) = icon(res, tint, 48).apply {
        contentDescription = desc
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        pad(12)
        tap(fill, 16, run)
    }

    fun action(title: String, res: Int? = null, filled: Boolean = true, run: () -> Unit): TextView {
        val tint = if (filled) white else accent
        return label(title, 15, tint, true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(50)
            pad(15, 11)
            tap(if (filled) primary else soft, 11, run)
            if (res != null) {
                val glyph = getDrawable(res)!!.mutate()
                glyph.setTint(tint)
                glyph.setBounds(0, 0, dp(19), dp(19))
                setCompoundDrawablesRelative(glyph, null, null, null)
                compoundDrawablePadding = dp(8)
            }
        }
    }

    fun badge(kind: Kind) = icon(kind.icon, ink, 44).apply { decorate(kind) }

    fun ImageView.decorate(kind: Kind) {
        val base = kind.accent or Color.BLACK
        setImageResource(kind.icon)
        background = rounded(kind.accent or if (dark) 0x38000000 else 0x1b000000, 10)
        val fraction = if (dark) 0.48f else -0.16f
        fun tint(channel: Int) = (channel + (if (dark) 255 - channel else channel) * fraction).toInt()
        setColorFilter(Color.rgb(tint(Color.red(base)), tint(Color.green(base)), tint(Color.blue(base))))
        pad(10)
    }

    fun divider() = View(this).apply { setBackgroundColor(hairline) }

    inner class Meter(private val segments: Boolean = false) : View(this@Design) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var value = 0f

        fun show(bytes: Long, length: Long) {
            value = if (length <= 0) 0f else (bytes.toFloat() / length).coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val width = width.toFloat()
            val height = height.toFloat()
            if (segments) {
                val count = (width / dp(8)).toInt().coerceIn(1, 64)
                val step = width / count
                val gap = minOf(dp(2).toFloat(), step * .3f)
                repeat(count) { i ->
                    val start = i * step
                    val end = start + step - gap
                    paint.color = 0x40ffffff
                    canvas.drawRect(start, 0f, end, height, paint)
                    val fill = (value * count - i).coerceIn(0f, 1f)
                    paint.color = sun
                    canvas.drawRect(start, 0f, start + fill * (end - start), height, paint)
                }
            } else {
                paint.color = hairline
                canvas.drawRoundRect(0f, 0f, width, height, height, height, paint)
                paint.color = if (value == 1f) green else primary
                if (value > 0) canvas.drawRoundRect(0f, 0f, maxOf(width * value, height),
                    height, height, height, paint)
            }
        }
    }

    fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
