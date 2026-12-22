package com.example.recordingmvp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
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
    id: Long, store: RecorderApp, playback: Playback, playbackAllowed: Boolean, modifier: Modifier,
    assistant: () -> Unit, openModelSettings: (String) -> Unit, searchTarget: SearchTarget?, playAt: (Long) -> Unit
) {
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
    val detail = observed
    val listState = rememberLazyListState()
    var consumed by rememberSaveable(id) { mutableStateOf(false) }
    LaunchedEffect(searchTarget, detail?.segments, detail?.readFailed, playbackAllowed, playback.ready) {
        if (consumed || searchTarget == null || detail == null || detail.readFailed ||
            !playbackAllowed || !playback.ready) return@LaunchedEffect
        consumed = true
        val time = searchTarget.resolve(detail.segments, playback.duration) ?: return@LaunchedEffect
        playAt(time)
        val index = detail.segments.indexOfLast { time in it.startMs until it.endMs }
        // The transcript action occupies the first lazy item even when it has no content.
        if (index >= 0) listState.scrollToItem(index + 1)
    }
    val current = detail?.segments?.lastOrNull { playback.position in it.startMs until it.endMs }?.id
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("转写", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Row(Modifier.panel(16).clickable(role = Role.Button, onClick = assistant)
                .heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                Text(" AI 助手", fontSize = 14.sp)
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState, verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(bottom = 12.dp)) {
            item {
                Column {
                    if (detail != null && !detail.readFailed && detail.segments.isEmpty() &&
                        !detail.submitting && detail.job?.status != AiJobStatus.PROCESSING.name) {
                        LanguageSelector(store)
                    }
                    TranscriptAction(detail, model, { openModelSettings(TRANSCRIPTION_MODEL_PAGE) }, { refresh++ }) {
                        store.generateTranscript(id, detail?.job?.id)
                    }
                    if (speakers.busy || (!detail?.segments.isNullOrEmpty() && speakers.turns.isEmpty()))
                        SpeakerAction(id, store, speakers, playbackAllowed && playback.ready) {
                            openModelSettings(SPEAKER_MODEL_PAGE)
                        }
                }
            }
            items(detail?.segments.orEmpty(), key = { it.id }) { segment ->
                val seekable = playbackAllowed && playback.ready && segment.startMs in 0 until playback.duration
                val shape = RoundedCornerShape(14.dp)
                Column(Modifier.fillMaxWidth().then(
                    if (segment.id == current && playback.ready) Modifier.background(lime.copy(alpha = .55f), shape)
                    else Modifier.panel(14)
                ).clickable(enabled = seekable, role = Role.Button) { playAt(segment.startMs) }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(clock(segment.startMs), fontSize = 12.sp, color = muted)
                        if (speakers.turns.isNotEmpty()) {
                            val who = remember(segment, speakers.turns) {
                                speakers.turns.speakerAt(segment.startMs, segment.endMs)
                            }
                            TextButton({ editing = segment }, Modifier.heightIn(min = 48.dp)) {
                                val auto = speakers.matches.any { it.match.speaker == who && it.match.matchSource == "AUTO" }
                                val suffix = if (auto) " · 自动识别" else ""
                                Text("${speakers.names.label(who)}$suffix · 纠正")
                            }
                        }
                    }
                    Text(segment.text, fontSize = 15.sp)
                }
            }
        }
    }
}

@Composable
private fun LanguageSelector(store: RecorderApp) {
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
