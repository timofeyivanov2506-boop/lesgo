package com.klipper.app.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Size
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.Crop
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.Presentation
import androidx.media3.effect.TextureOverlay
import androidx.media3.effect.VideoCompositorSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import com.klipper.app.model.BannerConfig
import com.klipper.app.model.CamRect
import com.klipper.app.model.Layout
import com.klipper.app.model.Word
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Вырезает клип и собирает вертикальное 1080x1920 видео. Вызывать с главного потока (нужен Looper). */
object ClipRenderer {
    private const val W = 1080
    private const val H = 1920
    private const val CAM_H = 672
    private const val GAME_H = H - CAM_H

    /** Верх — вебка, низ — игра. Оба кадра уже приведены к точным размерам в пикселях. */
    private class StackSettings : VideoCompositorSettings {
        override fun getOutputSize(inputSizes: List<Size>): Size = Size(W, H)
        override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings =
            if (inputId == 0) OverlaySettings.Builder()
                .setBackgroundFrameAnchor(0f, -1f).setOverlayFrameAnchor(0f, -1f).build()
            else OverlaySettings.Builder()
                .setBackgroundFrameAnchor(0f, 1f).setOverlayFrameAnchor(0f, 1f).build()
    }

    /** @return true, если баннер попал в клип. */
    suspend fun render(
        context: Context, uri: Uri, startSec: Double, endSec: Double,
        layoutIn: Layout, cam: CamRect, words: List<Word>, subtitleSizePx: Int, out: File,
        banner: BannerConfig? = null,
        focusX: Float? = null    // вебка стримера на весь экран: режем вертикальный кадр вокруг лица
    ): Boolean {
        val layout = if (focusX != null) Layout.GAME else layoutIn
        val srcAspect = if (focusX != null) withContext(Dispatchers.IO) { sourceAspect(context, uri) } else 16f / 9f
        val clipLen = endSec - startSec
        val withBanner = banner != null && clipLen >= 6.0
        // с баннером монтируем в два прохода: сначала сам клип, потом вставляем баннер в середину
        val base = if (withBanner) File(out.parentFile, out.nameWithoutExtension + "_base.mp4") else out
        val mid = clipLen / 2
        // субтитры около середины убираем, чтобы в стоп-кадре под баннером не висела надпись
        val shown = if (withBanner) words.filterNot { it.startSec >= mid - 1.5 && it.startSec <= mid + 0.5 } else words

        // порядок попыток: как просили; запасной вариант — просто кадр по центру
        val attempts = ArrayList<Layout>()
        attempts += layout
        if (layout == Layout.FACECAM) attempts += Layout.GAME
        var last: ExportException? = null
        var done = false
        for (l in attempts) {
            try {
                run(context, uri, startSec, endSec, l, cam, shown, subtitleSizePx, base, focusX, srcAspect,
                    if (withBanner) 20_000_000 else 14_000_000)
                done = true
                break
            } catch (e: ExportException) {
                last = e
                base.delete()
            }
        }
        if (!done) throw last ?: IllegalStateException("Не удалось собрать клип")
        if (!withBanner) return false

        val ok = try { insertBanner(context, base, banner!!, out) } catch (e: Exception) { false }
        if (ok) {
            base.delete()
            return true
        }
        // не вышло со вторым проходом: оставляем готовый клип без баннера
        out.delete()
        base.renameTo(out)
        return false
    }

    // ---------- баннер: клип и звук стоят, идёт баннер со своим звуком ----------
    private class Dims(val w: Int, val h: Int, val lenMs: Long, val mime: String?)

    private fun bannerDims(cfg: BannerConfig): Dims? {
        if (cfg.isVideo) {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(cfg.file.absolutePath)
                var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
                val len = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                return if (w > 0 && h > 0 && len >= 500) Dims(w, h, len, null) else null
            } catch (e: Exception) { return null } finally { r.release() }
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(cfg.file.absolutePath, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        return Dims(o.outWidth, o.outHeight, cfg.imageSeconds * 1000L, o.outMimeType ?: "image/jpeg")
    }

    /**
     * Собирает: [клип до середины] + [баннер, на нём вокруг баннера стоп-кадр] + [клип после середины].
     * Звук клипа на время баннера тоже стоит, играет звук самого баннера. Баннер идёт с обычной скоростью.
     */
    private suspend fun insertBanner(context: Context, base: File, cfg: BannerConfig, out: File): Boolean {
        val prep = withContext(Dispatchers.IO) {
            val baseMs = MediaMetadataRetriever().let { r ->
                try {
                    r.setDataSource(base.absolutePath)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally { r.release() }
            }
            val d = bannerDims(cfg)
            if (baseMs < 4000 || d == null) return@withContext null
            val lenMs = minOf(d.lenMs, 12_000L, baseMs / 2)
            if (lenMs < 1000) return@withContext null
            val midMs = baseMs / 2
            val frame = MediaMetadataRetriever().let { r ->
                try {
                    r.setDataSource(base.absolutePath)
                    r.getFrameAtTime(midMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                } finally { r.release() }
            } ?: return@withContext null

            // стоп-кадр чуть затемнён, а там, где идёт баннер, прозрачное окно
            val aspect = d.w.toFloat() / d.h
            val dw = minOf(W, (H * aspect).toInt()); val dh = minOf(H, (dw / aspect).toInt())
            val left = (W - dw) / 2; val top = (H - dh) / 2
            val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawBitmap(frame, Rect(0, 0, frame.width, frame.height), Rect(0, 0, W, H), Paint(Paint.FILTER_BITMAP_FLAG))
            c.drawColor(Color.argb(120, 0, 0, 0))
            val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
            c.drawRect((left + 1).toFloat(), (top + 1).toFloat(), (left + dw - 1).toFloat(), (top + dh - 1).toFloat(), clear)
            frame.recycle()
            Triple(Triple(baseMs, midMs, lenMs), d, bmp)
        } ?: return false

        val (times, d, hole) = prep
        val (baseMs, midMs, lenMs) = times
        val noAudio = ImmutableList.of<AudioProcessor>()
        val baseUri = Uri.fromFile(base)

        fun part(from: Long, to: Long): EditedMediaItem {
            val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(from).apply { if (to > 0) setEndPositionMs(to) }.build()
            return EditedMediaItem.Builder(MediaItem.Builder().setUri(baseUri).setClippingConfiguration(clip).build()).build()
        }
        val first = part(0, midMs)
        val second = part(midMs, 0)

        val bannerFx = Effects(noAudio, listOf<Effect>(
            Presentation.createForWidthAndHeight(W, H, Presentation.LAYOUT_SCALE_TO_FIT),
            OverlayEffect(ImmutableList.of<TextureOverlay>(BitmapOverlay.createStaticBitmapOverlay(hole)))
        ))
        val bannerItem = if (cfg.isVideo) {
            val clip = MediaItem.ClippingConfiguration.Builder().setEndPositionMs(lenMs).build()
            EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(cfg.file)).setClippingConfiguration(clip).build())
                .setEffects(bannerFx).build()
        } else {
            EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(cfg.file)).setMimeType(d.mime).build())
                .setDurationUs(lenMs * 1000).setFrameRate(30).setEffects(bannerFx).build()
        }

        val comp = Composition.Builder(listOf(EditedMediaItemSequence(first, bannerItem, second))).build()
        try {
            export(context, comp, out, 14_000_000)
            return true
        } catch (e: ExportException) {
            out.delete()
            return false
        }
    }

    /** Пропорции исходного видео (ширина / высота) с учётом поворота. */
    private fun sourceAspect(context: Context, uri: Uri): Float {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toFloatOrNull() ?: 0f
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toFloatOrNull() ?: 0f
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            if (w > 0f && h > 0f) w / h else 16f / 9f
        } catch (e: Exception) { 16f / 9f } finally { r.release() }
    }

    private suspend fun run(
        context: Context, uri: Uri, startSec: Double, endSec: Double,
        layout: Layout, cam: CamRect, words: List<Word>, subtitleSizePx: Int, out: File,
        focusX: Float?, srcAspect: Float, bitrate: Int
    ) {
        val item = MediaItem.Builder().setUri(uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs((startSec * 1000).toLong())
                    .setEndPositionMs((endSec * 1000).toLong())
                    .build()
            ).build()

        val noAudio = ImmutableList.of<AudioProcessor>()
        val sequences = ArrayList<EditedMediaItemSequence>()

        if (layout == Layout.FACECAM) {
            val game = EditedMediaItem.Builder(item).setEffects(
                Effects(noAudio, listOf<Effect>(
                    Presentation.createForWidthAndHeight(W, GAME_H, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)))
            ).build()
            val left = cam.x * 2 - 1
            val right = (cam.x + cam.w) * 2 - 1
            val top = 1 - cam.y * 2
            val bottom = 1 - (cam.y + cam.h) * 2
            val face = EditedMediaItem.Builder(item).setRemoveAudio(true).setEffects(
                Effects(noAudio, listOf<Effect>(
                    Crop(left, right, bottom, top),
                    Presentation.createForWidthAndHeight(W, CAM_H, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)))
            ).build()
            sequences += EditedMediaItemSequence(game)
            sequences += EditedMediaItemSequence(face)
        } else {
            val fx = ArrayList<Effect>()
            if (focusX != null) {
                // вебка на весь экран: окно 9:16 вокруг лица, а не просто по центру кадра
                val wf = (W.toFloat() / H) / srcAspect
                if (wf < 1f) {
                    val x0 = (focusX - wf / 2).coerceIn(0f, 1f - wf)
                    fx += Crop(x0 * 2 - 1, (x0 + wf) * 2 - 1, -1f, 1f)
                }
            }
            fx += Presentation.createForWidthAndHeight(W, H, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)
            val game = EditedMediaItem.Builder(item).setEffects(Effects(noAudio, fx)).build()
            sequences += EditedMediaItemSequence(game)
        }

        val finalEffects = ArrayList<Effect>()
        if (words.isNotEmpty()) {
            finalEffects += OverlayEffect(ImmutableList.of<TextureOverlay>(SubtitleOverlay(words, subtitleSizePx)))
        }

        val comp = Composition.Builder(sequences)
            .setEffects(Effects(noAudio, finalEffects))
            .apply { if (layout == Layout.FACECAM) setVideoCompositorSettings(StackSettings()) }
            .build()
        export(context, comp, out, bitrate)
    }

    private suspend fun export(context: Context, comp: Composition, out: File, bitrate: Int) =
        suspendCancellableCoroutine<Unit> { cont ->
        val encoder = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
            .build()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoder)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    if (cont.isActive) cont.resumeWithException(exportException)
                }
            })
            .build()

        out.parentFile?.mkdirs()
        transformer.start(comp, out.absolutePath)
        cont.invokeOnCancellation { transformer.cancel() }
    }
}
