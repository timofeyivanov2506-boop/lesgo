package com.klipper.app.analysis

import com.klipper.app.model.Moment
import com.klipper.app.model.Settings
import com.klipper.app.model.Signal
import com.klipper.app.twitch.TwitchSignals
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Собирает «интересность» каждой секунды из нескольких признаков и находит лучшие моменты.
 * Чем больше разных признаков совпало в одном месте (чат + смех + крик + клипы зрителей), тем выше момент.
 */
object MomentFinder {

    /** Слои признаков по секундам записи, значения 0..1 (клипы зрителей могут быть больше). */
    class Layers(val n: Int) {
        val clips = DoubleArray(n)
        val chatRate = DoubleArray(n)
        val chatHype = DoubleArray(n)
        val laughChat = DoubleArray(n)
        val laughAudio = DoubleArray(n)
        val scream = DoubleArray(n)
        val loud = DoubleArray(n)
        val exclaim = DoubleArray(n)
        var clipList: List<TwitchSignals.ViewerClip> = emptyList()
    }

    private fun bump(a: DoubleArray, center: Int, half: Int, h: Double, add: Boolean = false) {
        if (h <= 0.0) return
        for (d in -half..half) {
            val i = center + d
            if (i !in a.indices) continue
            val v = h * (1.0 - abs(d) / (half + 1.0))
            a[i] = if (add) a[i] + v else max(a[i], v)
        }
    }

    /** Клипы зрителей и чат (из Twitch). */
    fun addTwitch(l: Layers, sig: TwitchSignals.Result) {
        l.clipList = sig.clips
        // клипы зрителей: чем больше просмотров и чем больше людей нарезали одно и то же место, тем выше
        for (c in sig.clips) {
            val peak = (c.offsetSec + c.durSec * 0.5).toInt()
            bump(l.clips, peak, 20, 0.35 + ln(1.0 + c.views) / 6.0, add = true)
        }
        if (sig.chat.size >= 8) {
            val rates = sig.chat.map { it.perSec }.sorted()
            val med = rates[rates.size / 2]
            val mad = sig.chat.map { abs(it.perSec - med) }.sorted()[sig.chat.size / 2] * 1.4826 + 0.05
            val laughBase = sig.chat.map { it.laugh.toDouble() }.sorted()[sig.chat.size / 2]
            val hypeBase = sig.chat.map { it.hype.toDouble() }.sorted()[sig.chat.size / 2]
            val half = max(20, ((sig.chat.getOrNull(1)?.sec ?: 40.0) - sig.chat[0].sec).toInt() / 2 + 10)
            for (p in sig.chat) {
                val c = p.sec.toInt()
                bump(l.chatRate, c, half, ((p.perSec - med) / mad / 5.0).coerceIn(0.0, 1.0))
                bump(l.laughChat, c, half, ((p.laugh - laughBase) / 0.25).coerceIn(0.0, 1.0))
                bump(l.chatHype, c, half, ((p.hype - hypeBase) / 0.25).coerceIn(0.0, 1.0))
            }
        }
    }

    /** Признаки звука для куска записи, который начинается на [baseSec] секунде записи. */
    fun addAudio(l: Layers, f: AudioFeatures.Result, baseSec: Double) {
        for (i in 0 until f.seconds) {
            val t = (baseSec + i).toInt()
            if (t !in 0 until l.n) continue
            l.loud[t] = max(l.loud[t], f.loud[i])
            l.scream[t] = max(l.scream[t], f.scream[i])
            l.laughAudio[t] = max(l.laughAudio[t], f.laugh[i])
        }
    }

    private fun skipRange(durationSec: Double, s: Settings): IntRange {
        val long = durationSec >= 1800
        val from = if (long) s.skipStartSeconds else 0
        val to = durationSec.toInt() - (if (long) s.skipEndSeconds else 0)
        return from..to
    }

    fun gapFor(durationSec: Double, s: Settings) =
        max(if (durationSec >= 1800) s.minGapSeconds else s.minClipSeconds / 2, s.maxClipSeconds).toDouble()

    /**
     * Лучшие моменты по выбранным признакам, по убыванию оценки.
     * @param exclude середины уже сделанных клипов: рядом с ними новых моментов не будет
     */
    fun rank(l: Layers, s: Settings, durationSec: Double, signals: Set<Signal>, exclude: List<Double>, limit: Int): List<Moment> {
        val n = l.n
        val gap = gapFor(durationSec, s)
        val skip = skipRange(durationSec, s)
        val useClips = Signal.VIEWER_CLIPS in signals
        val useChat = Signal.CHAT in signals
        val useLaugh = Signal.LAUGH in signals
        val useScream = Signal.SCREAM in signals
        val useLoud = Signal.LOUD in signals
        val useExclaim = Signal.EXCLAIM in signals

        val total = DoubleArray(n)
        val kinds = IntArray(n)
        for (i in 0 until n) {
            var t = 0.0; var k = 0
            fun add(v: Double, w: Double, minForAgreement: Double = 0.3) { t += v * w; if (v >= minForAgreement) k++ }
            if (useClips) add(l.clips[i].coerceAtMost(1.5), Signal.VIEWER_CLIPS.weight)
            if (i in skip) {
                if (useChat) add(max(l.chatRate[i], l.chatHype[i] * 0.9), Signal.CHAT.weight)
                if (useLaugh) add(max(l.laughChat[i], l.laughAudio[i] * 0.85), Signal.LAUGH.weight)
                if (useScream) add(l.scream[i], Signal.SCREAM.weight)
                if (useLoud) add(l.loud[i], Signal.LOUD.weight)
                if (useExclaim) add(l.exclaim[i], Signal.EXCLAIM.weight)
            }
            // несколько разных признаков в одном месте: это точно не случайность
            val bonus = 1.0 + 0.22 * (min(k, 4) - 1).coerceAtLeast(0)
            total[i] = t * bonus
            kinds[i] = k
        }

        val order = (0 until n).filter { total[it] > 0.12 }.sortedByDescending { total[it] }
        val picked = ArrayList<Int>()
        for (sec in order) {
            if (picked.size >= limit) break
            if (picked.any { abs(it - sec) < gap }) continue
            if (exclude.any { abs(it - sec) < gap }) continue
            picked += sec
        }

        val minLen = s.minClipSeconds.toDouble()
        val maxLen = max(s.maxClipSeconds.toDouble(), minLen)
        return picked.map { sec ->
            val tags = ArrayList<String>()
            val near = l.clipList.filter { abs((it.offsetSec + it.durSec * 0.5) - sec) <= 30 }
            if (useClips && near.isNotEmpty()) tags += "клипы зрителей (${near.size}, до ${near.maxOf { it.views }} просм.)"
            if (useLaugh && max(l.laughChat[sec], l.laughAudio[sec] * 0.85) >= 0.3) tags += "смех"
            if (useChat && max(l.chatRate[sec], l.chatHype[sec] * 0.9) >= 0.3) tags += "реакция чата"
            if (useScream && l.scream[sec] >= 0.3) tags += "крик"
            if (useLoud && l.loud[sec] >= 0.3) tags += "громкий момент"
            if (useExclaim && l.exclaim[sec] >= 0.3) tags += "восклицания"
            if (tags.isEmpty()) tags += "интересный момент"

            // окно клипа: если зрители нарезали это место, берём их границы, иначе чуть раньше пика
            var st: Double; var en: Double
            if (useClips && near.isNotEmpty()) {
                st = near.minOf { it.offsetSec } - 4.0
                en = near.maxOf { it.offsetSec + it.durSec } + 2.0
            } else {
                st = sec - 0.65 * minLen
                en = st + (minLen + maxLen) / 2
            }
            val len = (en - st).coerceIn(minLen, maxLen)
            val mid = if (useClips && near.isNotEmpty()) sec.toDouble() else (st + en) / 2
            st = mid - len * 0.5
            if (!(useClips && near.isNotEmpty())) st = sec - 0.65 * len
            st = st.coerceIn(0.0, max(0.0, durationSec - len))
            en = min(durationSec, st + len)
            Moment(sec.toDouble(), total[sec] * 4.0, tags.joinToString(" + "), emptyList(), st, en, tags)
        }
    }

    /** Добавляет восклицания из речи к слою и пересчитывает оценку одного момента. */
    fun withExclaim(m: Moment, exclaim: Double, weight: Double): Moment {
        if (exclaim <= 0.0) return m
        val tags = if ("восклицания" in m.tags) m.tags else (m.tags.filter { it != "интересный момент" } + "восклицания")
        return m.copy(score = m.score + exclaim * weight * 4.0, tags = tags, reason = tags.joinToString(" + "))
    }
}
