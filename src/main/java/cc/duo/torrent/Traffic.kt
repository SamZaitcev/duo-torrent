package cc.duo.torrent

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.util.Locale

internal fun amount(n: Long): String {
    val units = listOf("Б", "КиБ", "МиБ", "ГиБ", "ТиБ")
    var i = 0
    var value = n.toDouble()
    while (value >= 1024 && i < units.lastIndex) {
        i++
        value /= 1024
    }
    val format = when {
        i == 0 || value >= 100 -> "%.0f"
        value >= 10 -> "%.1f"
        else -> "%.2f"
    }
    return format.format(Locale.forLanguageTag("ru"), value) + " " + units[i]
}

internal class Traffic(context: Context) : View(context) {
    private val samples = Array(2) { LongArray(60) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val colors = intArrayOf(0xff82ddf0.toInt(), 0xffffac69.toInt())
    private val fills = arrayOfNulls<LinearGradient>(colors.size)
    private val path = Path()
    private val scale = resources.displayMetrics.density
    private var last: Progress? = null
    private var time = 0L

    fun sample(p: Progress, now: Long) {
        val old = last
        if (old == null || p.wifi < old.wifi || p.cell < old.cell || now - time > 3000) {
            samples.forEach { it.fill(0) }
        } else {
            if (now - time < 950) return
            samples.forEachIndexed { i, line ->
                line.copyInto(line, 0, 1)
                line[line.lastIndex] = if (i == 0) p.wifiRate else p.cellRate
            }
        }
        last = p
        time = now
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        colors.forEachIndexed { index, color ->
            fills[index] = LinearGradient(0f, 0f, 0f, h.coerceAtLeast(1).toFloat(),
                color and 0x66ffffff, color and 0x00ffffff, Shader.TileMode.CLAMP)
        }
    }

    override fun onDraw(canvas: Canvas) {
        paint.color = 0x24ffffff
        paint.strokeWidth = scale
        for (i in 0..3) {
            val y = 2 * scale + (height - 4 * scale) * i / 3
            canvas.drawLine(0f, y, width.toFloat(), y, paint)
        }
        val peak = maxOf(16384L, samples.maxOf { it.max() })
        samples.forEachIndexed { i, line ->
            if (line.all { it == 0L }) return@forEachIndexed
            path.reset()
            for (j in line.indices) {
                val x = width * j.toFloat() / line.lastIndex
                val y = height - 2 * scale - (height - 5 * scale) * line[j] / peak
                if (j == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            paint.color = colors[i]
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * scale
            paint.strokeJoin = Paint.Join.ROUND
            canvas.drawPath(path, paint)
            path.lineTo(width.toFloat(), height.toFloat())
            path.lineTo(0f, height.toFloat())
            paint.style = Paint.Style.FILL
            paint.shader = fills[i]
            canvas.drawPath(path, paint)
            paint.shader = null
        }
    }
}
