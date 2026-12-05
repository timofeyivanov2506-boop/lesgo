package com.klipper.app.twitch

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Скачивание публичных записей Twitch (VOD) по ссылке: токен через веб-API Twitch → HLS-плейлист → сегменты.
 * Это неофициальный интерфейс (им пользуются сайт, streamlink, yt-dlp): Twitch может изменить его в любой момент.
 */
object TwitchVod {
    private const val CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko" // публичный id веб-плеера Twitch
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"

    data class Segment(val url: String, val startSec: Double, val durSec: Double)

    class Resolved(val id: String, val audio: List<Segment>, val video: List<Segment>) {
        val durationSec: Double get() = audio.lastOrNull()?.let { it.startSec + it.durSec } ?: 0.0
    }

    fun parseId(text: String): String? {
        val t = text.trim()
        Regex("""(?:videos?|v)/(\d{6,})""").find(t)?.let { return it.groupValues[1] }
        Regex("""^\d{6,}$""").find(t)?.let { return it.value }
        return null
    }

    // ---------- сеть ----------
    private fun http(url: String, post: String? = null, retries: Int = 3): ByteArray {
        var last: Exception? = null
        repeat(retries) { attempt ->
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Client-ID", CLIENT_ID)
                if (post != null) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(post.toByteArray()) }
                }
                if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                return c.inputStream.use { it.readBytes() }
            } catch (e: Exception) {
                last = e
                if (e.message?.startsWith("HTTP 4") == true && e.message != "HTTP 429") throw e // 403/404 повторять бессмысленно
                Thread.sleep(500L * (attempt + 1))
            }
        }
        throw last ?: IOException("сеть недоступна")
    }

    private fun token(id: String, playerType: String): Pair<String, String>? {
        val q = "query PlaybackAccessToken_Template(\$vodID: ID!, \$playerType: String!) { " +
            "videoPlaybackAccessToken(id: \$vodID, params: {platform: \"web\", playerBackend: \"mediaplayer\", playerType: \$playerType}) " +
            "{ value signature } }"
        val body = JSONObject().put("operationName", "PlaybackAccessToken_Template").put("query", q)
            .put("variables", JSONObject().put("vodID", id).put("playerType", playerType)).toString()
        val j = JSONObject(String(http("https://gql.twitch.tv/gql", body)))
        val t = j.optJSONObject("data")?.optJSONObject("videoPlaybackAccessToken") ?: return null
        return t.getString("value") to t.getString("signature")
    }

    // ---------- плейлисты ----------
    private fun parseMedia(text: String, base: String): List<Segment> {
        val out = ArrayList<Segment>()
        var dur = 0.0; var t = 0.0
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXTINF:")) dur = l.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0
            else if (l.isNotEmpty() && !l.startsWith("#")) {
                out += Segment(URL(URL(base), l).toString(), t, dur); t += dur
            }
        }
        return out
    }

    fun resolve(link: String): Resolved {
        val id = parseId(link) ?: throw IOException("Не вижу номер записи в ссылке. Нужна ссылка вида twitch.tv/videos/123456789")
        val (tok, sig) = token(id, "site") ?: token(id, "embed")
            ?: throw IOException("Запись не найдена или удалена")
        val usher = "https://usher.ttvnw.net/vod/$id.m3u8?sig=${URLEncoder.encode(sig, "UTF-8")}" +
            "&token=${URLEncoder.encode(tok, "UTF-8")}&allow_source=true&allow_audio_only=true&platform=web" +
            "&player_backend=mediaplayer&playlist_include_framerate=true&supported_codecs=h264&p=${(100000..999999).random()}"
        val master = try { String(http(usher)) } catch (e: IOException) {
            throw IOException("Twitch не отдал запись (${e.message}). Возможно, она только для подписчиков, удалена или недоступна в твоём регионе")
        }

        // варианты качества из мастер-плейлиста
        data class Variant(val url: String, val height: Int, val fps: Int, val bandwidth: Long, val source: Boolean, val audioOnly: Boolean)
        val variants = ArrayList<Variant>()
        var info: String? = null
        var name = ""
        for (raw in master.lines()) {
            val l = raw.trim()
            if (l.startsWith("#EXT-X-MEDIA:")) {
                // имя группы качества, например "1080p60 (source)" или "chunked"
                name = Regex("""NAME="([^"]*)"""").find(l)?.groupValues?.get(1).orEmpty()
            } else if (l.startsWith("#EXT-X-STREAM-INF:")) info = l
            else if (l.isNotEmpty() && !l.startsWith("#") && info != null) {
                val audioOnly = info.contains("audio_only") || !info.contains("RESOLUTION=")
                val h = Regex("""RESOLUTION=\d+x(\d+)""").find(info)?.groupValues?.get(1)?.toInt() ?: 0
                val fps = Regex("""FRAME-RATE=([\d.]+)""").find(info)?.groupValues?.get(1)?.toDoubleOrNull()?.let { Math.round(it).toInt() } ?: 30
                val bw = Regex("""BANDWIDTH=(\d+)""").find(info)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val src = name.contains("source", true) || name.contains("chunked", true) || info.contains("chunked")
                variants += Variant(URL(URL(usher), l).toString(), h, fps, bw, src, audioOnly)
                info = null
            }
        }
        val audioV = variants.firstOrNull { it.audioOnly }
        val videos = variants.filter { !it.audioOnly }
        // берём лучшее качество, которое отдаёт Twitch для этой записи: по высоте, затем по частоте кадров, затем по битрейту
        // (обычно это исходное качество стримера, например 1080p60)
        val videoV = videos.maxWithOrNull(
            compareBy<Variant>({ it.height }, { it.fps }, { it.bandwidth }, { if (it.source) 1 else 0 })
        ) ?: throw IOException("В записи нет видеопотока")

        val video = parseMedia(String(http(videoV.url)), videoV.url)
        val audio = if (audioV != null) parseMedia(String(http(audioV.url)), audioV.url) else video
        if (video.isEmpty()) throw IOException("Плейлист записи пустой")
        return Resolved(id, audio, video)
    }

    // ---------- скачивание ----------
    private fun fetchSegments(segs: List<Segment>, out: File, isCancelled: () -> Boolean, onProgress: (Float) -> Unit) {
        val pool = Executors.newFixedThreadPool(6)
        try {
            out.parentFile?.mkdirs()
            out.outputStream().buffered().use { o ->
                var done = 0
                for (batch in segs.chunked(6)) {
                    if (isCancelled()) return
                    val futures = batch.map { s -> pool.submit(Callable { http(s.url, retries = 4) }) }
                    for (f in futures) o.write(f.get())
                    done += batch.size
                    onProgress(done.toFloat() / segs.size)
                }
            }
        } finally { pool.shutdownNow() }
    }

    /** Весь звук записи одним файлом (маленький: ~1 МБ на 1 минуту). Нужен для поиска моментов и распознавания речи. */
    fun downloadAudio(ctx: Context, r: Resolved, isCancelled: () -> Boolean, onProgress: (Float) -> Unit): File {
        val f = File(ctx.cacheDir, "vod_${r.id}_audio.ts")
        if (f.exists() && f.length() > 0) { onProgress(1f); return f }
        fetchSegments(r.audio, f, isCancelled, onProgress)
        if (isCancelled()) f.delete()
        return f
    }

    class Piece(val file: File, val offsetSec: Double, val baseSec: Double = 0.0)

    /** Только нужный кусок видео. offsetSec — где внутри файла начинается запрошенный момент. */
    fun downloadVideoRange(ctx: Context, r: Resolved, startSec: Double, endSec: Double, name: String, isCancelled: () -> Boolean): Piece {
        val segs = r.video.filter { it.startSec + it.durSec > startSec && it.startSec < endSec }
        if (segs.isEmpty()) throw IOException("Нет сегментов для $startSec–$endSec")
        val f = File(ctx.cacheDir, "vod_${r.id}_$name.ts")
        fetchSegments(segs, f, isCancelled) {}
        return Piece(f, startSec - segs.first().startSec, segs.first().startSec)
    }

    /** Только нужный кусок звука (маленький и быстрый). baseSec — какому времени записи соответствует начало файла. */
    fun downloadAudioRange(ctx: Context, r: Resolved, startSec: Double, endSec: Double, name: String, isCancelled: () -> Boolean): Piece {
        val segs = r.audio.filter { it.startSec + it.durSec > startSec && it.startSec < endSec }
        if (segs.isEmpty()) throw IOException("Нет звука для $startSec–$endSec")
        val f = File(ctx.cacheDir, "vod_${r.id}_$name.ts")
        fetchSegments(segs, f, isCancelled) {}
        return Piece(f, startSec - segs.first().startSec, segs.first().startSec)
    }

    fun uriOf(f: File): Uri = Uri.fromFile(f)
}
