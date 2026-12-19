package com.example.recordingmvp

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlin.random.Random

data class Detail(val record: RecordingEntity? = null, val failed: Boolean = false) {
    val missing get() = record == null && !failed
}

fun LibraryDao.observeDetail(id: Long) = detail(id).map { Detail(it) }
    .catch {
        if (it is CancellationException) throw it
        emit(Detail(failed = true))
    }

@Composable
fun DetailScreen(id: Long, dao: LibraryDao, positions: PlaybackPositions,
                 stage: Stage, more: (RecordingEntity) -> Unit,
                 assistant: () -> Unit, fromSearch: Boolean, back: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val flow = remember(id, attempt) { dao.observeDetail(id) }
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
    val player = remember(item.id, item.fileName) { LocalPlayback(context, positions.forRecording(item)) }
    val blocked = stage.blocksPlayback()
    LifecycleResumeEffect(player, blocked, attempt) {
        if (!blocked) player.prepare(item)
        onPauseOrDispose { player.release() }
    }
    val state = player.state
    LaunchedEffect(player, state.playing) {
        while (player.state.playing) {
            player.refresh()
            delay(200)
        }
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp)) {
            val headerLimit = maxOf(maxHeight - 116.dp, maxHeight * .6f)
            Column {
                Column(Modifier.heightIn(max = headerLimit).verticalScroll(rememberScrollState())) {
                    DetailHeader(item, fromSearch, back, more, blocked, state, player) { attempt++ }
                }
                Transcript(assistant)
            }
        }
        HorizontalDivider(color = line)
        val preparing = !blocked && !state.ready && state.error == null
        val controls = if (state.ready) state else state.copy(duration = item.durationMs)
        Controls(item.title, controls, !blocked && state.ready, preparing, player)
    }
}

@Composable
private fun DetailHeader(item: RecordingEntity, fromSearch: Boolean, back: () -> Unit,
                         more: (RecordingEntity) -> Unit, blocked: Boolean, state: Playback,
                         player: LocalPlayback, retry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        IconButton(back) {
            Box(Modifier.size(40.dp).panel(14), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, if (fromSearch) "返回搜索结果" else "返回")
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(item.title, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(date(item.createdAt, "yyyy年M月d日 HH:mm"), fontSize = 12.sp, color = muted)
            Text("时长 " + durationText(if (state.ready) state.duration else item.durationMs),
                fontSize = 12.sp, color = muted)
        }
        IconButton({ more(item) }) {
            Box(Modifier.size(40.dp).panel(14), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.MoreVert, "更多操作")
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    when {
        blocked -> Text("录音结束后可播放", Modifier.fillMaxWidth().panel().padding(20.dp))
        state.error != null -> Column(Modifier.fillMaxWidth().panel().padding(16.dp)) {
            Text(state.error, color = red)
            TextButton(retry) { Text("重试") }
        }
        state.ready -> ProgressWave(item.id, state, player::seek)
        else -> Box(Modifier.fillMaxWidth().height(120.dp).panel(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
    }
}

@Composable
private fun Transcript(assistant: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        Row(Modifier.padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("转写", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Row(Modifier.panel(16).clickable(role = Role.Button, onClick = assistant)
                .heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                Text(" AI 助手", fontSize = 14.sp)
            }
        }
        Column(Modifier.fillMaxWidth().padding(top = 44.dp, bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Wave(44, muted)
            Text("转写还未生成", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text("完成录音后，可在这里生成文字稿", color = muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ProgressWave(id: Long, state: Playback, seek: (Long) -> Unit) {
    val heights = remember(id) { val random = Random(id); List(32) { random.nextFloat() * .65f + .22f } }
    var preview by remember { mutableStateOf<Long?>(null) }
    val position = preview ?: state.position
    val fraction = position.toFloat() / state.duration
    Column(Modifier.fillMaxWidth().panel().padding(16.dp)) {
        Canvas(Modifier.fillMaxWidth().height(58.dp).semantics {
            contentDescription = "播放进度，当前 ${clock(position)}，总时长 ${clock(state.duration)}"
            progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
            setProgress { seek((it * state.duration).toLong()); true }
        }.pointerInput(id, state.duration) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val inset = 6.dp.toPx()
                fun target(x: Float) = state.seek(((x - inset) / (size.width - 2 * inset) * state.duration).toLong()).position
                preview = target(down.position.x)
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) break
                        preview = target(change.position.x)
                        change.consume()
                        if (!change.pressed) {
                            seek(requireNotNull(preview))
                            break
                        }
                    }
                } finally { preview = null }
            }
        }) {
            val padding = 6.dp.toPx()
            val width = size.width - 2 * padding
            val thumb = padding + width * fraction
            heights.forEachIndexed { index, height ->
                val x = padding + width * index / heights.lastIndex
                val half = center.y * height
                drawLine(if (x <= thumb) ink else line, Offset(x, center.y - half),
                    Offset(x, center.y + half), 3.dp.toPx(), StrokeCap.Round)
            }
            drawCircle(ink, padding, Offset(thumb, center.y))
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(clock(position), fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Text(clock(state.duration), fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = muted)
        }
        if (preview != null) Text("松开跳到 " + clock(position), Modifier.align(Alignment.CenterHorizontally), fontSize = 12.sp)
    }
}

@Composable
private fun Controls(title: String, state: Playback, enabled: Boolean, preparing: Boolean, player: LocalPlayback) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 6.dp)) {
                Text("静音跳过", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text("暂时还不能自动跳过无声片段", fontSize = 12.sp, lineHeight = 18.sp, color = muted)
            }
            Switch(false, null, enabled = false, modifier = Modifier.semantics { contentDescription = "静音跳过" },
                colors = SwitchDefaults.colors(disabledUncheckedTrackColor = soft,
                    disabledUncheckedBorderColor = line, disabledUncheckedThumbColor = Color.White))
        }
        if (preparing) {
            Text("正在准备音频…", Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, fontSize = 13.sp, color = muted)
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            StepButton("快退", state.step, enabled) { player.seek(state.position - state.step) }
            IconButton(player::toggle, Modifier.size(68.dp).background(if (enabled) ink else muted, CircleShape),
                enabled = enabled) {
                if (state.playing) Row(Modifier.semantics { contentDescription = "暂停播放" },
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    repeat(2) { Spacer(Modifier.size(5.dp, 20.dp).background(Color.White)) }
                } else Icon(Icons.Outlined.PlayArrow, "播放$title", Modifier.size(32.dp), tint = Color.White)
            }
            StepButton("快进", state.step, enabled) { player.seek(state.position + state.step) }
        }
    }
}

@Composable
private fun StepButton(label: String, step: Long, enabled: Boolean, click: () -> Unit) {
    val seconds = "${step / 1000}秒"
    Column(Modifier.width(76.dp).heightIn(min = 64.dp).panel(20)
        .clickable(enabled = enabled, role = Role.Button, onClick = click)
        .semantics { contentDescription = "$label $seconds" },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(seconds, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 21.sp)
        Text(label, color = muted, fontSize = 12.sp, lineHeight = 18.sp)
    }
}
