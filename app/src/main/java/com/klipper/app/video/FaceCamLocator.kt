package com.klipper.app.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.klipper.app.model.CamRect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Находит вебку именно СТРИМЕРА, а не лица внутри игры (операторские кадры игроков, персонажи, чужие вебки).
 *
 * Главная идея: вебка стримера — это ЗАСТЫВШАЯ плашка поверх трансляции. Её фон (комната) на кадрах из разных
 * частей стрима почти не меняется, а лица игроков в самой игре сменяются вместе с картинкой.
 *  1) ищем лица по всему кадру и отдельно по четырём углам (вебка часто маленькая, в углу);
 *  2) лица, которые повторяются на одном месте, собираем в группы;
 *  3) выбираем группу, у которой фон вокруг лица стабилен, лицо принадлежит одному человеку и видно на многих кадрах;
 *  4) по карте «что не меняется» находим границы самой плашки и вписываем рамку под верх клипа (1080x672).
 */
object FaceCamLocator {
    private const val SLOT_ASPECT = 1080f / 672f
    private const val FACE_N = 12
    private const val PATCH_W = 24
    private const val PATCH_H = 14
    private const val GW = 96
    private const val GH = 54

    class Located(val rect: CamRect, val seen: Int, val total: Int)

    private class Hit(
        val frame: Int,
        val cx: Float, val cy: Float, val fh: Float, val aspect: Float,
        val face: FloatArray,    // уменьшенное лицо: тот же человек или нет
        val patch: FloatArray    // уменьшенная область вокруг лица: меняется ли фон
    )

    private class Cluster(first: Hit) {
        val hits = arrayListOf(first)
        val ref = first
        fun has(frame: Int) = hits.any { it.frame == frame }
    }

    /** Участок кадра для поиска лиц (в долях кадра). */
    private class Tile(val x: Float, val y: Float, val w: Float, val h: Float)

    private val TILES = listOf(
        Tile(0f, 0f, 1f, 1f),
        Tile(0f, 0f, .6f, .6f), Tile(.4f, 0f, .6f, .6f),
        Tile(0f, .4f, .6f, .6f), Tile(.4f, .4f, .6f, .6f)
    )

    private fun rectFor(cx: Float, cy: Float, fh: Float, aspect: Float): CamRect {
        var rh = (fh * 2.7f).coerceIn(0.1f, 1f)       // доля высоты кадра
        var rw = rh * SLOT_ASPECT / aspect            // доля ширины кадра
        if (rw > 1f) { rw = 1f; rh = rw * aspect / SLOT_ASPECT }
        val x = (cx - rw / 2).coerceIn(0f, 1f - rw)
        val y = (cy - rh * 0.45f).coerceIn(0f, 1f - rh)
        return CamRect(x, y, rw, rh)
    }

    private fun gray(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int, outW: Int, outH: Int): FloatArray? {
        val l = x.coerceIn(0, bmp.width - 2); val t = y.coerceIn(0, bmp.height - 2)
        val ww = min(w, bmp.width - l); val hh = min(h, bmp.height - t)
        if (ww < 4 || hh < 4) return null
        val crop = Bitmap.createBitmap(bmp, l, t, ww, hh)
        val small = Bitmap.createScaledBitmap(crop, outW, outH, true)
        val px = IntArray(outW * outH)
        small.getPixels(px, 0, outW, 0, 0, outW, outH)
        if (small !== crop) small.recycle()
        if (crop !== bmp) crop.recycle()
        return FloatArray(px.size) { i ->
            val c = px[i]; (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c))
        }
    }

    private fun normalize(v: FloatArray): FloatArray {
        val m = v.average().toFloat()
        var n = 0f
        for (x in v) n += (x - m) * (x - m)
        val d = max(sqrt(n), 1e-3f)
        return FloatArray(v.size) { (v[it] - m) / d }
    }

    private fun corr(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private class RawFace(val l: Int, val t: Int, val w: Int, val h: Int)

    /** @param frames список (файл, секунда в этом файле), по которым ищем лицо */
    fun locate(context: Context, frames: List<Pair<Uri, Double>>): Located? {
        val mmr = MediaMetadataRetriever()
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setMinFaceSize(0.04f)
                .build()
        )
        try {
            val hits = ArrayList<Hit>()
            val thumbs = ArrayList<FloatArray>()
            val soloFaces = ArrayList<FloatArray>()   // кадры, где вебка стримера на весь экран (одно крупное лицо)
            var total = 0
            var solo = 0
            for ((fi, fr) in frames.withIndex()) {
                val (uri, sec) = fr
                val bmp: Bitmap = try {
                    mmr.setDataSource(context, uri)
                    mmr.getFrameAtTime((sec * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } catch (_: Exception) { null } ?: continue
                total++
                val w = bmp.width.toFloat(); val h = bmp.height.toFloat()

                // лица по всему кадру и по углам; одно и то же лицо из разных участков склеиваем
                val raw = ArrayList<RawFace>()
                for (tile in TILES) {
                    val tx = (tile.x * w).toInt(); val ty = (tile.y * h).toInt()
                    val tw = min((tile.w * w).toInt(), bmp.width - tx); val th = min((tile.h * h).toInt(), bmp.height - ty)
                    if (tw < 64 || th < 64) continue
                    val part = if (tw == bmp.width && th == bmp.height) bmp else Bitmap.createBitmap(bmp, tx, ty, tw, th)
                    val faces = try { Tasks.await(detector.process(InputImage.fromBitmap(part, 0))) } catch (_: Exception) { emptyList() }
                    for (f in faces) {
                        val b = f.boundingBox
                        raw += RawFace(b.left + tx, b.top + ty, b.width(), b.height())
                    }
                    if (part !== bmp) part.recycle()
                }
                val kept = ArrayList<RawFace>()
                for (f in raw.sortedByDescending { it.h }) {
                    val dup = kept.any { k ->
                        abs((k.l + k.w / 2f) - (f.l + f.w / 2f)) < 0.6f * max(k.h, f.h) &&
                            abs((k.t + k.h / 2f) - (f.t + f.h / 2f)) < 0.6f * max(k.h, f.h)
                    }
                    if (!dup) kept += f
                }
                // одно очень крупное лицо на весь кадр: стример показывает только вебку. Это он и есть
                if (kept.size == 1 && kept[0].h / h >= 0.28f) {
                    val k = kept[0]
                    gray(bmp, k.l, k.t, k.w, k.h, FACE_N, FACE_N)?.let { soloFaces += normalize(it) }
                    solo++
                    bmp.recycle()
                    continue
                }
                gray(bmp, 0, 0, bmp.width, bmp.height, GW, GH)?.let { thumbs += it }
                for (f in kept) {
                    val cx = (f.l + f.w / 2f) / w; val cy = (f.t + f.h / 2f) / h
                    val fh = f.h / h
                    // лицо в центре кадра — это игра; слишком мелкое или огромное тоже не вебка стримера
                    if (cx in 0.35f..0.65f && cy in 0.35f..0.65f) continue
                    if (fh < 0.025f || fh > 0.6f) continue
                    val face = gray(bmp, f.l, f.t, f.w, f.h, FACE_N, FACE_N) ?: continue
                    val r = rectFor(cx, cy, fh, w / h)
                    val patch = gray(
                        bmp, (r.x * w).toInt(), (r.y * h).toInt(), (r.w * w).toInt(), (r.h * h).toInt(), PATCH_W, PATCH_H
                    ) ?: continue
                    hits += Hit(fi, cx, cy, fh, w / h, normalize(face), patch)
                }
                bmp.recycle()
            }
            val scenes = total - solo      // кадры, где есть игра (не вебка на весь экран)
            if (scenes < 2 || hits.size < 2) return null

            // кто такой стример: самое устойчивое лицо среди кадров «вебка на весь экран»
            var identity: FloatArray? = null
            if (soloFaces.size >= 2) {
                val avg = soloFaces.map { a -> soloFaces.sumOf { b -> corr(a, b).toDouble() } / soloFaces.size }
                val bi = avg.indices.maxByOrNull { avg[it] } ?: 0
                if (avg[bi] >= 0.3) identity = soloFaces[bi]
            }

            // группируем лица по месту в кадре: одно и то же место на разных кадрах = одна вебка
            val clusters = ArrayList<Cluster>()
            for (hit in hits.sortedByDescending { it.fh }) {
                val c = clusters.firstOrNull {
                    val tol = max(0.05f, it.ref.fh)
                    !it.has(hit.frame) &&
                        abs(it.ref.cx - hit.cx) < tol && abs(it.ref.cy - hit.cy) < tol &&
                        hit.fh / it.ref.fh in 0.6f..1.67f
                }
                if (c != null) c.hits += hit else clusters += Cluster(hit)
            }

            var best: Cluster? = null
            var bestScore = 0f
            for (c in clusters) {
                val n = c.hits.size
                if (n < 2) continue
                val presence = n.toFloat() / scenes
                if (presence < 0.3f) continue

                // один и тот же человек? сравниваем каждое лицо со средним по группе
                val mean = FloatArray(FACE_N * FACE_N)
                c.hits.forEach { h -> for (i in mean.indices) mean[i] += h.face[i] / n }
                val meanN = normalize(mean)
                val faceSim = (c.hits.sumOf { corr(it.face, meanN).toDouble() } / n).toFloat().coerceIn(0f, 1f)
                if (faceSim < 0.25f) continue

                // фон вокруг лица должен почти не меняться; берём медиану различий, чтобы движение самого стримера не мешало
                val pairMeds = ArrayList<Float>()
                for (i in 0 until n) for (j in i + 1 until n) {
                    val a = c.hits[i].patch; val b = c.hits[j].patch
                    val d = FloatArray(a.size) { abs(a[it] - b[it]) }
                    d.sort()
                    pairMeds += d[d.size / 2]
                }
                pairMeds.sort()
                val stab = (1f - pairMeds[pairMeds.size / 2] / 45f).coerceIn(0f, 1f)
                if (stab < 0.3f) continue

                val fhMed = c.hits.map { it.fh }.sorted()[n / 2]
                val sizeW = (fhMed.coerceIn(0.03f, 0.4f)) .let { sqrt(sqrt(it)) }
                // то же лицо, что на вебке во весь экран? тогда это точно стример
                val idW = identity?.let { 0.5f + corr(meanN, it).coerceIn(0f, 1f) } ?: 1f
                val score = presence * (0.3f + 0.7f * faceSim) * (0.15f + 0.85f * stab) * sizeW * idW
                if (score > bestScore) { bestScore = score; best = c }
            }
            val c = best ?: return null
            fun med(sel: (Hit) -> Float) = c.hits.map(sel).sorted()[c.hits.size / 2]
            val cx = med { it.cx }; val cy = med { it.cy }; val fh = med { it.fh }; val aspect = med { it.aspect }

            val seed = rectFor(cx, cy, fh, aspect)
            val fitted = runCatching { fitToOverlay(thumbs, seed, cx, cy, fh, aspect) }.getOrNull() ?: seed
            return Located(fitted, c.hits.size, scenes)
        } catch (_: Exception) {
            return null
        } finally {
            detector.close(); mmr.release()
        }
    }

    /**
     * Для каждого куска: если там стример показывает только вебку на весь экран (одно крупное лицо),
     * возвращает, где по горизонтали стоит его лицо (0..1), иначе null.
     */
    fun fullscreenScenes(context: Context, items: List<Triple<Uri, Double, Double>>): List<Float?> {
        val mmr = MediaMetadataRetriever()
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.15f)
                .build()
        )
        try {
            return items.map { (uri, from, to) ->
                try {
                    var n = 0; var hit = 0; var sumX = 0f
                    for (k in listOf(0.2, 0.5, 0.8)) {
                        val bmp = try {
                            mmr.setDataSource(context, uri)
                            mmr.getFrameAtTime(((from + (to - from) * k) * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } catch (_: Exception) { null } ?: continue
                        n++
                        val faces = Tasks.await(detector.process(InputImage.fromBitmap(bmp, 0)))
                        if (faces.size == 1) {
                            val b = faces[0].boundingBox
                            if (b.height().toFloat() / bmp.height >= 0.28f) {
                                hit++; sumX += b.exactCenterX() / bmp.width
                            }
                        }
                        bmp.recycle()
                    }
                    if (n >= 2 && hit >= 2 && hit.toFloat() / n >= 0.66f) sumX / hit else null
                } catch (_: Exception) { null }
            }
        } finally {
            detector.close(); mmr.release()
        }
    }

    /**
     * Границы самой плашки вебки: от рамки вокруг лица растём, пока клетки кадра остаются «застывшими»
     * (одинаковыми на кадрах из разных мест стрима). Затем вписываем рамку нужных пропорций, лицо чуть выше середины.
     */
    private fun fitToOverlay(thumbs: List<FloatArray>, seed: CamRect, cx: Float, cy: Float, fh: Float, aspect: Float): CamRect {
        val n = thumbs.size
        if (n < 3) return seed
        val still = BooleanArray(GW * GH)
        var pairs = 0
        for (i in 0 until n) for (j in i + 1 until n) pairs++
        val close = IntArray(GW * GH)
        for (i in 0 until n) for (j in i + 1 until n) {
            val a = thumbs[i]; val b = thumbs[j]
            for (k in 0 until GW * GH) if (abs(a[k] - b[k]) <= 25f) close[k]++
        }
        for (k in still.indices) still[k] = close[k] >= 0.6f * pairs

        var l = (seed.x * GW).toInt().coerceIn(0, GW - 1)
        var t = (seed.y * GH).toInt().coerceIn(0, GH - 1)
        var r = ((seed.x + seed.w) * GW).toInt().coerceIn(l + 1, GW)
        var b = ((seed.y + seed.h) * GH).toInt().coerceIn(t + 1, GH)
        val maxW = (GW * 0.5f).toInt(); val maxH = (GH * 0.6f).toInt()

        fun col(x: Int): Float {
            if (x < 0 || x >= GW) return 0f
            var c = 0
            for (y in t until b) if (still[y * GW + x]) c++
            return c.toFloat() / (b - t)
        }
        fun row(y: Int): Float {
            if (y < 0 || y >= GH) return 0f
            var c = 0
            for (x in l until r) if (still[y * GW + x]) c++
            return c.toFloat() / (r - l)
        }
        val thr = 0.6f
        var changed = true
        var guard = 0
        while (changed && guard++ < 300) {
            changed = false
            if (r - l < maxW) for (k in 0..1) if (col(l - 1 - k) >= thr) { l -= k + 1; changed = true; break }
            if (r - l < maxW) for (k in 0..1) if (col(r + k) >= thr) { r += k + 1; changed = true; break }
            if (b - t < maxH) for (k in 0..1) if (row(t - 1 - k) >= thr) { t -= k + 1; changed = true; break }
            if (b - t < maxH) for (k in 0..1) if (row(b + k) >= thr) { b += k + 1; changed = true; break }
            l = max(l, 0); t = max(t, 0); r = min(r, GW); b = min(b, GH)
        }

        val gl = l / GW.toFloat(); val gr = r / GW.toFloat(); val gt = t / GH.toFloat(); val gb = b / GH.toFloat()
        // рамка нужных пропорций внутри найденной плашки, но не мельче исходной и не крупнее 4.5 высот лица
        var rh = min(gb - gt, max(seed.h, fh * 4.5f))
        var rw = rh * SLOT_ASPECT / aspect
        if (rw > gr - gl) { rw = gr - gl; rh = rw * aspect / SLOT_ASPECT }
        if (rh < seed.h * 0.9f) return seed
        val x = (cx - rw / 2).coerceIn(gl, max(gl, gr - rw))
        val y = (cy - rh * 0.45f).coerceIn(gt, max(gt, gb - rh))
        return CamRect(x, y, rw, rh)
    }
}
