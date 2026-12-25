package com.example.recordingmvp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.semantics.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal const val TRANSCRIPTION_MODEL_PAGE = "本地转写模型"
internal const val SPEAKER_MODEL_PAGE = "说话人分离模型"

internal data class ModelDownloadUi(val text: String, val action: String? = null)

internal fun ModelState.downloadUi() = when (this) {
    ModelState.Checking -> ModelDownloadUi("正在检查模型…")
    ModelState.Missing -> ModelDownloadUi("下载约 163 MB，解压后约 228 MB，建议在 Wi-Fi 下下载。", "下载模型")
    is ModelState.Downloading -> {
        val received = fileSize(bytes)
        val progress = total?.let { "$received / ${fileSize(it)}（${bytes * 100 / it}%）" } ?: received
        ModelDownloadUi("正在下载 $progress")
    }
    ModelState.Installing -> ModelDownloadUi("正在校验并安装模型…")
    ModelState.Ready -> ModelDownloadUi("模型已就绪")
    is ModelState.Failed -> ModelDownloadUi(message, "重新下载")
}

internal fun ModelState.speakerInstallUi() = when (this) {
    ModelState.Missing -> ModelDownloadUi("说话人模型已包含在安装包中，点击安装即可，无需联网。", "安装模型")
    ModelState.Installing -> ModelDownloadUi("正在安装并校验内置说话人模型…")
    is ModelState.Failed -> ModelDownloadUi(message, "重新安装")
    else -> downloadUi()
}

@Composable
internal fun LocalModelSettings(model: LocalTranscriptionModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val ui = if (model.speakers) state.speakerInstallUi() else state.downloadUi()
    Column(Modifier.fillMaxWidth().panel(18).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (model.speakers) "仅在本机处理，录音不会上传" else "SenseVoiceSmall INT8", fontWeight = FontWeight.Bold)
        Text(ui.text, color = if (state is ModelState.Failed) red else muted)
        val progress = state as? ModelState.Downloading
        when {
            progress?.total != null -> LinearProgressIndicator(
                progress = { (progress.bytes.toFloat() / progress.total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
            progress != null || state == ModelState.Installing -> LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        ui.action?.let { label ->
            Button(model::download, Modifier.heightIn(min = 48.dp)) { Text(label) }
        }
    }
}

internal data class TranscriptDetail(
    val job: AiJobEntity? = null,
    val segments: List<TranscriptSegmentEntity> = emptyList(),
    val submitting: Boolean = false,
    val submissionFailed: Boolean = false,
    val readFailed: Boolean = false
)

internal data class SearchTarget(val segmentId: Long, val startMs: Long) {
    fun resolve(segments: List<TranscriptSegmentEntity>, duration: Long): Long? {
        val time = segments.find { it.id == segmentId }?.startMs ?: startMs
        return time.takeIf { it in 0 until duration }
    }
}

@Composable
internal fun Transcript(
    item: RecordingEntity, store: RecorderApp, playback: Playback, playbackAllowed: Boolean, modifier: Modifier,
    query: String, openModelSettings: (String) -> Unit, searchTarget: SearchTarget?, playAt: (Long) -> Unit
) {
    val id = item.id
    val demo = item === demoRecording
    val scope = rememberCoroutineScope()
    var aligning by remember(id) { mutableStateOf(false) }
    var feedback by remember(id) { mutableStateOf("") }
    var refresh by remember(id) { mutableIntStateOf(0) }
    val flow = remember(id, refresh) { store.observeTranscript(id) }
    val observed by flow.collectAsStateWithLifecycle(null)
    val model by store.localModel.state.collectAsStateWithLifecycle()
    val speakers by remember(id) { store.speakers.observe(id) }.collectAsStateWithLifecycle(SpeakerDetail())
    var editing by remember(id) { mutableStateOf<TranscriptSegmentEntity?>(null) }
    editing?.let { segment ->
        SpeakerEditor(id, segment, speakers, store, {
            editing = null
            openModelSettings(SPEAKER_MODEL_PAGE)
        }) { editing = null }
    }
    var reduceNoise by rememberSaveable(id) { mutableStateOf(DEFAULT_TRANSCRIPT_DENOISE) }
    var filter by rememberSaveable(id) { mutableStateOf(false) }
    val detail = if (demo) TranscriptDetail(segments = demoSegments) else observed
    var lines by remember(id) { mutableStateOf(emptyList<TranscriptSegmentEntity>()) }
    LaunchedEffect(detail?.segments, speakers.turns) {
        lines = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            detail?.segments.orEmpty().flatMap { it.bySpeaker(speakers.turns) }
        }
    }
    val preferences = remember(lines, speakers.matches, speakers.turns) {
        if (speakers.matches.none { it.preference != "NORMAL" }) emptyMap()
        else lines.associate { it.startMs to speakers.preferenceFor(it.startMs, it.endMs) }
    }
    val visible = remember(lines, preferences, filter, query) {
        lines.filter { (!filter || preferences[it.startMs] != "IGNORE") && it.text.contains(query.trim(), true) }
    }
    val listState = rememberLazyListState()
    var consumed by rememberSaveable(id) { mutableStateOf(false) }
    LaunchedEffect(searchTarget, lines, playbackAllowed, playback.ready) {
        if (consumed || searchTarget == null || detail == null || detail.readFailed ||
            lines.isEmpty() || !playbackAllowed || !playback.ready) return@LaunchedEffect
        consumed = true
        filter = false
        val time = searchTarget.resolve(detail.segments, playback.duration) ?: return@LaunchedEffect
        playAt(time)
        val index = lines.indexOfLast { time in it.startMs until it.endMs }
        if (index >= 0) listState.scrollToItem(index + 1)
    }
    val current = visible.indexOfLast { playback.position in it.startMs until it.endMs }
    LaunchedEffect(current, playback.playing) {
        if (!playback.playing || current < 0 || listState.isScrollInProgress || query.isNotBlank()) return@LaunchedEffect
        val row = listState.layoutInfo.visibleItemsInfo.find { it.index == current + 1 }
        if (row == null || row.offset < 0 || row.offset + row.size > listState.layoutInfo.viewportEndOffset)
            listState.animateScrollToItem(current + 1)
    }
    LazyColumn(modifier.fillMaxWidth(), state = listState, contentPadding = PaddingValues(bottom = 40.dp)) {
        item {
            Column {
                Text(item.title, Modifier.padding(top = 12.dp), fontSize = 25.sp, lineHeight = 34.sp,
                    fontWeight = FontWeight.Bold, color = ink)
                val subtitle = if (demo) "示例音频 · 三段中文朗读" else date(item.createdAt, "MM-dd  HH:mm")
                Text("${clock(item.durationMs)}     ·     $subtitle", Modifier.padding(vertical = 14.dp),
                    fontSize = 14.sp, color = muted)
                HorizontalDivider(color = line)
                if (!demo) {
                    if (detail != null && !detail.readFailed && detail.segments.isEmpty() &&
                        !detail.submitting && detail.job?.status != AiJobStatus.PROCESSING.name) {
                        LanguageSelector(store)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(reduceNoise, { reduceNoise = it })
                            Text("本次转写使用 AI 降噪（不改原音）", fontSize = 14.sp)
                        }
                    }
                    if (preferences.values.any { it != "NORMAL" }) {
                        TextButton({ filter = !filter }) {
                            Text(if (filter) "显示全部 · 已隐藏 ${lines.count { preferences[it.startMs] == "IGNORE" }} 句"
                                else "按人物偏好筛选文字稿")
                        }
                        if (filter) Text("仅标出重点、隐藏忽略人物的句段，播放仍为原音。", fontSize = 13.sp, color = muted)
                    }
                    TranscriptAction(detail, model, { openModelSettings(TRANSCRIPTION_MODEL_PAGE) }, { refresh++ }) {
                        store.generateTranscript(id, detail?.job?.id, reduceNoise)
                    }
                    if (speakers.busy || (!detail?.segments.isNullOrEmpty() && speakers.turns.isEmpty()))
                        SpeakerAction(id, store, speakers, playbackAllowed && playback.ready) {
                            openModelSettings(SPEAKER_MODEL_PAGE)
                        }
                }
                if (!demo && detail?.segments?.any { it.timings.isEmpty() } == true) {
                    TextButton({
                        if (model != ModelState.Ready) openModelSettings(TRANSCRIPTION_MODEL_PAGE)
                        else scope.launch {
                            aligning = true
                            feedback = try {
                                val count = store.fillWordTimes(item)
                                if (count == 0) "未找到完全匹配的文字，保留原稿和句段播放。"
                                else "已补齐 ${count} 段，未匹配部分仍按句播放。"
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { "暂时无法补齐，原稿已保留。" }
                            finally { aligning = false }
                        }
                    }, enabled = !aligning) { Text(if (aligning) "正在本机对齐…" else "补齐旧稿逐字定位") }
                }
                if (!demo && speakers.turns.isNotEmpty() && !speakers.busy &&
                    speakers.turns.any { turn -> turn.speaker > 0 && speakers.matches.none { it.match.speaker == turn.speaker } }) {
                    TextButton({
                        scope.launch {
                            aligning = true
                            feedback = try { store.speakers.memory.retryUnknown(id) }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { "暂时无法匹配，请稍后重试。" }
                            finally { aligning = false }
                        }
                    }, enabled = !aligning) { Text("用已有声纹匹配未识别的人") }
                }
                if (feedback.isNotEmpty()) Text(feedback, color = muted)
                if (visible.isEmpty() && query.isNotBlank()) Text("没有匹配的文字", Modifier.padding(vertical = 20.dp))
            }
        }
        itemsIndexed(visible, key = { _, line -> "${line.id}:${line.startMs}" }) { index, segment ->
            val who = if (demo) segment.id.toInt() else remember(segment, speakers.turns) {
                speakers.turns.speakerAt(segment.startMs, segment.endMs)
            }
            val auto = speakers.matches.any { it.match.speaker == who && it.match.matchSource == "AUTO" }
            val name = when {
                demo -> "讲述者 ${'A' + (who - 1)}"
                speakers.turns.isEmpty() -> ""
                else -> speakers.names.label(who)
            }
            val candidate = speakers.matches.find { it.match.speaker == who && it.match.matchSource == "CANDIDATE" }
            val suffix = (if (candidate != null) " · 可能是${candidate.name}" else if (auto) " · 自动识别" else "") +
                (if (filter && preferences[segment.startMs] == "FOCUS") " · 重点" else "")
            val labelColor = when (who) {
                1 -> Color(0xFF187B64)
                2 -> Color(0xFFAB5329)
                3 -> Color(0xFF4067AD)
                else -> muted
            }
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (name.isNotEmpty()) TextButton({ editing = segment }, enabled = !demo,
                        modifier = Modifier.weight(1f, fill = false).semantics { if (!demo) contentDescription = "纠正$name" },
                        contentPadding = PaddingValues(end = 10.dp)) {
                        Text(name + suffix, color = labelColor, fontSize = 15.sp)
                    }
                    Text(clock(segment.startMs), color = muted, fontSize = 14.sp,
                        modifier = Modifier.padding(vertical = 10.dp))
                }
                TimedText(segment, if (index == current && playback.ready) playback.position else null,
                    query, playbackAllowed && playback.ready, playAt)
            }
        }
        if (demo) item {
            Text("音频来自 Google FLEURS · 中文验证集（CC BY 4.0）\n选段已拼接、转码并校订文字。点击文字可直接回听。\nhuggingface.co/datasets/google/fleurs\ncreativecommons.org/licenses/by/4.0/",
                Modifier.padding(top = 24.dp), color = muted, fontSize = 12.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
private fun TimedText(segment: TranscriptSegmentEntity, position: Long?, query: String, enabled: Boolean,
                      playAt: (Long) -> Unit) {
    val words = remember(segment) { segment.words() }
    val active = position?.let { now -> words.lastOrNull { it.ms <= now } }
    val text = remember(segment, active, position != null, query) {
        buildAnnotatedString {
            append(segment.text)
            if (position != null) addStyle(SpanStyle(background = Color(0xFFFFF1B0)), 0, length)
            if (query.isNotBlank()) {
                val offset = segment.text.indexOf(query.trim(), ignoreCase = true)
                if (offset >= 0) addStyle(SpanStyle(fontWeight = FontWeight.Bold), offset, offset + query.trim().length)
            }
            if (active != null) addStyle(SpanStyle(background = Color(0xFFFFCD48), fontWeight = FontWeight.Bold),
                active.from, active.to)
        }
    }
    var layout by remember(segment) { mutableStateOf<TextLayoutResult?>(null) }
    val play by rememberUpdatedState(playAt)
    Text(text, Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
        if (enabled) onClick("从本段播放") { play(segment.startMs); true }
    }.pointerInput(segment, enabled) {
        if (enabled) detectTapGestures { point ->
            val result = layout ?: return@detectTapGestures
            val caret = result.getOffsetForPosition(point)
            // A caret on the right half of a glyph points to the following character.
            val offset = if (caret > 0 && result.getBoundingBox(caret - 1).contains(point)) caret - 1 else caret
            play(words.atOffset(offset)?.ms ?: segment.startMs)
        }
    }, onTextLayout = { layout = it },
        style = TextStyle(color = Color(0xFF262626), fontSize = 18.sp, lineHeight = 29.sp))
}

@Composable
internal fun LanguageSelector(store: RecorderApp) {
    var language by remember { mutableStateOf(store.speechLanguage) }
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton({ expanded = true }, Modifier.heightIn(min = 48.dp)) {
            Text("识别语言：${language.label} ▾")
        }
        DropdownMenu(expanded, { expanded = false }) {
            SpeechLanguage.entries.forEach { option ->
                DropdownMenuItem(text = {
                    Text(if (option == SpeechLanguage.Chinese) "中文（默认）" else option.label)
                }, onClick = {
                    store.speechLanguage = option
                    language = option
                    expanded = false
                })
            }
        }
    }
}

@Composable
private fun TranscriptAction(
    detail: TranscriptDetail?, model: ModelState, openModelSettings: () -> Unit,
    refresh: () -> Unit, generate: () -> Unit
) {
    val job = detail?.job
    val status = job?.status
    if (detail != null && status == AiJobStatus.SUCCEEDED.name && detail.segments.isNotEmpty() &&
        !detail.submitting) return
    val message: String
    var action: String? = null
    var click = generate
    var pending = false
    when {
        detail == null -> { message = "正在读取文字稿…"; pending = true }
        detail.readFailed -> { message = "暂时无法读取文字稿"; action = "重试"; click = refresh }
        status == AiJobStatus.PROCESSING.name -> { message = "正在转写…"; pending = true }
        detail.submitting -> { message = "排队等待转写"; pending = true }
        model == ModelState.Checking -> { message = "正在检查模型…"; pending = true }
        model != ModelState.Ready -> {
            message = if (model is ModelState.Downloading || model == ModelState.Installing) "正在准备本地转写模型"
                else "首次转写需要下载本地模型"
            action = "去设置下载"
            click = openModelSettings
        }
        detail.submissionFailed -> { message = "暂时无法开始转写"; action = "重试" }
        status == null -> { message = "转写还未生成"; action = "生成文字稿" }
        status == AiJobStatus.QUEUED.name -> { message = "排队等待转写"; action = "继续转写" }
        status == AiJobStatus.WAITING_RESOURCE.name -> { message = "等待转写资源"; action = "继续转写" }
        status == AiJobStatus.FAILED.name -> { message = job?.errorMessage ?: "转写失败"; action = "重试" }
        status == AiJobStatus.CANCELLED.name -> { message = "转写已取消"; action = "重新转写" }
        status == AiJobStatus.SUCCEEDED.name -> { message = "没有识别到文字"; action = "重新转写" }
        else -> { message = "暂时无法读取转写状态"; action = "重试" }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (pending) CircularProgressIndicator(Modifier.size(24.dp))
        else if (detail?.segments.isNullOrEmpty()) Wave(44, muted)
        Text(message, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        action?.let { Button(click, Modifier.heightIn(min = 48.dp)) { Text(it) } }
    }
}
