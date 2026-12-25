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
import kotlinx.coroutines.delay
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.lifecycle.compose.collectAsStateWithLifecycle

val paper = Color(0xFFF4F5EF)
val ink = Color(0xFF181B16)
val muted = Color(0xFF50574C)
val lime = Color(0xFFD7F76B)
val soft = Color(0xFFE7E9E0)
val red = Color(0xFFAE382A)
val line = Color(0xFFD8DCD1)
fun Modifier.panel(radius: Int = 18) = clip(RoundedCornerShape(radius.dp))
    .background(Color.White).border(1.dp, line, RoundedCornerShape(radius.dp))

@Composable
fun Wave(width: Int, color: Color, levels: List<Float>? = null) {
    val dense = levels != null
    Row(Modifier.width(width.dp).height((width / if (dense) 5 else 2).dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        val heights = if (levels == null) listOf(32,64,94,61,29) else List(15) {
            10 + ((levels.getOrNull(it + levels.size - 15) ?: 0f) * 85).toInt()
        }
        heights.forEach {
            Spacer(Modifier.fillMaxHeight(it / 100f).width((width / if (dense) 26f else 9f).dp).background(color, CircleShape))
        }
    }
}

@Composable
fun Navigation(route: String, active: Boolean, go: (String) -> Unit) {
    HorizontalDivider(color = line)
    Row(Modifier.fillMaxWidth().heightIn(min = if (LocalDensity.current.fontScale > 1.15) 78.dp else 70.dp),
        verticalAlignment = Alignment.CenterVertically) {
        listOf("首页", "录音", "人物").forEach { label ->
            val current = route == label
            Column(Modifier.weight(1f).clickable(role = Role.Button) { go(label) }
                .padding(vertical = 5.dp).semantics { selected = current }, horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(40.dp).background(if (label == "录音") soft else Color.Transparent, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center) {
                    if (label == "录音") Icon(painterResource(R.drawable.mic), null, Modifier.size(21.dp), tint = if (active) red else ink)
                    else Icon(if (label == "首页") Icons.Outlined.Home else Icons.Outlined.Person, null)
                }
                Spacer(Modifier.size(32.dp, 3.dp).background(if (current) lime else Color.Transparent))
                Text(label, fontSize = 11.sp, lineHeight = 16.sp, fontWeight = if (current) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Home(items: List<RecordingEntity>, session: Session, go: (String) -> Unit, open: (RecordingEntity) -> Unit, detail: (Long) -> Unit,
         profiles: ProfileModel, avatarFocus: FocusRequester, newRecording: () -> Unit, showDrawer: () -> Unit) {
    val profile by profiles.saved.collectAsStateWithLifecycle()
    val large = LocalDensity.current.fontScale >= 1.2
    val narrow = LocalConfiguration.current.screenWidthDp <= 340
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(10000) } }
    val today = date(now, "yyyyMMdd")
    val stats = remember(items, today) { todayStats(items, now) }
    val duration = stats.durationMs
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp), contentPadding = PaddingValues(bottom = 18.dp)) {
        item {
            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(showDrawer, Modifier.focusRequester(avatarFocus).semantics { contentDescription = "打开我的" }) {
                    Avatar(profile, profiles, 36)
                }
                Spacer(Modifier.width(6.dp))
                Column {
                    Text("我的录音", fontSize = 21.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold)
                    Text(date(now, "yyyy年M月d日 EEEE"), color = muted, fontSize = 12.sp)
                }
            }
        }
        stickyHeader {
            Row(Modifier.background(paper).padding(vertical = 14.dp).fillMaxWidth().panel(16)
                .clickable(role = Role.Button) { go("搜索") }.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search, null, tint = muted)
                Text("搜索标题或转写内容", Modifier.padding(start = 10.dp), fontSize = 14.sp, color = muted)
            }
        }
        if (session.stage !in listOf(Stage.Idle, Stage.RequestingPermission, Stage.Starting)) item {
            val label = when (session.stage) {
                Stage.Recording -> "录音中  " + clock(session.elapsed)
                Stage.Paused -> "已暂停  " + clock(session.elapsed)
                Stage.Finalizing -> "正在保存"
                Stage.Saved -> "录音已保存"
                Stage.RecoverableInterrupted -> "发现未正常结束的录音"
                else -> "查看录音状态"
            }
            TextButton(onClick = { go("录音") }, modifier = Modifier.fillMaxWidth()) { Text("$label   ›", color = red) }
        }
        item {
            Column(Modifier.fillMaxWidth().background(lime, RoundedCornerShape(28.dp))
                .heightIn(min = if (large) 210.dp else 168.dp).padding(18.dp), verticalArrangement = Arrangement.SpaceBetween) {
                Text("今日概览", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    listOf(overviewTime(duration), stats.count.toLong() to "段录音").forEachIndexed { index, pair ->
                        if (index == 1) Spacer(Modifier.padding(end = 14.dp).size(1.dp, 38.dp).background(ink.copy(alpha = .4f)))
                        Column(Modifier.weight(1f)) {
                            val stack = large || narrow || pair.first > 99
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(pair.first.toString(), fontSize = (if (pair.first > 999) 30 else if (narrow) 44 else 48).sp,
                                    lineHeight = 56.sp, fontWeight = FontWeight.Bold)
                                if (!stack) Text(pair.second, Modifier.padding(start = 10.dp), fontSize = 13.sp)
                            }
                            if (stack) Text(pair.second, fontSize = 13.sp)
                        }
                    }
                }
                Text(if (stats.count == 0) "今天还没有录音记录" else "今天共录制 ${durationText(duration)}",
                    fontSize = 13.sp)
            }
            Row(Modifier.padding(top = 18.dp).fillMaxWidth().panel().clickable(role = Role.Button) { go("AI 助手") }
                .heightIn(min = if (large) 72.dp else 64.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("✦", fontSize = 22.sp)
                Text("AI 助手", Modifier.weight(1f).padding(start = 14.dp), fontWeight = FontWeight.Bold)
                Text("›", fontSize = 24.sp, color = muted)
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("最近录音", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 22.sp)
                TextButton({ detail(demoRecording.id) }) { Text("试听示例") }
                TextButton({ go("全部录音") }) {
                    Text("全部 ${items.size} 段", color = muted, fontSize = 12.sp)
                }
            }
        }
        if (items.isEmpty()) item {
            Column(Modifier.fillMaxWidth().panel(22).heightIn(min = 250.dp).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Wave(94, ink)
                Text("还没有录音", Modifier.padding(top = 16.dp), fontWeight = FontWeight.Bold, fontSize = 20.sp)
                Text("你的第一段录音会显示在这里", Modifier.padding(vertical = 10.dp), color = muted, fontSize = 13.sp)
                Button({ if (session.file == null) newRecording() else go("录音") }, Modifier.widthIn(min = 190.dp).heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(soft, ink)) { Text(if (session.file == null) "开始第一段录音" else "返回录音页") }
            }
        }
        items(items.take(5), key = { it.id }) { record ->
            RecordingRow(record, open, detail, home = true)
        }
    }
}
