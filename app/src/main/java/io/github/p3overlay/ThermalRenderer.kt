package io.github.p3overlay

import android.graphics.Bitmap

class Palette(val name: String, val colors: IntArray)

object Palettes {
    private fun build(name: String, vararg stops: Pair<Double, Int>): Palette {
        val lut = IntArray(256)
        for (i in 0 until 256) {
            val t = i / 255.0
            var k = 0
            while (k < stops.size - 2 && t > stops[k + 1].first) k++
            val (t0, c0) = stops[k]
            val (t1, c1) = stops[k + 1]
            val f = if (t1 > t0) ((t - t0) / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
            fun ch(c: Int, s: Int) = (c shr s) and 0xFF
            val r = (ch(c0, 16) + (ch(c1, 16) - ch(c0, 16)) * f).toInt()
            val g = (ch(c0, 8) + (ch(c1, 8) - ch(c0, 8)) * f).toInt()
            val b = (ch(c0, 0) + (ch(c1, 0) - ch(c0, 0)) * f).toInt()
            lut[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Palette(name, lut)
    }

    val all: List<Palette> = listOf(
        build("Ironbow", 0.0 to 0x000010, 0.15 to 0x20008C, 0.35 to 0x9A0096, 0.55 to 0xE23C12,
            0.75 to 0xFA9600, 0.9 to 0xFFDC32, 1.0 to 0xFFFFE6),
        build("Inferno", 0.0 to 0x000004, 0.25 to 0x570F6E, 0.5 to 0xBC3754, 0.75 to 0xF98E09, 1.0 to 0xFCFFA4),
        build("Regenboog", 0.0 to 0x10005A, 0.2 to 0x0040FF, 0.4 to 0x00D0FF, 0.55 to 0x20E020,
            0.75 to 0xFFE000, 0.9 to 0xFF4000, 1.0 to 0xFF0000),
        build("Wit-heet", 0.0 to 0x000000, 1.0 to 0xFFFFFF),
        build("Zwart-heet", 0.0 to 0xFFFFFF, 1.0 to 0x000000),
    )
}

enum class OverlayMode(val label: String) {
    OVERLAY("Overlay"),
    HOT("Alleen warm"),
    COLD("Alleen koud"),
    THERMAL("Alleen thermisch"),
}

/** One rendered frame. Instances are recycled in a ring of 3, so copy data you keep. */
class RenderedFrame(val width: Int, val height: Int) {
    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val raw = IntArray(width * height)
    var minIndex = 0
    var maxIndex = 0
    var minC = 0.0
    var maxC = 0.0
    var centerC = 0.0
    var lowC = 0.0
    var highC = 0.0
    var fps = 0.0
    var emissivity = 0.95
    var reflectedC = 20.0
    var palette: Palette = Palettes.all[0]

    fun tempAt(x: Int, y: Int): Double {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return P3Protocol.rawToCelsiusCorrected(raw[cy * width + cx].toDouble(), emissivity, reflectedC)
    }

    /** Average of a 3x3 block, less noisy for spot readings. */
    fun tempAt3x3(x: Int, y: Int): Double {
        var sum = 0.0
        var n = 0
        for (dy in -1..1) for (dx in -1..1) {
            val xx = x + dx
            val yy = y + dy
            if (xx in 0 until width && yy in 0 until height) {
                sum += raw[yy * width + xx]; n++
            }
        }
        return P3Protocol.rawToCelsiusCorrected(sum / n, emissivity, reflectedC)
    }
}

/**
 * Turns raw 1/64 K frames into a coloured, partly transparent bitmap.
 * Automatic range: 1st..99th percentile, smoothed over time (as in QtThermal).
 */
class ThermalRenderer(private val model: Model) {
    @Volatile var palette: Palette = Palettes.all[0]
    @Volatile var mode: OverlayMode = OverlayMode.OVERLAY
    @Volatile var threshold: Double = 0.6          // 0..1 of the colour range, for HOT/COLD
    @Volatile var emissivity: Double = 0.95
    @Volatile var reflectedC: Double = 20.0
    @Volatile var rangeLocked: Boolean = false

    private val w = model.width
    private val h = model.height
    private val n = w * h
    private val ring = Array(3) { RenderedFrame(w, h) }
    private var ringIndex = 0
    private val hist = IntArray(65536)
    private val pixels = IntArray(n)
    private var emaLow = 0.0
    private var emaHigh = 0.0
    private var emaInit = false

    fun resetRange() { emaInit = false }

    fun render(raw: IntArray, fps: Double): RenderedFrame {
        val f = ring[ringIndex]
        ringIndex = (ringIndex + 1) % ring.size
        System.arraycopy(raw, 0, f.raw, 0, n)

        var minV = Int.MAX_VALUE; var maxV = Int.MIN_VALUE; var minI = 0; var maxI = 0
        for (i in 0 until n) {
            val v = raw[i]
            if (v < minV) { minV = v; minI = i }
            if (v > maxV) { maxV = v; maxI = i }
            hist[v]++
        }
        // percentiles from the histogram
        val lowCount = (n * 0.01).toInt()
        val highCount = (n * 0.99).toInt()
        var acc = 0; var p1 = minV; var p99 = maxV; var gotLow = false
        for (v in minV..maxV) {
            acc += hist[v]
            if (!gotLow && acc > lowCount) { p1 = v; gotLow = true }
            if (acc > highCount) { p99 = v; break }
        }
        for (v in minV..maxV) hist[v] = 0

        if (!emaInit) { emaLow = p1.toDouble(); emaHigh = p99.toDouble(); emaInit = true }
        else if (!rangeLocked) {
            val a = 0.15
            emaLow = a * p1 + (1 - a) * emaLow
            emaHigh = a * p99 + (1 - a) * emaHigh
        }
        val low = emaLow
        val high = maxOf(emaHigh, low + 32.0)            // at least 0.5 K span
        val scale = 255.0 / (high - low)

        val lut = palette.colors
        val m = mode
        val t = (threshold * 255).toInt()
        for (i in 0 until n) {
            val v = ((raw[i] - low) * scale).toInt().coerceIn(0, 255)
            val alpha = when (m) {
                OverlayMode.OVERLAY, OverlayMode.THERMAL -> 255
                OverlayMode.HOT -> ((v - t) * 255 / 24).coerceIn(0, 255)
                OverlayMode.COLD -> ((t - v) * 255 / 24).coerceIn(0, 255)
            }
            pixels[i] = (alpha shl 24) or (lut[v] and 0x00FFFFFF)
        }
        f.bitmap.setPixels(pixels, 0, w, 0, 0, w, h)

        val e = emissivity; val r = reflectedC
        f.emissivity = e; f.reflectedC = r; f.palette = palette
        f.minIndex = minI; f.maxIndex = maxI
        f.minC = P3Protocol.rawToCelsiusCorrected(minV.toDouble(), e, r)
        f.maxC = P3Protocol.rawToCelsiusCorrected(maxV.toDouble(), e, r)
        f.centerC = f.tempAt3x3(w / 2, h / 2)
        f.lowC = P3Protocol.rawToCelsiusCorrected(low, e, r)
        f.highC = P3Protocol.rawToCelsiusCorrected(high, e, r)
        f.fps = fps
        return f
    }
}
