package com.klipper.app.speech

import android.content.Context
import android.net.Uri
import com.klipper.app.audio.AudioDecoder
import com.klipper.app.model.Word
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Офлайн-распознавание речи (Vosk). Малые модели RU/EN скачиваются один раз (~45 МБ каждая). */
class VoskManager(private val ctx: Context) {

    private fun modelName(lang: String) =
        if (lang == "en") "vosk-model-small-en-us-0.15" else "vosk-model-small-ru-0.22"

    private fun modelDir(lang: String) = File(ctx.filesDir, "vosk/${modelName(lang)}")

    fun hasModel(lang: String) = File(modelDir(lang), "am").exists()

    /** Скачивает и распаковывает модель, если её ещё нет. Вызывать не из главного потока. */
    fun ensureModel(lang: String, onProgress: (Float) -> Unit): Model {
        val dir = modelDir(lang)
        if (!hasModel(lang)) {
            val root = File(ctx.filesDir, "vosk").apply { mkdirs() }
            val tmp = File(ctx.cacheDir, "${modelName(lang)}.zip")
            val conn = URL("https://alphacephei.com/vosk/models/${modelName(lang)}.zip")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000; conn.readTimeout = 30_000
            val total = conn.contentLengthLong.coerceAtLeast(1)
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val b = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val r = input.read(b); if (r < 0) break
                        out.write(b, 0, r); done += r
                        onProgress(done.toFloat() / total * 0.9f)
                    }
                }
            }
            ZipInputStream(tmp.inputStream().buffered()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val target = File(root, e.name)
                    if (!target.canonicalPath.startsWith(root.canonicalPath)) continue // защита от zip-slip
                    if (e.isDirectory) target.mkdirs() else {
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zin.copyTo(it) }
                    }
                }
            }
            tmp.delete()
            onProgress(1f)
        }
        return Model(dir.absolutePath)
    }

    /** Слова из окна [startSec, endSec]; время слов отсчитывается от startSec. */
    fun transcribe(
        model: Model, uri: Uri, startSec: Double, endSec: Double,
        onProgress: (Double) -> Unit,
        isCancelled: () -> Boolean
    ): List<Word> {
        val words = ArrayList<Word>()
        val rec = Recognizer(model, AudioDecoder.RATE.toFloat())
        rec.setWords(true)
        fun parse(json: String) {
            val arr = JSONObject(json).optJSONArray("result") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                words += Word(o.getString("word"), o.getDouble("start"), o.getDouble("end"))
            }
        }
        try {
            var seconds = 0.0
            AudioDecoder.decode(ctx, uri, (startSec * 1e6).toLong(), (endSec * 1e6).toLong(), isCancelled) { chunk, _ ->
                if (rec.acceptWaveForm(chunk, chunk.size)) parse(rec.result)
                seconds += chunk.size / AudioDecoder.RATE.toDouble()
                onProgress((seconds / (endSec - startSec)).coerceIn(0.0, 1.0))
            }
            parse(rec.finalResult)
        } finally {
            rec.close()
        }
        return words
    }

    companion object {
        private val LAUGH = listOf("ха", "хах", "ахах", "хаха", "смешно", "лол", "ору", "ржу", "гы", "lol", "haha", "lmao", "funny", "omg", "омг", "бля", "пиздец", "нифига", "что", "wtf")
        private val CASINO = listOf("казино", "слот", "слоты", "ставка", "ставки", "casino", "slots", "bet")

        private val EXCLAIM = listOf("вау", "ого", "огого", "ничего", "нифига", "офигеть", "охренеть", "капец", "пипец", "пиздец", "боже", "господи",
            "ура", "красота", "красава", "имба", "жесть", "нет", "да ладно", "ебать", "блин", "лол", "ахах", "шок", "невероятно", "вот это",
            "wow", "omg", "holy", "no", "yes", "what", "oh", "insane", "crazy", "lets", "gg")

        /** Сколько восклицаний в речи: (0..1, количество). */
        fun exclaimScore(words: List<Word>): Pair<Double, Int> {
            if (words.isEmpty()) return 0.0 to 0
            val n = words.count { w -> val t = w.text.lowercase(); EXCLAIM.any { t.startsWith(it) } }
            return (n / 3.0).coerceIn(0.0, 1.0) to n
        }

        fun isCasino(words: List<Word>): Boolean {
            val texts = words.map { it.text.lowercase() }
            return texts.count { w -> CASINO.any { w.startsWith(it) } } >= 2
        }

        fun speechBonus(words: List<Word>, windowSec: Double, skipCasino: Boolean): Pair<Double, String> {
            if (words.isEmpty()) return 0.0 to ""
            val texts = words.map { it.text.lowercase() }
            val laugh = texts.count { w -> LAUGH.any { w.startsWith(it) } }
            val casino = texts.count { w -> CASINO.any { w.startsWith(it) } }
            val density = words.size / windowSec
            var bonus = (laugh * 0.5).coerceAtMost(2.0) + (density * 0.4).coerceAtMost(1.0)
            var reason = if (laugh > 0) "смех/реакция в речи" else "активная речь"
            if (skipCasino && casino >= 2) { bonus -= 3.0; reason = "казино (штраф)" }
            return bonus to reason
        }
    }
}
