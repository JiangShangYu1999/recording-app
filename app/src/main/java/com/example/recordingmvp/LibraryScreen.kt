package com.example.recordingmvp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.platform.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

@Composable
fun RecordingRow(record: RecordingEntity, open: (RecordingEntity) -> Unit, detail: (Long) -> Unit, home: Boolean = false,
                 excerpt: String? = null) {
    val large = LocalDensity.current.fontScale >= 1.2
    val narrow = LocalConfiguration.current.screenWidthDp <= 340
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { detail(record.id) }
        .heightIn(min = if (large) 116.dp else 78.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(if (narrow) 40.dp else 44.dp).panel(14), contentAlignment = Alignment.Center) { Wave(26, ink) }
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(record.title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 24.sp,
                maxLines = if (large || narrow) 2 else 1, overflow = TextOverflow.Ellipsis)
            if (excerpt != null) {
                Text(excerpt, fontSize = 14.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val time = if (home) "" else "  ·  " + date(record.createdAt, "M月d日 HH:mm")
            Text(clock(record.durationMs) + time, color = muted, fontSize = 12.sp, lineHeight = 19.sp)
        }
        IconButton({ open(record) }) {
            Icon(Icons.Outlined.MoreVert, "更多操作，${record.title}", tint = muted)
        }
    }
    HorizontalDivider(Modifier.padding(start = 56.dp), color = line)
}

@Composable
fun PageTitle(title: String, subtitle: String?, back: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) {
            Box(Modifier.size(40.dp).panel(14), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "返回")
            }
        }
        Column(Modifier.padding(start = 10.dp)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 30.sp)
            if (subtitle != null) Text(subtitle, color = muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun ListMessage(title: String, hint: String, action: String? = null, modify: (() -> Unit)? = null, click: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Wave(88, ink)
        Text(title, fontWeight = FontWeight.Bold, fontSize = 20.sp)
        Text(hint, color = muted, fontSize = 13.sp)
        if (modify != null && action != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(click, Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(8.dp),
                    colors = ButtonDefaults.buttonColors(Color.White, ink)) { Text(action) }
                Button(modify, Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(8.dp)) { Text("修改关键词") }
            }
        } else if (action != null) Button(click, Modifier.heightIn(min = 48.dp).widthIn(min = 168.dp)) { Text(action) }
    }
}

@Composable
fun LibraryScreen(records: List<RecordingEntity>, back: () -> Unit, go: (String) -> Unit, newRecording: () -> Unit, open: (RecordingEntity) -> Unit, detail: (Long) -> Unit) {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) { while (true) { delay(30000); today = LocalDate.now() } }
    // Room already orders the records by descending creation time.
    val listState = rememberLazyListState()
    val groups = remember(records, today) { records.groupBy { dayGroup(it.createdAt, today) } }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        PageTitle("全部录音", "共 ${records.size} 段", back)
        Row(Modifier.fillMaxWidth().panel(16).clickable(role = Role.Button) { go("搜索") }
            .heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Search, null, tint = muted)
            Text("搜索标题或转写内容", Modifier.padding(start = 10.dp), color = muted, fontSize = 14.sp)
        }
        if (records.isEmpty()) ListMessage("还没有录音", "完成第一段录音后，会按日期显示在这里", "开始第一段录音") { newRecording() }
        else LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
            groups.forEach { (group, rows) ->
                item(key = group) {
                    Text("$group  ·  ${rows.size} 段", Modifier.padding(top = 22.dp, bottom = 4.dp)
                        .semantics { heading() }, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                items(rows, key = { it.id }) { RecordingRow(it, open, detail) }
            }
        }
    }
}

private data class Matches(val rows: List<SearchResult> = emptyList(), val error: Boolean = false)

@Composable
fun SearchScreen(dao: LibraryDao, back: () -> Unit, open: (RecordingEntity) -> Unit, detail: (Long, SearchHit?) -> Unit) {
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    val query = field.text
    var attempt by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun edit() { focus.requestFocus(); keyboard?.show() }
    fun clear() { field = TextFieldValue(); edit() }
    LaunchedEffect(Unit) { if (query.isEmpty()) edit() }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        PageTitle("搜索", null) { keyboard?.hide(); back() }
        OutlinedTextField(field, { field = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
            shape = RoundedCornerShape(16.dp), placeholder = { Text("搜索标题或转写内容", fontSize = 14.sp) },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = if (query.isEmpty()) null else {
                { IconButton(::clear) { Icon(Icons.Outlined.Close, "清除搜索") } }
            },
            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color.White,
                unfocusedContainerColor = Color.White, unfocusedBorderColor = line),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }))
        if (query.isBlank()) {
            ListMessage("输入相关关键词", "按录音标题或已生成的文字稿查找")
        } else key(query.trim(), attempt) {
            val flow = remember { dao.search(searchPattern(query)).map { Matches(it) }.catch {
                if (it is CancellationException) throw it
                emit(Matches(error = true))
            } }
            val resultsState = rememberLazyListState()
            val result by flow.collectAsStateWithLifecycle(null)
            val matches = result
            when {
                matches == null -> Unit
                matches.error -> ListMessage("搜索暂时不可用", "请稍后再试", "重试") { attempt++ }
                matches.rows.isEmpty() -> ListMessage("没有找到相关录音", "试试其他关键词", "清除搜索", {
                    field = field.copy(selection = TextRange(0, query.length))
                    edit()
                }, ::clear)
                else -> LazyColumn(state = resultsState, contentPadding = PaddingValues(bottom = 24.dp)) {
                    item(key = "count") {
                        Text("${matches.rows.size} 条相关录音", Modifier.padding(top = 20.dp), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                    items(matches.rows, key = { it.record.id }) { result ->
                        val hit = result.hit
                        val excerpt = remember(hit, query) {
                            hit?.let { clock(it.startMs) + "  " + searchExcerpt(it.text, query) }
                        }
                        RecordingRow(result.record, { keyboard?.hide(); open(it) }, {
                            keyboard?.hide()
                            detail(it, hit)
                        }, excerpt = excerpt)
                    }
                }
            }
        }
    }
}
