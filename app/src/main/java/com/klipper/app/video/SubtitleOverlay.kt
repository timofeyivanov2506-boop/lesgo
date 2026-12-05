package com.klipper.app.video

import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.TextOverlay
import com.klipper.app.model.Word

/** Субтитры по 1–3 слова, как в TikTok. Время слов — от начала клипа. */
class SubtitleOverlay(words: List<Word>, private val sizePx: Int) : TextOverlay() {

    private data class Phrase(val text: String, val from: Double, val to: Double)

    private val phrases: List<Phrase>
    private val settings: OverlaySettings = OverlaySettings.Builder()
        .setBackgroundFrameAnchor(0f, -0.45f)
        .build()

    init {
        val out = ArrayList<Phrase>()
        var cur = ArrayList<Word>()
        fun flush() {
            if (cur.isEmpty()) return
            out += Phrase(cur.joinToString(" ") { it.text }.uppercase(), cur.first().startSec, cur.last().endSec + 0.15)
            cur = ArrayList()
        }
        for (w in words) {
            if (cur.isNotEmpty() && (cur.size >= 3 || w.startSec - cur.last().endSec > 0.6)) flush()
            cur += w
        }
        flush()
        phrases = out
    }

    override fun getText(presentationTimeUs: Long): SpannableString {
        val t = presentationTimeUs / 1e6
        val p = phrases.firstOrNull { t >= it.from && t <= it.to }
        val s = SpannableString(p?.text ?: " ")
        if (p != null) {
            val e = s.length
            s.setSpan(AbsoluteSizeSpan(sizePx, false), 0, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(ForegroundColorSpan(Color.WHITE), 0, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(StyleSpan(Typeface.BOLD), 0, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(BackgroundColorSpan(Color.argb(150, 0, 0, 0)), 0, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings
}
