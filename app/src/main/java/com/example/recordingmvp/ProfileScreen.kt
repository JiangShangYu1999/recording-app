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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun Avatar(profile: Profile, model: ProfileModel, size: Int) {
    val name = profile.avatar
    var image by remember(name) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(name) {
        if (name != null) image = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(model.avatarFile(name).path)
        }
    }
    Box(Modifier.size(size.dp).clip(CircleShape).background(soft).clearAndSetSemantics {},
        contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap == null) Text(initial(profile.name), fontWeight = FontWeight.Bold, fontSize = (size * .38f).sp)
        else Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(model: ProfileModel, back: () -> Unit) {
    val saved by model.saved.collectAsStateWithLifecycle()
    val editing by model.editor.collectAsStateWithLifecycle()
    val unreadable by model.unreadable.collectAsStateWithLifecycle()
    var started by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri -> uri?.let(model::select) }
    LaunchedEffect(editing != null) {
        if (editing != null) started = true else if (started) back() else model.begin()
    }
    val state = editing
    if (state == null) {
        if (unreadable) Column(Modifier.padding(20.dp)) {
            PageTitle("个人资料", null, back)
            Text("暂时无法读取资料。")
            Button(model::begin, Modifier.heightIn(min = 48.dp)) { Text("重试") }
        }
        return
    }
    val draft = state.draft
    val error = nicknameError(draft.name)
    val dirty = draft.changed(saved)
    fun leave() {
        if (state.busy) return
        if (dirty) confirm = true else model.finish(false)
    }
    BackHandler { leave() }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        PageTitle("个人资料", null, ::leave)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(Modifier.semantics { contentDescription = if (draft.avatar == null) "默认头像" else "已选择的头像" }) {
                Avatar(draft, model, 80)
            }
            Text(draft.name.trim().ifEmpty { saved.name }, fontWeight = FontWeight.Bold, fontSize = 17.sp,
                maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button({ sheet = true }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = !state.busy,
                    contentPadding = PaddingValues(8.dp)) { Text("更换头像") }
                Button({ model.change(draft.resetAvatar()) }, Modifier.weight(1f).heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(Color.White, ink), enabled = !state.busy,
                    contentPadding = PaddingValues(8.dp)) { Text("恢复默认") }
            }
            Text("昵称", Modifier.fillMaxWidth().padding(top = 10.dp), fontWeight = FontWeight.Bold)
            OutlinedTextField(draft.name, { model.change(draft.copy(name = it)) },
                Modifier.fillMaxWidth().semantics { contentDescription = "昵称" }, singleLine = true,
                placeholder = { Text("请输入昵称") }, readOnly = state.busy, isError = error != null,
                shape = RoundedCornerShape(14.dp), colors = OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = Color.White, focusedContainerColor = Color.White, unfocusedBorderColor = line))
            Row(Modifier.fillMaxWidth()) {
                Text(error.orEmpty(), Modifier.weight(1f), color = red, fontSize = 13.sp)
                Text("${titleLength(draft.name)} / 12", fontSize = 13.sp, color = muted)
            }
            Text("资料只保存在这台设备上", Modifier.fillMaxWidth(), color = muted, fontSize = 13.sp)
            if (state.error != null) Text(state.error, Modifier.fillMaxWidth().semantics {
                liveRegion = LiveRegionMode.Polite
            }, color = red)
            Button({ model.finish(true) }, Modifier.padding(top = 14.dp).fillMaxWidth().heightIn(min = 52.dp),
                enabled = dirty && error == null && !state.busy) {
                Text(when {
                    state.busy -> "处理中…"
                    state.error == "保存失败，修改已保留。" -> "重试保存"
                    else -> "保存"
                })
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = Color.White,
        title = { Text("放弃未保存的修改？", fontSize = 20.sp, fontWeight = FontWeight.Bold) },
        text = { Text("昵称或头像的修改不会保存。") },
        dismissButton = { TextButton({ confirm = false }) { Text("继续编辑") } },
        confirmButton = { TextButton({ confirm = false; model.finish(false) }) { Text("放弃修改", color = red) } })
    if (sheet) ModalBottomSheet(onDismissRequest = { sheet = false }, containerColor = Color.White,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("选择头像", fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Button({
                sheet = false
                try {
                    if (PickVisualMedia.isPhotoPickerAvailable(context))
                        picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                    else model.pickerUnavailable()
                } catch (_: android.content.ActivityNotFoundException) {
                    model.pickerUnavailable()
                }
            }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("从相册选择") }
            Button({ sheet = false; model.change(draft.resetAvatar()) }, Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(soft, ink)) { Text("恢复默认头像") }
            TextButton({ sheet = false }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("取消") }
        }
    }
}
