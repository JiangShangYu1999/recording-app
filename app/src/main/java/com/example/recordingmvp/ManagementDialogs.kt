package com.example.recordingmvp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManagementDialogs(model: RecorderViewModel, items: List<RecordingEntity>) {
    val active by model.management.collectAsStateWithLifecycle()
    val state = active ?: return
    val record = state.record
    LaunchedEffect(state, items) {
        if (state.checkMissing(items)) model.closeIfMissing(state)
    }
    val close = { model.show(null) }
    when (state.panel) {
        Panel.Menu, Panel.Info -> ModalBottomSheet(onDismissRequest = close, containerColor = Color.White,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)) {
                if (state.panel == Panel.Menu) {
                    Text("录音操作", Modifier.padding(bottom = 12.dp).semantics { heading() }, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    listOf(Panel.Rename to "重命名", Panel.Info to "录音信息", Panel.Delete to "删除录音").forEach { (panel, label) ->
                        val color = if (panel == Panel.Delete) red else ink
                        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { model.show(state.copy(panel = panel)) }
                            .heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(when (panel) {
                                Panel.Rename -> Icons.Outlined.Edit
                                Panel.Info -> Icons.Outlined.Info
                                else -> Icons.Outlined.Delete
                            }, null, tint = color)
                            Text(label, Modifier.padding(start = 16.dp), color = color)
                        }
                        if (panel != Panel.Delete) HorizontalDivider(color = line)
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("录音信息", Modifier.weight(1f).semantics { heading() }, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        IconButton(close) { Icon(Icons.Outlined.Close, "关闭") }
                    }
                    listOf("录音标题" to record.title, "录制时间" to date(record.createdAt, "yyyy年M月d日 HH:mm"),
                        "时长" to durationText(record.durationMs), "文件大小" to fileSize(record.bytes),
                        "文字稿" to "还未生成").forEach { (label, value) ->
                        Text(label, Modifier.padding(top = 14.dp), fontSize = 13.sp, color = muted)
                        Text(value, Modifier.padding(vertical = 8.dp), fontWeight = FontWeight.SemiBold)
                        HorizontalDivider(color = line)
                    }
                }
            }
        }
        Panel.Rename -> RenameDialog(record, state, close) { model.submit(it) }
        Panel.Delete -> AlertDialog(onDismissRequest = close, containerColor = Color.White,
            title = { Text("删除这段录音？", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("删除后无法恢复，录音和文字内容会一起删除。")
                    state.error?.let { Failure(it) }
                }
            },
            dismissButton = {
                val cancel = remember { FocusRequester() }
                CancelButton(close, state.busy, Modifier.focusRequester(cancel))
                LaunchedEffect(Unit) { cancel.requestFocus() }
            },
            confirmButton = {
                Button({ model.submit() }, Modifier.heightIn(min = 48.dp), enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(Color(0xFFFBE8E3), red)) {
                    Text(if (state.busy) "删除中…" else if (state.error != null) "重试删除" else "删除")
                }
            })
    }
}

@Composable
private fun CancelButton(close: () -> Unit, busy: Boolean, modifier: Modifier = Modifier) {
    Button(close, modifier.heightIn(min = 48.dp), enabled = !busy, colors = ButtonDefaults.buttonColors(soft, ink)) {
        Text("取消")
    }
}

@Composable
private fun Failure(message: String) {
    Text(message, Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = red, fontSize = 13.sp)
}

@Composable
private fun RenameDialog(record: RecordingEntity, state: Management, close: () -> Unit, save: (String) -> Unit) {
    var draft by rememberSaveable(record.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(record.title, TextRange(0, record.title.length)))
    }
    val error = titleError(draft.text)
    val focus = remember { FocusRequester() }
    val enabled = error == null && !state.busy
    AlertDialog(onDismissRequest = close, containerColor = Color.White,
        title = { Text("重命名", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
        text = {
            val keyboard = LocalSoftwareKeyboardController.current
            LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth().focusRequester(focus)
                    .semantics { contentDescription = "录音标题" },
                    singleLine = true, readOnly = state.busy, isError = error != null, shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (enabled) save(draft.text) }))
                Text("${titleLength(draft.text)} / 30", Modifier.align(Alignment.End).padding(top = 6.dp),
                    fontSize = 12.sp, color = muted)
                (error ?: state.error)?.let { Failure(it) }
            }
        },
        dismissButton = { CancelButton(close, state.busy) },
        confirmButton = {
            Button({ save(draft.text) }, Modifier.heightIn(min = 48.dp), enabled = enabled) {
                Text(if (state.busy) "保存中…" else if (state.error != null) "重试" else "保存")
            }
        })
}
