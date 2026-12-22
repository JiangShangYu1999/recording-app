package com.example.recordingmvp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SpeakerAction(id: Long, store: RecorderApp, detail: SpeakerDetail, ready: Boolean, download: () -> Unit) {
    val model by store.speakerModel.state.collectAsStateWithLifecycle()
    if (detail.busy) {
        TextButton({ store.speakers.cancel(id) }) { Text("正在区分说话人 · 取消") }
        return
    }
    detail.error?.let { Text(it, color = red) }
    if (ready && model != ModelState.Checking) {
        val installed = model == ModelState.Ready
        TextButton({ if (installed) store.speakers.start(id) else download() }) {
            Text(when {
                !installed -> "区分说话人 · 前往下载模型"
                detail.error != null -> "重新区分说话人"
                else -> "区分说话人"
            })
        }
    }
}

@Composable
internal fun SpeakerEditor(id: Long, segment: TranscriptSegmentEntity, detail: SpeakerDetail,
                           dao: SpeakerDao, close: () -> Unit) {
    val current = remember(segment) { detail.turns.speakerAt(segment.startMs, segment.endMs) }
    var selected by remember { mutableIntStateOf(current) }
    var name by remember(selected) { mutableStateOf(detail.names[selected].orEmpty()) }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                action()
                close()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = true
                saving = false
            }
        }
    }
    AlertDialog(onDismissRequest = { if (!saving) close() },
        title = { Text("纠正说话人") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("本句当前为${detail.names.label(current)}")
                for (who in listOf(1, 2, 3, 0)) {
                    TextButton({ selected = who }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !saving) {
                        Text((if (selected == who) "✓ " else "") + detail.names.label(who))
                    }
                }
                if (selected != 0) {
                    OutlinedTextField(name, { if (it.length <= 24) name = it }, singleLine = true,
                        label = { Text("仅修改本条录音中的名字") })
                    TextButton({ save { dao.rename(SpeakerName(id, selected, name.trim())) } },
                        enabled = !saving && name.isNotBlank() && name.trim() != detail.names[selected]) {
                        Text("为说话人 ${'A' + (selected - 1)} 整组改名")
                    }
                }
                if (error) Text("未能保存，请重试", color = red)
            }
        },
        confirmButton = {
            TextButton({ save { dao.correct(id, segment.startMs, segment.endMs, selected) } },
                enabled = !saving && selected != current && segment.endMs > segment.startMs) { Text("只调整本句") }
        },
        dismissButton = { TextButton(close, enabled = !saving) { Text("取消") } })
}
