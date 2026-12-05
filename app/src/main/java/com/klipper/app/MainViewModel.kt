package com.klipper.app

import android.app.Application
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.klipper.app.analysis.AudioFeatures
import com.klipper.app.analysis.MomentFinder
import com.klipper.app.export.Exporter
import com.klipper.app.model.BannerConfig
import com.klipper.app.model.CamRect
import com.klipper.app.model.ClipItem
import com.klipper.app.model.Layout
import com.klipper.app.model.Moment
import com.klipper.app.model.Settings
import com.klipper.app.model.Signal
import com.klipper.app.model.Word
import com.klipper.app.speech.VoskManager
import com.klipper.app.twitch.TwitchSignals
import com.klipper.app.twitch.TwitchVod
import com.klipper.app.video.ClipRenderer
import com.klipper.app.video.FaceCamLocator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.vosk.Model
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class Phase { IDLE, RUNNING, DONE }

data class UiState(
    val tab: Int = 0,
    val videoUri: Uri? = null,
    val videoName: String = "",
    val bannerName: String = "",
    val link: String = "",
    val settings: Settings = Settings(),
    val phase: Phase = Phase.IDLE,
    val progress: Float = 0f,
    val status: String = "",
    val clips: List<ClipItem> = emptyList(),
    val replacing: Set<Long> = emptySet(),
    val replaceStatus: String = "",
    val zipUri: Uri? = null,
    val notes: List<String> = emptyList(),
    val error: String? = null,
    val message: String? = null
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("klipper", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState(settings = loadSettings(), bannerName = prefs.getString("ban_name", "") ?: ""))
    val state: StateFlow<UiState> = _state
    private var job: Job? = null
    private var nextId = 1L

    // Что помним о текущем стриме, чтобы заменять клипы без повторов.
    private class AudioCover(val uri: Uri, val baseSec: Double, val fromSec: Double, val toSec: Double)
    private class Session(
        val key: String, val localUri: Uri?, val vod: TwitchVod.Resolved?, val dur: Double,
        var pool: List<Moment>, val used: MutableList<Double>
    ) {
        var cam: CamRect? = null
        var layout: Layout? = null
    }
    private var session: Session? = null

    // ---------- настройки ----------
    private fun loadSettings(): Settings {
        val d = Settings()
        val sig = prefs.getString("signals", null)?.split(",")
            ?.mapNotNull { runCatching { Signal.valueOf(it) }.getOrNull() }?.toSet()
        return Settings(
            clips = prefs.getInt("clips", d.clips),
            minClipSeconds = prefs.getInt("minclip", d.minClipSeconds),
            maxClipSeconds = prefs.getInt("maxclip", d.maxClipSeconds),
            signals = if (sig.isNullOrEmpty()) d.signals else sig,
            deepSearch = prefs.getBoolean("deep", d.deepSearch),
            avoidRepeats = prefs.getBoolean("norepeat", d.avoidRepeats),
            skipCasino = prefs.getBoolean("casino", d.skipCasino),
            subtitles = prefs.getBoolean("subs", d.subtitles),
            language = prefs.getString("lang", d.language) ?: d.language,
            layout = runCatching { Layout.valueOf(prefs.getString("layout", d.layout.name)!!) }.getOrDefault(d.layout),
            subtitleSize = prefs.getInt("subsize", d.subtitleSize),
            bannerPath = prefs.getString("ban_path", d.bannerPath) ?: d.bannerPath,
            bannerIsVideo = prefs.getBoolean("ban_vid", d.bannerIsVideo),
            bannerEnabled = prefs.getBoolean("ban_on", d.bannerEnabled),
            bannerPause = true,
            bannerImageSeconds = prefs.getInt("ban_sec", d.bannerImageSeconds)
        )
    }

    fun updateSettings(f: (Settings) -> Settings) {
        _state.update { it.copy(settings = f(it.settings)) }
        val s = _state.value.settings
        prefs.edit().putInt("clips", s.clips).putInt("minclip", s.minClipSeconds).putInt("maxclip", s.maxClipSeconds)
            .putString("signals", s.signals.joinToString(",") { it.name })
            .putBoolean("deep", s.deepSearch).putBoolean("norepeat", s.avoidRepeats).putBoolean("casino", s.skipCasino)
            .putBoolean("subs", s.subtitles).putString("lang", s.language).putString("layout", s.layout.name).putInt("subsize", s.subtitleSize)
            .putString("ban_path", s.bannerPath).putBoolean("ban_vid", s.bannerIsVideo).putBoolean("ban_on", s.bannerEnabled)
            .putInt("ban_sec", s.bannerImageSeconds).apply()
    }

    fun setTab(i: Int) { _state.update { it.copy(tab = i) } }
    fun clearMessage() { _state.update { it.copy(message = null) } }
    private fun toast(text: String) { _state.update { it.copy(message = text) } }

    /** Баннер: копируем выбранный файл внутрь приложения (картинка или видео), чтобы он не пропал. */
    fun setBanner(uri: Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val mime = ctx.contentResolver.getType(uri) ?: ""
                    val isVideo = mime.startsWith("video/")
                    if (!isVideo && !mime.startsWith("image/")) error("нужна картинка или видео")
                    var name = "баннер"
                    ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (i >= 0 && c.moveToFirst()) name = c.getString(i)
                    }
                    ctx.filesDir.listFiles { f -> f.name.startsWith("banner_") }?.forEach { it.delete() }
                    val dest = File(ctx.filesDir, "banner_${System.currentTimeMillis()}." + (if (isVideo) "mp4" else "img"))
                    ctx.contentResolver.openInputStream(uri)!!.use { i -> dest.outputStream().use { o -> i.copyTo(o) } }
                    Triple(dest, isVideo, name)
                }
            }
            res.onSuccess { (f, v, n) ->
                prefs.edit().putString("ban_name", n).apply()
                updateSettings { it.copy(bannerEnabled = true, bannerPath = f.absolutePath, bannerIsVideo = v) }
                _state.update { it.copy(bannerName = n, error = null) }
            }.onFailure { e -> _state.update { it.copy(error = "Баннер: ${e.message}") } }
        }
    }

    fun removeBanner() {
        val path = _state.value.settings.bannerPath
        if (path.isNotEmpty()) File(path).delete()
        prefs.edit().remove("ban_name").apply()
        updateSettings { it.copy(bannerEnabled = false, bannerPath = "", bannerIsVideo = false) }
        _state.update { it.copy(bannerName = "") }
    }

    fun setVideo(uri: Uri) {
        val ctx = getApplication<Application>()
        var name = "видео"
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) name = c.getString(i)
        }
        _state.update { it.copy(videoUri = uri, videoName = name, error = null) }
    }

    fun setLink(text: String) { _state.update { it.copy(link = text, error = null) } }

    fun cancel() { job?.cancel() }

    // ---------- история: что уже было в клипах ----------
    private fun loadUsed(key: String): List<Double> =
        (prefs.getString("used_$key", "") ?: "").split(",").mapNotNull { it.toDoubleOrNull() }

    private fun saveUsed(key: String, list: List<Double>) {
        prefs.edit().putString("used_$key", list.takeLast(400).joinToString(",")).apply()
    }

    fun clearHistory() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("used_") }.forEach { e.remove(it) }
        e.apply()
        session?.used?.clear()
        toast("История очищена: прошлые моменты снова могут попасть в клипы")
    }

    // ---------- запуск ----------
    fun start() {
        val uri = _state.value.videoUri
        val link = _state.value.link.trim()
        if (uri == null && link.isEmpty()) return
        if (_state.value.phase == Phase.RUNNING || _state.value.replacing.isNotEmpty()) return
        session = null
        _state.update {
            it.copy(phase = Phase.RUNNING, progress = 0f, status = "Начинаю…", clips = emptyList(), zipUri = null,
                error = null, notes = emptyList(), replacing = emptySet())
        }
        val ctx = getApplication<Application>()
        ProcessingService.start(ctx)
        job = viewModelScope.launch {
            try {
                process(ctx, uri, link, _state.value.settings)
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = Phase.IDLE, status = "Остановлено") }
            } catch (e: Throwable) {
                _state.update { it.copy(phase = Phase.IDLE, error = "Ошибка: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                ProcessingService.stop(ctx)
            }
        }
    }

    private fun status(text: String, p: Float? = null) =
        _state.update { it.copy(status = text, progress = p ?: it.progress) }

    private fun note(text: String) = _state.update { it.copy(notes = it.notes + text) }

    private fun mediaDuration(ctx: Context, uri: Uri): Double {
        val m = MediaMetadataRetriever()
        return try {
            m.setDataSource(ctx, uri)
            (m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
        } finally { m.release() }
    }

    private suspend fun openModel(ctx: Context, vosk: VoskManager, s: Settings, need: Boolean): Model? {
        if (!need) return null
        return try {
            withContext(Dispatchers.IO) {
                if (!vosk.hasModel(s.language)) status("Скачиваю модель речи (один раз, ~45 МБ)…")
                vosk.ensureModel(s.language) { p -> _state.update { it.copy(progress = 0.4f + p * 0.05f) } }
            }
        } catch (e: Exception) {
            note("Распознавание речи недоступно (${e.message}). Клипы будут без субтитров, восклицания не учитываются.")
            null
        }
    }

    private suspend fun process(ctx: Context, localUri: Uri?, link: String, s: Settings) {
        // 0. источник: ссылка Twitch (приоритет) или файл
        val vod: TwitchVod.Resolved? = if (link.isNotEmpty()) {
            status("Подключаюсь к Twitch…", 0.01f)
            withContext(Dispatchers.IO) { TwitchVod.resolve(link) }
        } else null
        val dur = vod?.durationSec ?: withContext(Dispatchers.IO) { mediaDuration(ctx, localUri!!) }
        require(dur > 10) { "Не удалось прочитать видео (или оно короче 10 секунд)" }
        val key = if (vod != null) "vod_${vod.id}" else "file_${localUri.toString().hashCode()}"

        val used = ArrayList<Double>()
        if (s.avoidRepeats) used += loadUsed(key)
        if (used.isNotEmpty()) note("Не повторяю моменты из прошлых клипов по этому стриму: ${used.size}.")

        val eff = s.signals.toMutableSet()
        val layers = MomentFinder.Layers(dur.toInt() + 2)
        val gap = MomentFinder.gapFor(dur, s)
        val tmp = ArrayList<File>()
        val cover = ArrayList<AudioCover>()

        // 1. Twitch: клипы зрителей и чат (секунды)
        if (vod != null && eff.any { it.fromTwitch }) {
            status("Смотрю клипы зрителей и чат…", 0.04f)
            val r = withContext(Dispatchers.IO) { TwitchSignals.load(vod.id, dur) { !isActive } }
            currentCoroutineContext().ensureActive()
            MomentFinder.addTwitch(layers, r)
            note("Twitch: клипов зрителей ${r.clips.size}, замеров чата ${r.chat.size}.")
        }
        val pre = if (vod != null) MomentFinder.rank(layers, s, dur, eff, used, max(18, s.clips * 3)) else emptyList()
        var deep = s.deepSearch
        if (vod != null && pre.size < 3) {
            // Twitch почти ничего не отдал: слушаем весь звук (дольше), включая громкость, крики и смех
            note("Клипов зрителей и чата мало, поэтому слушаю звук всей записи (это дольше).")
            eff += setOf(Signal.LOUD, Signal.SCREAM, Signal.LAUGH)
            deep = true
        }
        val needFeatures = Signal.SCREAM in eff || Signal.LOUD in eff || (Signal.LAUGH in eff && (vod == null || deep))
        val needSpeech = Signal.EXCLAIM in eff

        // 2. звук: весь (файл на телефоне или глубокий поиск) или только вокруг находок Twitch
        try {
            if (vod == null) {
                if (needFeatures) {
                    status("Слушаю звук…", 0.1f)
                    val f = withContext(Dispatchers.Default) {
                        AudioFeatures.analyze(ctx, localUri!!, { !isActive }, { p ->
                            _state.update { it.copy(progress = 0.1f + p * 0.3f, status = "Слушаю звук… ${(p * 100).toInt()}%") }
                        }, dur)
                    }
                    MomentFinder.addAudio(layers, f, 0.0)
                }
                cover += AudioCover(localUri!!, 0.0, 0.0, dur)
            } else if (deep && (needFeatures || needSpeech)) {
                status("Скачиваю звук записи…", 0.06f)
                val audio = withContext(Dispatchers.IO) {
                    TwitchVod.downloadAudio(ctx, vod, { !isActive }) { p ->
                        _state.update { it.copy(progress = 0.06f + p * 0.14f, status = "Скачиваю звук записи… ${(p * 100).toInt()}%") }
                    }
                }
                currentCoroutineContext().ensureActive()
                tmp += audio
                val u = TwitchVod.uriOf(audio)
                if (needFeatures) {
                    val f = withContext(Dispatchers.Default) {
                        AudioFeatures.analyze(ctx, u, { !isActive }, { p ->
                            _state.update { it.copy(progress = 0.2f + p * 0.2f, status = "Слушаю звук… ${(p * 100).toInt()}%") }
                        }, dur)
                    }
                    MomentFinder.addAudio(layers, f, 0.0)
                }
                cover += AudioCover(u, 0.0, 0.0, dur)
            } else if (needFeatures || needSpeech) {
                val wins = ArrayList<Pair<Double, Double>>()
                for (m in pre.sortedBy { it.peakSec }) {
                    val a = max(0.0, m.peakSec - 50); val b = min(dur, m.peakSec + 50)
                    if (wins.isNotEmpty() && a <= wins.last().second + 10) wins[wins.size - 1] = wins.last().first to max(wins.last().second, b)
                    else wins += a to b
                }
                for ((i, w) in wins.withIndex()) {
                    status("Слушаю звук возле находок ${i + 1}/${wins.size}…", 0.08f + 0.3f * i / wins.size)
                    val piece = withContext(Dispatchers.IO) {
                        TwitchVod.downloadAudioRange(ctx, vod, w.first, w.second, "a$i") { !isActive }
                    }
                    tmp += piece.file
                    val u = TwitchVod.uriOf(piece.file)
                    if (needFeatures) {
                        val f = withContext(Dispatchers.Default) { AudioFeatures.analyze(ctx, u, { !isActive }) }
                        MomentFinder.addAudio(layers, f, piece.baseSec)
                    }
                    cover += AudioCover(u, piece.baseSec, w.first, w.second)
                }
            }
            currentCoroutineContext().ensureActive()

            // 3. рейтинг моментов по всем выбранным признакам
            var ranked = MomentFinder.rank(layers, s, dur, eff, used, max(60, s.clips * 6))
            require(ranked.isNotEmpty()) { "Не нашёл интересных моментов. Включи больше признаков во вкладке «Поиск»." }

            // 4. восклицания: слушаем речь вокруг лучших кандидатов
            val vosk = VoskManager(ctx)
            val model = openModel(ctx, vosk, s, needSpeech || s.subtitles)
            try {
                if (needSpeech && model != null && cover.isNotEmpty()) {
                    val top = min(ranked.size, max(s.clips * 2, 12))
                    val boosted = ArrayList<Moment>()
                    for (i in 0 until top) {
                        val m = ranked[i]
                        val c = cover.firstOrNull { m.peakSec - 10 >= it.fromSec - 1 && m.peakSec + 10 <= it.toSec + 1 }
                        if (c == null) { boosted += m; continue }
                        status("Слушаю речь ${i + 1}/$top…", 0.4f + 0.2f * i / top)
                        val ft = m.peakSec - c.baseSec
                        val words = withContext(Dispatchers.Default) {
                            vosk.transcribe(model, c.uri, max(0.0, ft - 10), ft + 10, {}) { !isActive }
                        }
                        val (ex, _) = VoskManager.exclaimScore(words)
                        var mm = MomentFinder.withExclaim(m, ex, Signal.EXCLAIM.weight)
                        if (s.skipCasino && VoskManager.isCasino(words)) mm = mm.copy(score = mm.score - 3.0)
                        boosted += mm
                    }
                    ranked = (boosted + ranked.drop(top)).filter { it.score > 0.0 }.sortedByDescending { it.score }
                }
                tmp.forEach { it.delete() }
                tmp.clear()

                val sess = Session(key, localUri, vod, dur, ranked, used)
                session = sess
                val picked = pickNew(sess, s.clips, gap)
                require(picked.isNotEmpty()) { "Не нашёл интересных моментов" }
                if (picked.size < s.clips) note("Интересных моментов нашлось меньше, чем просили: ${picked.size} из ${s.clips}. Слабые не добавляю.")

                File(ctx.filesDir, "clips").apply { deleteRecursively(); mkdirs() }
                val items = renderMoments(ctx, sess, picked, model, s) { text, p -> status(text, p) }
                sess.used += items.map { it.peakSec }
                saveUsed(key, sess.used)
                _state.update {
                    it.copy(phase = Phase.DONE, progress = 1f, status = "Готово: ${items.size} клипов", clips = items, tab = 1)
                }
            } finally {
                model?.close()
            }
        } finally {
            tmp.forEach { it.delete() }
        }
    }

    /** Лучшие моменты, которых ещё не было (ни в клипах, ни среди отклонённых). */
    private fun pickNew(sess: Session, count: Int, gap: Double): List<Moment> {
        val out = ArrayList<Moment>()
        for (m in sess.pool.sortedByDescending { it.score }) {
            if (out.size >= count) break
            if (m.score <= 0.0) continue
            if (sess.used.any { abs(it - m.peakSec) < gap }) continue
            if (out.any { abs(it.peakSec - m.peakSec) < gap }) continue
            out += m
        }
        return out.sortedBy { it.peakSec }
    }

    /** Скачивает куски, делает субтитры, ищет вебку и монтирует клипы. */
    private suspend fun renderMoments(
        ctx: Context, sess: Session, ms: List<Moment>, model: Model?, s: Settings, report: (String, Float) -> Unit
    ): List<ClipItem> {
        val vosk = VoskManager(ctx)
        val dir = File(ctx.filesDir, "clips").apply { mkdirs() }
        val tag = System.nanoTime()
        val vod = sess.vod
        class Job1(val m: Moment, val src: Uri, val from: Double, val to: Double, val temp: File?)

        // 1. исходники и субтитры
        val sem = Semaphore(3)
        val finished = AtomicInteger(0)
        report("Готовлю моменты 0/${ms.size}…", 0.45f)
        val jobs: List<Job1> = coroutineScope {
            ms.mapIndexed { i, m ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val st = m.startSec; val en = m.endSec
                        var words: List<Word> = emptyList()
                        val job: Job1
                        if (vod != null) {
                            val piece = TwitchVod.downloadVideoRange(ctx, vod, st, en, "c${tag}_$i") { !isActive }
                            val u = TwitchVod.uriOf(piece.file)
                            if (model != null && s.subtitles) {
                                words = withContext(Dispatchers.Default) {
                                    vosk.transcribe(model, u, piece.offsetSec, piece.offsetSec + (en - st), {}) { !isActive }
                                }
                            }
                            job = Job1(m.copy(words = words), u, piece.offsetSec, piece.offsetSec + (en - st), piece.file)
                        } else {
                            val u = sess.localUri!!
                            if (model != null && s.subtitles) {
                                words = withContext(Dispatchers.Default) { vosk.transcribe(model, u, st, en, {}) { !isActive } }
                            }
                            job = Job1(m.copy(words = words), u, st, en, null)
                        }
                        val n = finished.incrementAndGet()
                        report("Готовлю моменты $n/${ms.size}…", 0.45f + 0.3f * n / ms.size)
                        job
                    }
                }
            }.awaitAll()
        }

        // 2. вебка стримера (ищем один раз на стрим)
        if (sess.layout == null) {
            var layout = s.layout
            var cam = CamRect()
            if (layout == Layout.FACECAM) {
                report("Ищу вебку стримера…", 0.78f)
                val frames = ArrayList<Pair<Uri, Double>>()
                if (vod != null) jobs.take(8).forEach { j ->
                    listOf(0.3, 0.7).forEach { frames += j.src to (j.from + (j.to - j.from) * it) }
                } else listOf(0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9).forEach { frames += sess.localUri!! to sess.dur * it }
                val found = withContext(Dispatchers.IO) { FaceCamLocator.locate(ctx, frames) }
                if (found != null) {
                    cam = found.rect
                    note("Вебка стримера найдена: лицо на ${found.seen} из ${found.total} кадров.")
                } else {
                    // неуверенная рамка даёт кривой кадр, поэтому лучше без вебки
                    layout = Layout.GAME
                    note("Вебку стримера уверенно найти не получилось, клипы собраны без неё: игра на весь экран.")
                }
            }
            sess.cam = cam; sess.layout = layout
        }
        val layout = sess.layout ?: Layout.GAME
        val cam = sess.cam ?: CamRect()

        // клипы, где стример показывает только вебку на весь экран (одно крупное лицо)
        report("Проверяю, где вебка на весь экран…", 0.81f)
        val fullCam = withContext(Dispatchers.IO) {
            FaceCamLocator.fullscreenScenes(ctx, jobs.map { Triple(it.src, it.from, it.to) })
        }
        val fullCount = fullCam.count { it != null }
        if (fullCount > 0) note("В $fullCount клипах стример показывает только вебку на весь экран: они собраны одним кадром вокруг лица.")

        // 3. монтаж
        val banner = if (s.bannerEnabled && s.bannerPath.isNotEmpty() && File(s.bannerPath).exists())
            BannerConfig(File(s.bannerPath), s.bannerIsVideo, s.bannerImageSeconds, true) else null
        if (s.bannerEnabled && banner == null) note("Баннер не выбран или файл пропал, клипы будут без баннера.")
        var bannerOk = 0
        val out = ArrayList<ClipItem>()
        for ((i, j) in jobs.withIndex()) {
            report("Монтирую клип ${i + 1}/${jobs.size}…", 0.82f + 0.17f * i / jobs.size)
            val id = nextId++
            val f = File(dir, "klip_%s_%d.mp4".format(stamp(j.m.peakSec), id))
            val withBanner = ClipRenderer.render(
                ctx, j.src, j.from, j.to, layout, cam,
                if (s.subtitles) j.m.words else emptyList(), s.subtitleSize, f, banner, fullCam[i]
            )
            if (withBanner) bannerOk++
            j.temp?.delete()
            out += ClipItem(id, f, j.m.startSec, j.m.endSec, j.m.peakSec, j.m.score, j.m.reason, j.m.tags)
        }
        if (banner != null) {
            note(if (bannerOk == jobs.size) "Баннер вставлен во все клипы ($bannerOk)."
                 else "Баннер вставился в $bannerOk из ${jobs.size} клипов: на остальных телефон не смог его собрать.")
        }
        return out
    }

    // ---------- выбор и замена клипов ----------
    fun toggleSelect(id: Long) {
        _state.update { st -> st.copy(clips = st.clips.map { if (it.id == id) it.copy(selected = !it.selected) else it }) }
    }

    fun selectAll(on: Boolean) {
        _state.update { st -> st.copy(clips = st.clips.map { it.copy(selected = on) }) }
    }

    /** Заменяет отмеченные клипы другими моментами из того же стрима. Повторов не будет. */
    fun replaceSelected() {
        val st = _state.value
        val chosen = st.clips.filter { it.selected }
        if (chosen.isEmpty() || st.phase == Phase.RUNNING || st.replacing.isNotEmpty()) return
        val sess = session
        if (sess == null) {
            _state.update { it.copy(error = "Замена недоступна: приложение перезапускалось. Запусти поиск заново на вкладке «Старт».") }
            return
        }
        val ctx = getApplication<Application>()
        val s = st.settings
        _state.update { it.copy(replacing = chosen.map { c -> c.id }.toSet(), replaceStatus = "Ищу другие моменты…", error = null) }
        ProcessingService.start(ctx)
        job = viewModelScope.launch {
            try {
                // отмеченные тоже считаем использованными: они больше не вернутся
                val gap = MomentFinder.gapFor(sess.dur, s)
                val picks = pickNew(sess, chosen.size, gap)
                if (picks.isEmpty()) {
                    _state.update { it.copy(replacing = emptySet(), clips = it.clips.map { c -> c.copy(selected = false) }) }
                    toast("Больше интересных моментов в этом стриме не нашлось. Попробуй включить «Глубокий поиск» во вкладке «Поиск».")
                    return@launch
                }
                val vosk = VoskManager(ctx)
                val model = openModel(ctx, vosk, s, s.subtitles)
                val items = try {
                    renderMoments(ctx, sess, picks, model, s) { text, p ->
                        _state.update { it.copy(replaceStatus = text, progress = p) }
                    }
                } finally { model?.close() }
                sess.used += items.map { it.peakSec }
                saveUsed(sess.key, sess.used)
                _state.update { cur ->
                    val replaced = chosen.take(items.size).map { it.id }
                    val byOld = replaced.zip(items).toMap()
                    val newList = cur.clips.map { c -> byOld[c.id] ?: c.copy(selected = false) }
                    chosen.take(items.size).forEach { if (it.savedUri == null) it.file.delete() }
                    cur.copy(clips = newList, replacing = emptySet(), replaceStatus = "")
                }
                if (items.size < chosen.size) {
                    toast("Нашлось замен: ${items.size} из ${chosen.size}. Других интересных моментов нет.")
                } else toast("Заменено клипов: ${items.size}")
            } catch (e: CancellationException) {
                _state.update { it.copy(replacing = emptySet(), replaceStatus = "") }
            } catch (e: Throwable) {
                _state.update { it.copy(replacing = emptySet(), replaceStatus = "", error = "Замена не удалась: ${e.message ?: e.javaClass.simpleName}") }
            } finally {
                ProcessingService.stop(ctx)
            }
        }
    }

    // ---------- сохранение ----------
    fun saveClip(id: Long) {
        val ctx = getApplication<Application>()
        val c = _state.value.clips.firstOrNull { it.id == id } ?: return
        viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) { Exporter.saveClip(ctx, c.file) }
            _state.update { st -> st.copy(clips = st.clips.map { if (it.id == id) it.copy(savedUri = uri) else it }) }
            toast(if (uri != null) "Сохранено в Видео/Клиппер" else "Не удалось сохранить")
        }
    }

    fun saveAll() {
        val ctx = getApplication<Application>()
        val todo = _state.value.clips.filter { it.savedUri == null }
        if (todo.isEmpty()) { toast("Все клипы уже в галерее"); return }
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { todo.associate { it.id to Exporter.saveClip(ctx, it.file) } }
            _state.update { st -> st.copy(clips = st.clips.map { c -> saved[c.id]?.let { c.copy(savedUri = it) } ?: c }) }
            toast("Сохранено клипов: ${saved.values.count { it != null }}. Они в Видео/Клиппер")
        }
    }

    fun makeZip() {
        val ctx = getApplication<Application>()
        val clips = _state.value.clips
        if (clips.isEmpty()) return
        viewModelScope.launch {
            val z = withContext(Dispatchers.IO) {
                val listing = clips.joinToString("\n") {
                    "${it.file.name}: ${stamp(it.startSec)}–${stamp(it.endSec)}, оценка ${"%.1f".format(it.score)}, ${it.reason}"
                }
                Exporter.saveZip(ctx, clips.map { it.file }, listing)
            }
            _state.update { it.copy(zipUri = z) }
            toast(if (z != null) "ZIP лежит в Загрузки/Клиппер" else "Не удалось собрать ZIP")
        }
    }

    private fun stamp(sec: Double): String {
        val t = sec.toInt()
        return "%d-%02d-%02d".format(t / 3600, t % 3600 / 60, t % 60)
    }
}
