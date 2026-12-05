package com.klipper.app.analysis

import android.content.Context
import android.net.Uri
import com.klipper.app.audio.AudioDecoder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Признаки звука по секундам: громкость, крик, смех. Это простые эвристики без нейросети:
 *  - громкость: насколько громче обычного и насколько резкий скачок;
 *  - крик: очень громко + много высоких частот;
 *  - смех: громко + повторяющиеся всплески громкости 4–8 раз в секунду («ха-ха-ха»).
 * Поэтому смех и крик надёжнее всего, когда их подтверждает чат или клипы зрителей.
 */
object AudioFeatures {
    /** Значения 0..1 по секундам от начала файла. */
    class Result(val loud: DoubleArray, val scream: DoubleArray, val laugh: DoubleArray) {
        val seconds: Int get() = loud.size
    }

    private const val FRAME = 320            // 20 мс при 16 кГц
    private val LAGS = 6..14                 // период 120–280 мс

    fun analyze(context: Context, uri: Uri, isCancelled: () -> Boolean, onProgress: (Float) -> Unit = {}, totalSec: Double = 0.0): Result {
        val db = ArrayList<Double>()
        val hf = ArrayList<Double>()
        val mod = ArrayList<Double>()
        var lastP = 0f
        AudioDecoder.decode(context, uri, 0, 0, isCancelled) { chunk, _ ->
            val n = chunk.size
            if (n < FRAME * 10) return@decode
            var e = 0.0; var d = 0.0
            var prev = chunk[0].toDouble()
            for (i in 1 until n) {
                val x = chunk[i].toDouble()
                e += x * x
                val df = x - prev
                d += df * df
                prev = x
            }
            db += 20 * log10(sqrt(e / n) / 32768.0 + 1e-5)
            hf += d / (e + 1.0)
            // огибающая громкости по кадрам по 20 мс и её периодичность
            val frames = n / FRAME
            val env = DoubleArray(frames)
            for (f in 0 until frames) {
                var s = 0.0
                for (i in f * FRAME until (f + 1) * FRAME) { val x = chunk[i].toDouble(); s += x * x }
                env[f] = sqrt(s / FRAME)
            }
            val m = env.average()
            for (f in env.indices) env[f] -= m
            var e0 = 0.0
            for (v in env) e0 += v * v
            var best = 0.0
            if (e0 > 1e-6) for (lag in LAGS) {
                var a = 0.0
                for (f in 0 until frames - lag) a += env[f] * env[f + lag]
                best = max(best, a / e0)
            }
            mod += best
            if (totalSec > 0) {
                val p = (db.size / totalSec).toFloat().coerceIn(0f, 1f)
                if (p - lastP > 0.01f) { lastP = p; onProgress(p) }
            }
        }
        val n = db.size
        if (n == 0) return Result(DoubleArray(0), DoubleArray(0), DoubleArray(0))

        fun med(a: List<Double>) = a.sorted()[a.size / 2]
        val dbMed = med(db); val dbMad = med(db.map { abs(it - dbMed) }) * 1.4826 + 1e-6
        val hfMed = med(hf); val hfMad = med(hf.map { abs(it - hfMed) }) * 1.4826 + 1e-6
        val mMed = med(mod); val mMad = med(mod.map { abs(it - mMed) }) * 1.4826 + 1e-6

        val loud = DoubleArray(n); val scream = DoubleArray(n); val laugh = DoubleArray(n)
        for (i in 0 until n) {
            val z = (db[i] - dbMed) / dbMad
            val from = max(0, i - 10)
            val prev = if (i > from) (from until i).map { db[it] }.average() else db[i]
            val jump = (db[i] - prev) / dbMad
            loud[i] = ((0.6 * z + 0.4 * jump) / 6.0).coerceIn(0.0, 1.0)
            val hz = (hf[i] - hfMed) / hfMad
            scream[i] = ((z - 2.0) / 4.0).coerceIn(0.0, 1.0) * ((hz + 0.5) / 3.0).coerceIn(0.0, 1.0)
            val mz = (mod[i] - mMed) / mMad
            laugh[i] = ((z - 0.5) / 3.0).coerceIn(0.0, 1.0) * ((mz - 0.5) / 2.5).coerceIn(0.0, 1.0)
        }
        // смех и крик длятся несколько секунд: сглаживаем по соседям
        fun smooth(a: DoubleArray) = DoubleArray(a.size) { i ->
            val lo = max(0, i - 1); val hi = min(a.size - 1, i + 1)
            (lo..hi).maxOf { a[it] } * 0.7 + (lo..hi).map { a[it] }.average() * 0.3
        }
        return Result(smooth(loud), smooth(scream), smooth(laugh))
    }
}
