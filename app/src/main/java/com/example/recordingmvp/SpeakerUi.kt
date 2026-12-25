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
                !installed -> "区分说话人 · 安装内置模型"
                detail.error != null -> "重新区分说话人"
                else -> "区分说话人"
            })
        }
    }
}

@Composable
internal fun SpeakerEditor(id: Long, segment: TranscriptSegmentEntity, detail: SpeakerDetail,
                           store: RecorderApp, install: () -> Unit, close: () -> Unit) {
    val memory = store.speakers.memory
    val people by remember(memory) { memory.people.list() }.collectAsStateWithLifecycle(emptyList())
    val model by store.speakerModel.state.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val current = remember(segment) { detail.turns.speakerAt(segment.startMs, segment.endMs) }
    var selected by remember { mutableIntStateOf(current) }
    var name by remember(selected) { mutableStateOf(detail.names[selected].orEmpty()) }
    val linked = detail.matches.find { it.match.speaker == selected }
    var consent by remember(selected, linked?.match?.personId) { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(action: suspend () -> Boolean) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                if (!action()) android.widget.Toast.makeText(context,
                    "已保存修改。没有新增有效样本，请换一段清晰、未重复的录音。", android.widget.Toast.LENGTH_LONG).show()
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
                Text("选好说话人后，点下方「只调整本句」即可纠正。", color = muted)
                for (who in listOf(1, 2, 3, 0)) {
                    TextButton({ selected = who }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !saving) {
                        Text((if (selected == who) "✓ " else "") + detail.names.label(who))
                    }
                }
                if (selected != 0) {
                    val group = "说话人 ${'A' + (selected - 1)}"
                    Text("$group · 整组设置")
                    if (linked != null) {
                        val source = when (linked.match.matchSource) {
                            "AUTO" -> "自动识别"
                            "CANDIDATE" -> "可能是"
                            else -> "已关联"
                        }
                        Text("$source：${linked.name} #${linked.match.personId}")
                        if (linked.match.matchSource != "MANUAL") {
                            TextButton({ save { memory.assign(id, selected, linked.name, linked.match.personId, false) } },
                                enabled = !saving) { Text("确认关联（不新增声纹）") }
                        }
                    }
                    OutlinedTextField(name, { if (it.length <= 24) name = it }, singleLine = true,
                        enabled = !saving, label = { Text("姓名或搜索已有的人物") })
                    TextButton({ save { memory.local(id, selected, name.trim()); true } },
                        enabled = !saving && name.isNotBlank()) { Text("只改本条录音显示名") }
                    HorizontalDivider()
                    Text("保存到人物", modifier = Modifier.padding(vertical = 8.dp))
                    Text("姓名、关联和声纹仅保存在本机，录音和声纹不会上传。删除人物会删除其全部声纹，删除录音会删除源自该录音的声纹。声纹用于以后识别，可能认错。请先征得本人同意。")
                    if (model == ModelState.Ready) {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Checkbox(consent, { consent = it }, enabled = !saving)
                            Text("保存声纹，用于以后识别")
                        }
                    } else {
                        TextButton(install, enabled = !saving) { Text("安装内置模型后可保存声纹") }
                    }
                    val learn = consent && model == ModelState.Ready
                    val scopeLabel = if (learn) "保存声纹" else "仅保存姓名"
                    for (person in people.filter { it.name.contains(name.trim()) }) {
                        TextButton({ save { memory.assign(id, selected, person.name, person.id, learn) } },
                            enabled = !saving) { Text("关联 ${person.name} #${person.id} · $scopeLabel") }
                    }
                    TextButton({ save { memory.assign(id, selected, name.trim(), null, learn) } },
                        enabled = !saving && name.isNotBlank()) { Text("新建人物 · $scopeLabel") }
                    if (learn && selected != current && linked?.match?.matchSource == "MANUAL")
                        Text("只调整本句时，也会为 ${linked.name} 补充本句声纹。")
                    if (saving) Text("正在保存…")
                }
                if (error) Text("未能保存，请重试", color = red)
            }
        },
        confirmButton = {
            TextButton({ save {
                val target = linked?.match?.takeIf { consent && model == ModelState.Ready && it.matchSource == "MANUAL" }
                memory.correct(SpeakerTurn(id, segment.startMs, segment.endMs, selected, true), target?.personId)
            } },
                enabled = !saving && selected != current && segment.endMs > segment.startMs) { Text("只调整本句") }
        },
        dismissButton = { TextButton(close, enabled = !saving) { Text("取消") } })
}
