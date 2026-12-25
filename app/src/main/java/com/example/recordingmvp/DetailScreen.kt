package com.example.recordingmvp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import androidx.compose.runtime.saveable.rememberSaveable

data class Detail(val record: RecordingEntity? = null, val failed: Boolean = false) {
    val missing get() = record == null && !failed
}

fun LibraryDao.observeDetail(id: Long) = detail(id).map { Detail(it) }
    .catch {
        if (it is CancellationException) throw it
        emit(Detail(failed = true))
    }

@Composable
internal fun DetailScreen(id: Long, dao: LibraryDao, store: RecorderApp,
                 stage: Stage, more: (RecordingEntity) -> Unit,
                 assistant: () -> Unit, openModelSettings: (String) -> Unit, fromSearch: Boolean,
                 searchTarget: SearchTarget?, back: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val flow = remember(id, attempt) {
        if (id == demoRecording.id) flowOf(Detail(demoRecording)) else dao.observeDetail(id)
    }
    val detail by flow.collectAsStateWithLifecycle(null)
    val result = detail ?: return
    if (result.missing) {
        LaunchedEffect(id) { back() }
        return
    }
    val item = result.record
    if (item == null) {
        Column(Modifier.padding(20.dp)) {
            PageTitle("录音详情", null, back)
            Text("暂时无法读取录音")
            TextButton({ attempt++ }) { Text("重试") }
        }
        return
    }
    val context = LocalContext.current.applicationContext
    val player = remember(item.id, item.fileName) { LocalPlayback(context, store.playbackPositions.forRecording(item)) }
    val blocked = stage.blocksPlayback()
    LifecycleResumeEffect(player, blocked, attempt) {
        if (!blocked) player.prepare(item)
        onPauseOrDispose { player.release() }
    }
    val state = player.state
    LaunchedEffect(player, state.playing) {
        while (player.state.playing) {
            player.refresh()
            delay(80)
        }
    }
    var searching by rememberSaveable(id) { mutableStateOf(false) }
    var query by rememberSaveable(id) { mutableStateOf("") }
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(back) {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, if (fromSearch) "返回搜索结果" else "返回",
                    Modifier.size(30.dp))
            }
            Spacer(Modifier.weight(1f))
            IconButton({ searching = !searching; query = "" }) { Icon(Icons.Outlined.Search, "搜索文字稿") }
            if (item !== demoRecording) {
                IconButton({ more(item) }) { Icon(Icons.Outlined.MoreVert, "更多操作") }
                TextButton(assistant) { Text("AI 助手") }
            }
        }
        if (searching) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            singleLine = true, placeholder = { Text("搜索本条文字稿") })
        Transcript(item, store, state, !blocked, Modifier.weight(1f).padding(horizontal = 20.dp),
            query, openModelSettings, searchTarget) { startMs ->
            if (!blocked && player.state.ready && startMs in 0 until player.state.duration) {
                player.seek(startMs)
                if (!player.state.playing) player.toggle()
            }
        }
        when {
            blocked -> Text("录音结束后可播放", Modifier.padding(12.dp))
            state.error != null -> TextButton({ attempt++ }) { Text("${state.error} · 重试") }
            !state.ready -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> Controls(item.title, state, player)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Controls(title: String, state: Playback, player: LocalPlayback) {
    var preview by remember { mutableStateOf<Float?>(null) }
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Slider(value = preview ?: state.position.toFloat(), onValueChange = { preview = it },
            valueRange = 0f..state.duration.toFloat(), onValueChangeFinished = {
                preview?.let { player.seek(it.toLong()) }
                preview = null
            }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "播放进度" },
            thumb = { Box(Modifier.size(12.dp).background(ink, CircleShape)) },
            track = {
                Box(Modifier.fillMaxWidth().height(3.dp).background(line)) {
                    val fraction = (preview ?: state.position.toFloat()) / state.duration
                    Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(ink))
                }
            })
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Box {
                TextButton({ menu = true }, contentPadding = PaddingValues(2.dp)) { Text("${player.speed}×") }
                DropdownMenu(menu, { menu = false }) {
                    for (speed in listOf(.75f, 1f, 1.25f, 1.5f, 2f)) {
                        DropdownMenuItem(text = { Text("$speed×") }, onClick = { player.changeSpeed(speed); menu = false })
                    }
                }
            }
            TextButton({ player.seek(state.position - 5000) }, contentPadding = PaddingValues(2.dp),
                modifier = Modifier.semantics { contentDescription = "快退5秒" }) { Text("↶ 5", fontSize = 19.sp) }
            IconButton(player::toggle, Modifier.size(54.dp)) {
                if (state.playing) Row(Modifier.semantics { contentDescription = "暂停播放" },
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    repeat(2) { Spacer(Modifier.size(5.dp, 23.dp).background(ink)) }
                } else Icon(Icons.Filled.PlayArrow, "播放$title", Modifier.size(40.dp))
            }
            TextButton({ player.seek(state.position + 5000) }, contentPadding = PaddingValues(2.dp),
                modifier = Modifier.semantics { contentDescription = "快进5秒" }) { Text("5 ↷", fontSize = 19.sp) }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(clock(preview?.toLong() ?: state.position), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Text(clock(state.duration), fontSize = 12.sp, color = muted, fontFamily = FontFamily.Monospace)
            }
        }
    }
}
