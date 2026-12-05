package com.klipper.app.twitch

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Сигналы «что было круто» от самого Twitch, без разбора звука:
 *  1) клипы, которые зрители нарезали из этой записи (главный сигнал);
 *  2) скорость чата (сколько сообщений в секунду) в разных местах записи.
 * Это неофициальный веб-интерфейс Twitch: он может измениться, поэтому любая ошибка тихо даёт пустой результат,
 * а приложение переходит на анализ звука.
 */
object TwitchSignals {
    private const val CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko"
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"

    class ViewerClip(val offsetSec: Double, val durSec: Double, val views: Int, val title: String)
    class ChatPoint(val sec: Double, val perSec: Double, val laugh: Float = 0f, val hype: Float = 0f)
    class Result(val clips: List<ViewerClip>, val chat: List<ChatPoint>, val note: String, val login: String = "")

    private fun gql(query: String): JSONObject? = try {
        val c = URL("https://gql.twitch.tv/gql").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Client-ID", CLIENT_ID)
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("query", query).toString().toByteArray()) }
        if (c.responseCode !in 200..299) null
        else JSONObject(String(c.inputStream.use { it.readBytes() }))
    } catch (e: Exception) { null }

    private class VideoInfo(val login: String, val createdAt: String, val lengthSec: Double)

    private fun videoInfo(id: String): VideoInfo? {
        val v = gql("""query { video(id: "$id") { createdAt lengthSeconds owner { login } } }""")
            ?.optJSONObject("data")?.optJSONObject("video") ?: return null
        val login = v.optJSONObject("owner")?.optString("login").orEmpty()
        if (login.isEmpty()) return null
        return VideoInfo(login, v.optString("createdAt"), v.optDouble("lengthSeconds", 0.0))
    }

    // ---------- клипы зрителей ----------
    private fun clipsPage(login: String, vodId: String, filter: String, after: String?): Pair<List<ViewerClip>, String?>? {
        val afterPart = if (after != null) """, after: "$after"""" else ""
        val q = """query { user(login: "$login") { clips(first: 100$afterPart, criteria: { $filter }) {
            edges { cursor node { title viewCount durationSeconds videoOffsetSeconds video { id } } }
            pageInfo { hasNextPage } } } }"""
        val clips = gql(q)?.optJSONObject("data")?.optJSONObject("user")?.optJSONObject("clips") ?: return null
        val edges = clips.optJSONArray("edges") ?: return null
        val out = ArrayList<ViewerClip>()
        var last: String? = null
        for (i in 0 until edges.length()) {
            val e = edges.getJSONObject(i)
            last = e.optString("cursor")
            val n = e.optJSONObject("node") ?: continue
            val vid = n.optJSONObject("video")?.optString("id")
            val off = n.optDouble("videoOffsetSeconds", -1.0)
            if (vid == vodId && off >= 0)
                out += ViewerClip(off, n.optDouble("durationSeconds", 30.0), n.optInt("viewCount"), n.optString("title"))
        }
        val more = clips.optJSONObject("pageInfo")?.optBoolean("hasNextPage") == true
        return out to (if (more) last else null)
    }

    private fun viewerClips(info: VideoInfo, vodId: String): List<ViewerClip> {
        // сначала просим клипы только за время этой записи; если Twitch не принял фильтр по датам, листаем самые популярные
        val endMs = runCatching { java.time.Instant.parse(info.createdAt).toEpochMilli() }.getOrNull()
        val filters = ArrayList<String>()
        if (endMs != null) {
            val from = info.createdAt
            val to = java.time.Instant.ofEpochMilli(endMs + (info.lengthSec * 1000).toLong() + 600_000).toString()
            filters += """sort: VIEWS_DESC, startedAt: "$from", endedAt: "$to""""
        }
        filters += "sort: VIEWS_DESC, period: ALL_TIME"
        for ((fi, f) in filters.withIndex()) {
            val all = ArrayList<ViewerClip>()
            var cursor: String? = null
            var ok = false
            for (page in 0 until (if (fi == 0) 6 else 8)) {
                val (items, next) = clipsPage(info.login, vodId, f, cursor) ?: break
                ok = true
                all += items
                cursor = next ?: break
            }
            if (ok && all.isNotEmpty()) return all
        }
        return emptyList()
    }

    // ---------- скорость чата ----------
    private val LAUGH_WORDS = listOf("ахах", "хаха", "ха-ха", "ахаха", "ору", "ржу", "ржака", "лол", "lol", "kekw", "lul", "omegalul",
        "xd", "кек", "хех", "😂", "🤣", "смешно", "угар", "jebaited", "icant", "lmao")
    private val HYPE_WORDS = listOf("pog", "poggers", "wow", "вау", "ого", "огонь", "нифига", "ничего себе", "пиздец", "пипец", "капец",
        "омг", "omg", "имба", "легенда", "монстр", "holy", "clap", "hype", "ебать", "жесть", "!!!", "???", "go go", "лети", "красава", "найс", "nice")

    private fun chatAt(vodId: String, offset: Int): ChatPoint? {
        val q = """query { video(id: "$vodId") { comments(contentOffsetSeconds: $offset) {
            edges { node { contentOffsetSeconds message { fragments { text } } } } pageInfo { hasNextPage } } } }"""
        val edges = gql(q)?.optJSONObject("data")?.optJSONObject("video")?.optJSONObject("comments")
            ?.optJSONArray("edges") ?: return null
        if (edges.length() < 2) return ChatPoint(offset.toDouble(), 0.0)
        val first = edges.getJSONObject(0).optJSONObject("node")?.optDouble("contentOffsetSeconds") ?: return null
        val last = edges.getJSONObject(edges.length() - 1).optJSONObject("node")?.optDouble("contentOffsetSeconds") ?: return null
        var laugh = 0; var hype = 0
        for (i in 0 until edges.length()) {
            val frags = edges.getJSONObject(i).optJSONObject("node")?.optJSONObject("message")?.optJSONArray("fragments") ?: continue
            val sb = StringBuilder()
            for (k in 0 until frags.length()) sb.append(frags.getJSONObject(k).optString("text")).append(' ')
            val t = sb.toString().lowercase()
            if (LAUGH_WORDS.any { t.contains(it) }) laugh++
            if (HYPE_WORDS.any { t.contains(it) }) hype++
        }
        // первая страница — это ~50–100 сообщений подряд; чем быстрее они набрались, тем оживлённее чат
        val span = max(2.0, last - first)
        val n = edges.length()
        return ChatPoint((first + last) / 2, n / span, laugh.toFloat() / n, hype.toFloat() / n)
    }

    private fun chatCurve(vodId: String, durationSec: Double, isCancelled: () -> Boolean): List<ChatPoint> {
        val stepSec = max(40, (durationSec / 320).toInt())          // не больше ~320 запросов
        val offsets = (0 until durationSec.toInt() step stepSec).toList()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = offsets.map { o -> pool.submit(Callable { if (isCancelled()) null else chatAt(vodId, o) }) }
            val pts = futures.mapNotNull { runCatching { it.get() }.getOrNull() }
            // если почти все запросы провалились — Twitch закрыл этот интерфейс, чат не используем
            return if (pts.size < offsets.size / 2) emptyList() else pts.sortedBy { it.sec }
        } finally { pool.shutdownNow() }
    }

    /** Имя канала, которому принадлежит запись (нужно, чтобы запомнить вебку стримера). */
    fun channelOf(vodId: String): String = videoInfo(vodId)?.login ?: ""

    fun load(vodId: String, durationSec: Double, isCancelled: () -> Boolean): Result {
        val info = videoInfo(vodId) ?: return Result(emptyList(), emptyList(), "Не смог узнать канал записи")
        val clips = runCatching { viewerClips(info, vodId) }.getOrDefault(emptyList())
        val chat = runCatching { chatCurve(vodId, durationSec, isCancelled) }.getOrDefault(emptyList())
        return Result(clips, chat, "", info.login)
    }
}
