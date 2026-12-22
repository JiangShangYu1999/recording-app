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
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
private fun version(): String {
    val context = LocalContext.current
    return remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
}

@Composable
private fun Option(icon: ImageVector, title: String, subtitle: String? = null, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = click)
        .heightIn(min = 66.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).panel(14), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(21.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = muted)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = muted)
    }
}

@Composable
fun MyDrawer(model: ProfileModel, close: () -> Unit, go: (String) -> Unit) {
    val profile by model.saved.collectAsStateWithLifecycle()
    val bars = WindowInsets.safeDrawing.asPaddingValues()
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().semantics { paneTitle = "我的" }) {
            val width = minOf(312.dp, maxWidth - 48.dp)
            Row(Modifier.fillMaxSize()) {
                Surface(Modifier.width(width).fillMaxHeight(),
                    shape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp), color = Color.White, contentColor = ink) {
                    Column(Modifier.padding(horizontal = 18.dp)
                        .padding(bottom = bars.calculateTopPadding() + bars.calculateBottomPadding())) {
                        IconButton(close, Modifier.align(Alignment.End)) {
                            Box(Modifier.size(38.dp).background(paper, CircleShape), contentAlignment = Alignment.Center) {
                                Icon(Icons.Outlined.Close, "关闭我的")
                            }
                        }
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            Row(Modifier.fillMaxWidth().panel(20).clickable(role = Role.Button, onClickLabel = "个人资料") {
                                go("个人资料")
                            }.background(paper).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Avatar(profile, model, 48)
                                Text(profile.name, Modifier.weight(1f).padding(horizontal = 10.dp)
                                    .semantics { contentDescription = "个人资料" }, fontWeight = FontWeight.Bold)
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null)
                            }
                            Spacer(Modifier.height(22.dp))
                            Option(Icons.Outlined.Settings, "设置") { go("设置") }
                            Option(Icons.Outlined.Info, "帮助与反馈") { go("帮助与反馈") }
                        }
                        Text("版本 ${version()}", Modifier.padding(vertical = 18.dp), color = muted, fontSize = 12.sp)
                    }
                }
                Box(Modifier.fillMaxHeight().weight(1f).clickable(role = Role.Button, onClickLabel = "关闭我的", onClick = close))
            }
        }
    }
}

@Composable
internal fun EmptyPeople(newRecording: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text("人物", Modifier.fillMaxWidth().semantics { heading() }, fontWeight = FontWeight.Bold, fontSize = 22.sp)
        Spacer(Modifier.height(96.dp))
        Wave(92, ink)
        Text("还没有人物", Modifier.padding(top = 22.dp).semantics { heading() }, fontSize = 21.sp, fontWeight = FontWeight.Bold)
        Text("在录音详情点「纠正」，可以把说话人保存到人物。", Modifier.padding(vertical = 18.dp))
        Button(newRecording, Modifier.widthIn(min = 176.dp).heightIn(min = 52.dp)) { Text("去录音") }
    }
}

@Composable
internal fun SettingsPage(page: String, back: () -> Unit, go: (String) -> Unit, store: RecorderApp) {
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        PageTitle(page, null, back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            when (page) {
                "设置" -> {
                    val context = LocalContext.current
                    var granted by remember { mutableStateOf(false) }
                    LifecycleResumeEffect(Unit) {
                        granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        onPauseOrDispose { }
                    }
                    Option(Icons.Outlined.Settings, "系统权限设置", if (granted) "麦克风已允许" else "麦克风未允许") {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                        try { context.startActivity(intent) }
                        catch (_: android.content.ActivityNotFoundException) { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                    }
                    HorizontalDivider(color = line)
                    Option(Icons.Outlined.Settings, TRANSCRIPTION_MODEL_PAGE) { go(TRANSCRIPTION_MODEL_PAGE) }
                    HorizontalDivider(color = line)
                    Option(Icons.Outlined.Settings, SPEAKER_MODEL_PAGE) { go(SPEAKER_MODEL_PAGE) }
                    HorizontalDivider(color = line)
                    Option(Icons.Outlined.Email, "帮助与反馈") { go("帮助与反馈") }
                    HorizontalDivider(color = line)
                    Option(Icons.Outlined.Lock, "隐私政策") { go("隐私政策") }
                    HorizontalDivider(color = line)
                    Option(Icons.AutoMirrored.Outlined.List, "用户协议") { go("用户协议") }
                    HorizontalDivider(color = line)
                    Option(Icons.Outlined.Info, "关于我们", "版本 ${version()}") { go("关于我们") }
                }
                TRANSCRIPTION_MODEL_PAGE -> LocalModelSettings(store.localModel)
                SPEAKER_MODEL_PAGE -> LocalModelSettings(store.speakerModel)
                "帮助与反馈" -> Feedback()
                "关于我们" -> {
                    Text("我的录音", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                    Text("当前版本 ${version()}", Modifier.padding(top = 12.dp), color = muted)
                }
                else -> Text(if (page == "隐私政策") "隐私政策将在正式上架前提供。" else "协议内容将在正式上架前提供。")
            }
        }
    }
}

@Composable
private fun Feedback() {
    var type by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    var contact by rememberSaveable { mutableStateOf("") }
    val colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = Color.White,
        focusedContainerColor = Color.White, unfocusedBorderColor = line)
    Text("反馈类型", Modifier.padding(vertical = 12.dp), fontWeight = FontWeight.Bold)
    listOf("录音问题", "转写问题", "界面建议", "其他").chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEach { label ->
                Button({ type = label }, Modifier.weight(1f).heightIn(min = 48.dp).semantics { selected = type == label },
                    contentPadding = PaddingValues(8.dp), colors = ButtonDefaults.buttonColors(if (type == label) lime else Color.White, ink)) {
                    Text(label)
                }
            }
        }
    }
    Text("反馈内容", Modifier.padding(vertical = 12.dp), fontWeight = FontWeight.Bold)
    OutlinedTextField(content, { content = it }, Modifier.fillMaxWidth().semantics { contentDescription = "反馈内容" },
        minLines = 5, maxLines = 9, placeholder = { Text("请描述遇到的问题或建议") },
        colors = colors, shape = RoundedCornerShape(16.dp), isError = content.isNotEmpty() && content.isBlank())
    if (content.isNotEmpty() && content.isBlank()) Text("请输入反馈内容", color = red)
    OutlinedTextField(contact, { contact = it }, Modifier.fillMaxWidth().padding(top = 14.dp),
        label = { Text("联系方式（选填）") }, singleLine = true, colors = colors, shape = RoundedCornerShape(16.dp))
    Text("反馈提交渠道尚未开放。", Modifier.padding(vertical = 16.dp), color = muted, fontSize = 13.sp)
    Button({}, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = false) { Text("提交反馈") }
}
