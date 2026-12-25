package com.example.recordingmvp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val colors = listOf(Color(0xffdaf3a1), Color(0xffbfe6fa), Color(0xffffd6bc), Color(0xffe5d5ff))
private val preferences = mapOf("NORMAL" to "正常识别", "FOCUS" to "重点关注", "IGNORE" to "忽略此人")

@Composable
private fun Initial(name: String, color: Int) {
    Box(Modifier.size(42.dp).background(colors.getOrElse(color) { colors.first() }, CircleShape),
        contentAlignment = Alignment.Center) {
        Text(name.trim().let { if (it.isEmpty()) "?" else it.substring(0, it.offsetByCodePoints(0, 1)) },
            fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

@Composable
internal fun PeoplePage(dao: PeopleDao, detail: (Long, SearchHit?) -> Unit, newRecording: () -> Unit) {
    val rows by remember(dao) { dao.list() }.collectAsStateWithLifecycle(null)
    val people = rows ?: return
    if (people.isEmpty()) return EmptyPeople(newRecording)
    var selected by rememberSaveable { mutableStateOf<Long?>(null) }
    var mode by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = people.filter { listOf(it.name, it.tags, it.note).any { field -> field.contains(query.trim(), true) } }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("人物 · ${people.size}", Modifier.padding(vertical = 14.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("搜索姓名、标签或备注") })
        }
        if (shown.isEmpty()) item { Text("没有匹配的人物") }
        items(shown, key = { it.id }) { person ->
            Column(Modifier.fillMaxWidth().panel(18).padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Initial(person.name, person.color)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text("${person.name}  #${person.id}", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(preferences[person.preference].orEmpty() + when (person.samples) {
                            0 -> " · 仅姓名"
                            1 -> " · 1 条声纹，样本不足"
                            else -> " · ${person.samples} 条声纹"
                        }, fontSize = 13.sp, color = muted)
                    }
                    TextButton({ selected = person.id; mode = "编辑" }) { Text("编辑") }
                }
                if (person.tags.isNotBlank()) Text(person.tags, fontWeight = FontWeight.Medium)
                if (person.note.isNotBlank()) Text(person.note, color = muted, maxLines = 2)
                Row {
                    for (action in listOf("录音", "对话", "声纹", "更多")) {
                        TextButton({ selected = person.id; mode = action }, Modifier.weight(1f),
                            contentPadding = PaddingValues(2.dp)) {
                            Text(if (action == "录音") "录音 ${person.recordings}" else action)
                        }
                    }
                }
            }
        }
    }
    val person = people.find { it.id == selected } ?: return
    key(person.id, mode) {
        PersonDialog(dao, people, person, mode, { mode = it }, detail) { selected = null }
    }
}

@Composable
private fun PersonDialog(dao: PeopleDao, people: List<PersonRow>, person: PersonRow, mode: String,
    change: (String) -> Unit, detail: (Long, SearchHit?) -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf(person.name) }
    var note by rememberSaveable { mutableStateOf(person.note) }
    var tags by rememberSaveable { mutableStateOf(person.tags) }
    var color by rememberSaveable { mutableIntStateOf(person.color) }
    var preference by rememberSaveable { mutableStateOf(person.preference) }
    var target by remember { mutableStateOf<PersonRow?>(null) }
    var sample by remember { mutableStateOf<SampleRow?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val id = person.id
    fun submit(block: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                block()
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
        title = { Text("$mode · ${person.name} #$id", maxLines = 2) },
        text = {
            Column {
                when (mode) {
                    "编辑" -> Column(Modifier.verticalScroll(rememberScrollState())) {
                        Row {
                            colors.indices.forEach { i ->
                                IconButton({ color = i }, enabled = !saving) {
                                    Initial(if (color == i) "✓" else name, i)
                                }
                            }
                        }
                        OutlinedTextField(name, { if (it.length <= 24) name = it }, singleLine = true, label = { Text("姓名") })
                        OutlinedTextField(tags, { if (it.length <= 80) tags = it }, label = { Text("标签，用空格分隔") })
                        OutlinedTextField(note, { if (it.length <= 300) note = it }, label = { Text("备注") })
                        Text("开启详情页的人物筛选后生效。只影响文字稿显示，原音不变。", color = muted)
                        preferences.forEach { (value, label) ->
                            TextButton({ preference = value }, enabled = !saving) {
                                Text(if (value == preference) "✓ $label" else label)
                            }
                        }
                    }
                    "更多" -> Column {
                        TextButton({ change("合并") }, enabled = people.size > 1) { Text("合并到其他人物") }
                        TextButton({ change("删除") }) { Text("删除人物", color = red) }
                    }
                    "删除" -> Text("将删除此人物、全部声纹和关联。原始录音、文字稿和本地显示名保留。")
                    "合并" -> if (target != null) {
                        Text("将当前人物合并到 ${target?.name} #${target?.id}。保留对方资料和偏好，当前人物资料将删除。转移全部关联，声纹最多保留 30 条。原录音不变，合并无法撤销。")
                    } else LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(people.filter { it.id != id }) { other ->
                            TextButton({ target = other }) { Text("合并到 ${other.name} #${other.id}") }
                        }
                    }
                    "录音" -> {
                        val records by remember { dao.recordings(id) }.collectAsStateWithLifecycle(emptyList())
                        if (records.isEmpty()) Text("暂无关联录音")
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(records) { item ->
                                TextButton({ detail(item.id, null) }) { Text(item.title + " · " + date(item.createdAt, "MM-dd HH:mm")) }
                            }
                        }
                    }
                    "声纹" -> if (sample != null) {
                        Text("删除来自「${sample?.title}」的这条声纹？原始录音、人物关联和文字稿保留。")
                    } else {
                        val samples by remember { dao.samples(id) }.collectAsStateWithLifecycle(emptyList())
                        Text("${person.samples} 条样本 · ${person.sampleMs / 1000.0} 秒 · ${person.sources} 段录音")
                        Text(when {
                            samples.isEmpty() -> "在录音详情点说话人姓名，确认身份并勾选保存声纹。"
                            person.sources == 1 -> "样本来自同一段录音，建议补充其他环境的清晰人声。"
                            else -> "可回听并删除有其他人插话或噪声较大的样本。"
                        }, color = muted, fontSize = 13.sp)
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(samples, key = { it.id }) { row ->
                                Text(row.title)
                                Row {
                                    TextButton({ detail(row.recordingId, SearchHit(-1, row.startMs, "")) }, Modifier.weight(1f)) {
                                        val source = if (row.source == "MANUAL_NAME") "命名" else "纠正"
                                        Text("$source · 回听 ${clock(row.startMs)}–${clock(row.endMs)}")
                                    }
                                    TextButton({ sample = row }) { Text("删除", color = red) }
                                }
                            }
                        }
                    }
                    "对话" -> {
                        var query by rememberSaveable { mutableStateOf("") }
                        OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("搜索此人说过的话") })
                        val lines by remember(query) {
                            dao.lines(id, searchPattern(query)).map { rows ->
                                rows.flatMap { row ->
                                    TranscriptSegmentEntity(row.segmentId, 0, 0, row.startMs, row.endMs, row.text, 0, row.timings)
                                        .bySpeaker(row.turns).filter {
                                            row.turns.speakerAt(it.startMs, it.endMs) == row.speaker &&
                                                it.text.contains(query.trim(), true)
                                        }.map { row.copy(startMs = it.startMs, endMs = it.endMs, text = it.text) }
                                }
                            }.flowOn(Dispatchers.Default)
                        }.collectAsStateWithLifecycle(emptyList())
                        if (lines.isEmpty()) Text("没有匹配的句段")
                        LazyColumn(Modifier.heightIn(max = 300.dp)) {
                            items(lines, key = { "${it.segmentId}:${it.startMs}" }) { line ->
                                TextButton({ detail(line.recordingId, SearchHit(-1, line.startMs, line.text)) }) {
                                    Text("${line.title} · ${clock(line.startMs)}\n${searchExcerpt(line.text, query)}", maxLines = 4)
                                }
                            }
                        }
                    }
                }
                if (error) Text("操作失败，数据可能已变化，请重新打开核对。", color = red)
            }
        },
        confirmButton = {
            when {
                mode == "编辑" -> TextButton({ submit {
                    check(dao.edit(id, name.trim(), note.trim(), tags.trim(), color, preference, System.currentTimeMillis()) == 1)
                } }, enabled = !saving && name.isNotBlank()) { Text("保存") }
                mode == "删除" -> TextButton({ submit { check(dao.remove(id) == 1) } }, enabled = !saving) { Text("确认删除") }
                target != null -> TextButton({ submit { dao.merge(id, requireNotNull(target).id) } }, enabled = !saving) { Text("确认合并") }
                sample != null -> TextButton({ submit { check(dao.removeSample(id, requireNotNull(sample).id) == 1) } },
                    enabled = !saving) { Text("确认删除") }
            }
        },
        dismissButton = { TextButton(close, enabled = !saving) { Text("关闭") } })
}
