@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.klipper.app.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.klipper.app.Phase
import com.klipper.app.UiState
import com.klipper.app.model.ClipItem
import com.klipper.app.model.Layout
import com.klipper.app.model.Settings
import com.klipper.app.model.Signal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class Actions(
    val pickVideo: () -> Unit,
    val pickBanner: () -> Unit,
    val removeBanner: () -> Unit,
    val setLink: (String) -> Unit,
    val start: () -> Unit,
    val cancel: () -> Unit,
    val settings: ((Settings) -> Settings) -> Unit,
    val setTab: (Int) -> Unit,
    val toggleSelect: (Long) -> Unit,
    val selectAll: (Boolean) -> Unit,
    val replaceSelected: () -> Unit,
    val saveClip: (Long) -> Unit,
    val saveAll: () -> Unit,
    val makeZip: () -> Unit,
    val share: (Uri, String) -> Unit,
    val clearHistory: () -> Unit,
    val clearMessage: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KlipperScreen(state: UiState, a: Actions) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it); a.clearMessage() }
    }
    val selected = state.clips.count { it.selected }
    val busy = state.phase == Phase.RUNNING || state.replacing.isNotEmpty()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Column {
                if (state.tab == 1 && (selected > 0 || state.replacing.isNotEmpty())) ReplaceBar(state, selected, a)
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(selected = state.tab == 0, onClick = { a.setTab(0) },
                        icon = { Icon(Icons.Filled.Home, null) }, label = { Text("Старт") })
                    NavigationBarItem(selected = state.tab == 1, onClick = { a.setTab(1) },
                        icon = {
                            BadgedBox(badge = { if (state.clips.isNotEmpty()) Badge { Text("${state.clips.size}") } }) {
                                Icon(Icons.Filled.Movie, null)
                            }
                        }, label = { Text("Клипы") })
                    NavigationBarItem(selected = state.tab == 2, onClick = { a.setTab(2) },
                        icon = { Icon(Icons.Filled.Search, null) }, label = { Text("Поиск") })
                    NavigationBarItem(selected = state.tab == 3, onClick = { a.setTab(3) },
                        icon = { Icon(Icons.Filled.Palette, null) }, label = { Text("Вид") })
                    NavigationBarItem(selected = state.tab == 4, onClick = { a.setTab(4) },
                        icon = { Icon(Icons.Filled.Image, null) }, label = { Text("Баннер") })
                }
            }
        }
    ) { pad ->
        Surface(Modifier.padding(pad).fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            when (state.tab) {
                0 -> StartTab(state, a, busy)
                1 -> ClipsTab(state, a)
                2 -> SearchTab(state, a, busy)
                3 -> LookTab(state, a, busy)
                else -> BannerTab(state, a, busy)
            }
        }
    }
}

// ---------------------------------------------------------------- Старт
@Composable
private fun StartTab(state: UiState, a: Actions, busy: Boolean) {
    val running = state.phase == Phase.RUNNING
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "" }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Клиппер", style = MaterialTheme.typography.headlineLarge)
                Text(
                    "Находит лучшие моменты стрима и режет их в вертикальные клипы прямо на телефоне." +
                        (if (version.isNotEmpty()) "  v$version" else ""),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        item {
            Section("Откуда брать стрим") {
                OutlinedTextField(
                    value = state.link, onValueChange = a.setLink, enabled = !busy, singleLine = true,
                    label = { Text("Ссылка на запись Twitch") },
                    placeholder = { Text("twitch.tv/videos/123456789") },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { clipboard.getText()?.text?.let { a.setLink(it) } }, enabled = !busy) { Text("Вставить ссылку") }
                    OutlinedButton(onClick = a.pickVideo, enabled = !busy) {
                        Text(if (state.videoUri == null) "Видеофайл" else "Файл: ${state.videoName.take(18)}")
                    }
                }
                if (state.link.isNotBlank() && state.videoUri != null) {
                    Text("Заполнена ссылка, поэтому файл не используется.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    "Работает с публичными записями. Записи только для подписчиков или удалённые не скачаются. Нарезай чужие стримы с разрешения автора.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        item {
            if (running) {
                Section("Идёт поиск") {
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                    Text(state.status)
                    OutlinedButton(onClick = a.cancel) { Text("Остановить") }
                }
            } else {
                Button(
                    onClick = a.start,
                    enabled = !busy && (state.videoUri != null || state.link.isNotBlank()),
                    modifier = Modifier.fillMaxWidth().height(54.dp)
                ) { Text("Найти моменты и сделать клипы") }
            }
        }
        state.error?.let { e ->
            item { Text(e, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }
        if (state.phase == Phase.DONE && !running) {
            item {
                Section("Готово: ${state.clips.size} клипов") {
                    Text("Посмотри их, отметь те, что не понравились, и приложение подберёт другие моменты без повторов.",
                        style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { a.setTab(1) }) { Text("Открыть клипы") }
                }
            }
        }
        if (state.notes.isNotEmpty()) {
            item {
                Section("Что происходило") {
                    state.notes.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

// ---------------------------------------------------------------- Клипы
@Composable
private fun ClipsTab(state: UiState, a: Actions) {
    var playingId by remember { mutableStateOf<Long?>(null) }
    if (state.clips.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Клипов пока нет", style = MaterialTheme.typography.titleLarge)
                Text("Запусти поиск на вкладке «Старт». Готовые клипы появятся здесь, их можно смотреть прямо в приложении.",
                    textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { a.setTab(0) }) { Text("К поиску") }
            }
        }
        return
    }
    val allSelected = state.clips.all { it.selected }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Клипы: ${state.clips.size}", style = MaterialTheme.typography.headlineSmall)
                Text("Нажми на кадр, чтобы посмотреть. Не понравился клип? Отметь его галочкой и нажми «Заменить»: найдётся другой момент из этого же стрима, которого ещё не было.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = a.saveAll) { Text("Сохранить все") }
                    OutlinedButton(onClick = a.makeZip) { Text("Собрать ZIP") }
                    state.zipUri?.let { z -> OutlinedButton(onClick = { a.share(z, "application/zip") }) { Text("Поделиться ZIP") } }
                    TextButton(onClick = { a.selectAll(!allSelected) }) { Text(if (allSelected) "Снять отметки" else "Отметить все") }
                }
            }
        }
        items(state.clips, key = { it.id }) { c ->
            ClipCard(c, c.id in state.replacing, playingId == c.id,
                onPlay = { playingId = if (playingId == c.id) null else c.id }, a = a)
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun ClipCard(c: ClipItem, replacing: Boolean, playing: Boolean, onPlay: () -> Unit, a: Actions) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (c.selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(128.dp).aspectRatio(9f / 16f)) {
                VideoPreview(c.file, playing && !replacing, onPlay, Modifier.fillMaxSize())
                if (replacing) {
                    Box(Modifier.fillMaxSize().padding(0.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Момент ${fmtTime(c.peakSec)}", style = MaterialTheme.typography.titleMedium)
                Text("${(c.endSec - c.startSec).toInt()} с · оценка ${"%.1f".format(c.score)}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    c.tags.forEach { t ->
                        Text("• $t", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = c.selected, onCheckedChange = { a.toggleSelect(c.id) }, enabled = !replacing)
                    Text("Не нравится", style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (c.savedUri == null) OutlinedButton(onClick = { a.saveClip(c.id) }, enabled = !replacing) { Text("Сохранить") }
                    else AssistChip(onClick = {}, label = { Text("В галерее") })
                    c.savedUri?.let { u -> OutlinedButton(onClick = { a.share(u, "video/mp4") }) { Text("Поделиться") } }
                }
            }
        }
    }
}

@Composable
private fun ReplaceBar(state: UiState, selected: Int, a: Actions) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, tonalElevation = 3.dp) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.replacing.isNotEmpty()) {
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                Text(state.replaceStatus.ifEmpty { "Заменяю клипы…" }, style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = a.cancel) { Text("Остановить") }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = a.replaceSelected, modifier = Modifier.weight(1f)) { Text("Заменить выбранные ($selected)") }
                    TextButton(onClick = { a.selectAll(false) }) { Text("Снять") }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Поиск
@Composable
private fun SearchTab(state: UiState, a: Actions, busy: Boolean) {
    val s = state.settings
    fun toggle(sig: Signal, on: Boolean) {
        val next = if (on) s.signals + sig else s.signals - sig
        if (next.isNotEmpty()) a.settings { it.copy(signals = next) }
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Как искать моменты", style = MaterialTheme.typography.headlineSmall)
                Text("Чем больше признаков совпало в одном месте (например, смех в чате и крик), тем выше момент в списке.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            Section("Из Twitch (быстро, секунды)") {
                Signal.values().filter { it.fromTwitch }.forEach { sig ->
                    SwitchRow(sig.title, sig.hint, sig in s.signals, !busy) { toggle(sig, it) }
                }
            }
        }
        item {
            Section("По звуку и речи (дольше)") {
                Signal.values().filter { !it.fromTwitch }.forEach { sig ->
                    SwitchRow(sig.title, sig.hint, sig in s.signals, !busy) { toggle(sig, it) }
                }
                HorizontalDivider()
                SwitchRow(
                    "Глубокий поиск по всему звуку",
                    "Слушает звук всей записи, а не только вокруг находок Twitch. Находит больше моментов без реакции чата, но на длинных стримах это минуты.",
                    s.deepSearch, !busy
                ) { on -> a.settings { it.copy(deepSearch = on) } }
            }
        }
        item {
            Section("Сколько и какой длины") {
                LabeledSlider("Клипов: ${s.clips}", s.clips.toFloat(), 3f..20f, !busy) { v -> a.settings { it.copy(clips = v.toInt()) } }
                Text("Длина клипа: ${s.minClipSeconds}–${s.maxClipSeconds} с", style = MaterialTheme.typography.bodyMedium)
                RangeSlider(
                    value = s.minClipSeconds.toFloat()..s.maxClipSeconds.toFloat(),
                    onValueChange = { r ->
                        val lo = r.start.toInt(); val hi = maxOf(r.endInclusive.toInt(), lo + 5)
                        a.settings { it.copy(minClipSeconds = lo, maxClipSeconds = hi) }
                    },
                    valueRange = 15f..90f, enabled = !busy
                )
            }
        }
        item {
            Section("Без повторов") {
                SwitchRow(
                    "Не повторять прошлые моменты",
                    "Если ты уже делал клипы из этого стрима, те же моменты не попадут в новые.",
                    s.avoidRepeats, !busy
                ) { on -> a.settings { it.copy(avoidRepeats = on) } }
                SwitchRow(
                    "Пропускать казино и слоты",
                    "Моменты, где стример говорит про казино, ставки и слоты, уходят вниз списка.",
                    s.skipCasino, !busy
                ) { on -> a.settings { it.copy(skipCasino = on) } }
                OutlinedButton(onClick = a.clearHistory, enabled = !busy) { Text("Забыть историю клипов") }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

// ---------------------------------------------------------------- Вид
@Composable
private fun LookTab(state: UiState, a: Actions, busy: Boolean) {
    val s = state.settings
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Text("Как выглядят клипы", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 20.dp)) }
        item {
            Section("Раскладка", "Вебка стримера ищется автоматически. Если найти её уверенно не удалось, клип собирается без вебки.") {
                Layout.values().forEach { l ->
                    FilterChip(selected = s.layout == l, onClick = { a.settings { it.copy(layout = l) } },
                        label = { Text(l.title) }, enabled = !busy)
                }
            }
        }
        item {
            Section("Субтитры") {
                SwitchRow("Субтитры", "Слова по 1–3 штуки, как в TikTok. Распознаются на телефоне.", s.subtitles, !busy) { on ->
                    a.settings { it.copy(subtitles = on) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = s.language == "ru", onClick = { a.settings { it.copy(language = "ru") } },
                        label = { Text("Речь: русский") }, enabled = !busy)
                    FilterChip(selected = s.language == "en", onClick = { a.settings { it.copy(language = "en") } },
                        label = { Text("English") }, enabled = !busy)
                }
                LabeledSlider("Размер субтитров: ${s.subtitleSize}", s.subtitleSize.toFloat(), 40f..96f, !busy) { v ->
                    a.settings { it.copy(subtitleSize = v.toInt()) }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

// ---------------------------------------------------------------- Баннер
@Composable
private fun BannerTab(state: UiState, a: Actions, busy: Boolean) {
    val s = state.settings
    var playing by remember { mutableStateOf(false) }
    val hasBanner = s.bannerPath.isNotEmpty() && File(s.bannerPath).exists()
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Text("Баннер", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 20.dp)) }
        item {
            Section("Как работает баннер",
                "Баннер встаёт ровно в середину каждого клипа на всю ширину экрана. Пока он идёт, клип стоит на паузе (и картинка, и звук), а баннер играет с обычной скоростью и со своим звуком. Клип становится длиннее на время баннера.") {
                OutlinedButton(onClick = a.pickBanner, enabled = !busy) {
                    Text(if (hasBanner) "Выбрать другой баннер" else "Выбрать баннер (картинка или видео)")
                }
            }
        }
        if (hasBanner) {
            item {
                Section("Твой баннер: ${state.bannerName}") {
                    if (s.bannerIsVideo) {
                        VideoPreview(File(s.bannerPath), playing, { playing = !playing },
                            Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                        Text("Нажми, чтобы посмотреть. Видео-баннер идёт целиком (не дольше 12 секунд).",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        val img by produceState<ImageBitmap?>(null, s.bannerPath) {
                            value = withContext(Dispatchers.IO) {
                                runCatching {
                                    val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                                    BitmapFactory.decodeFile(s.bannerPath, o)?.asImageBitmap()
                                }.getOrNull()
                            }
                        }
                        img?.let {
                            Image(bitmap = it, contentDescription = null, contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth())
                        }
                        LabeledSlider("Сколько показывать картинку: ${s.bannerImageSeconds} с", s.bannerImageSeconds.toFloat(), 2f..10f, !busy) { v ->
                            a.settings { it.copy(bannerImageSeconds = v.toInt()) }
                        }
                    }
                    SwitchRow("Вставлять баннер в клипы", null, s.bannerEnabled, !busy) { on -> a.settings { it.copy(bannerEnabled = on) } }
                    TextButton(onClick = a.removeBanner, enabled = !busy) { Text("Убрать баннер") }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}
