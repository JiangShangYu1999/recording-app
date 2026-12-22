package com.example.recordingmvp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PeoplePage(dao: PeopleDao, detail: (Long) -> Unit, newRecording: () -> Unit) {
    val rows by remember(dao) { dao.list() }.collectAsStateWithLifecycle(null)
    val people = rows ?: return
    if (people.isEmpty()) return EmptyPeople(newRecording)
    var selected by remember { mutableStateOf<Long?>(null) }
    var mode by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("人物", Modifier.padding(top = 20.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        items(people, key = { it.id }) { person ->
            Column(Modifier.fillMaxWidth().panel(18).padding(14.dp)) {
                Text(person.name, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                val status = when (person.samples) {
                    0 -> "仅姓名 · 暂无可用声纹样本"
                    1 -> "1 条声纹 · 样本不足"
                    else -> "${person.samples} 条声纹"
                }
                Text("编号 ${person.id} · $status", color = muted, fontSize = 13.sp)
                Row {
                    for (action in listOf("关联录音", "改名", "删除")) {
                        TextButton({ selected = person.id; mode = action }, Modifier.weight(if (action == "关联录音") 2f else 1f)) {
                            Text(if (action == "关联录音") "关联录音 ${person.recordings}" else action,
                                color = if (action == "删除") red else ink)
                        }
                    }
                }
            }
        }
    }
    val person = people.find { it.id == selected } ?: return
    val scope = rememberCoroutineScope()
    var name by remember(person.id, mode) { mutableStateOf(person.name) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!saving) selected = null },
        title = { Text("$mode · ${person.name}") },
        text = {
            Column {
                when (mode) {
                    "改名" -> OutlinedTextField(name, { if (it.length <= 24) name = it }, enabled = !saving,
                        singleLine = true, label = { Text("人物姓名") })
                    "删除" -> Text("将删除此人物、全部声纹和录音关联。原始录音、文字稿和录音内的本地显示名会保留。")
                    else -> {
                        val recordings by remember(person.id) { dao.recordings(person.id) }.collectAsStateWithLifecycle(emptyList())
                        if (recordings.isEmpty()) Text("暂无关联录音")
                        LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            items(recordings, key = { it.id }) { item ->
                                TextButton({ selected = null; detail(item.id) }, Modifier.fillMaxWidth()) {
                                    Text(item.title + " · " + date(item.createdAt, "MM-dd HH:mm"))
                                }
                            }
                        }
                    }
                }
                if (error) Text("操作失败，请重试", color = red)
            }
        },
        confirmButton = {
            if (mode != "关联录音") TextButton({
                saving = true
                scope.launch {
                    try {
                        val changed = if (mode == "删除") dao.remove(person.id)
                            else dao.rename(person.id, name.trim(), System.currentTimeMillis())
                        check(changed == 1)
                        selected = null
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        error = true
                    } finally { saving = false }
                }
            }, enabled = !saving && name.isNotBlank()) { Text(if (mode == "删除") "确认删除" else "保存") }
        },
        dismissButton = { TextButton({ selected = null }, enabled = !saving) { Text("关闭") } })
}

