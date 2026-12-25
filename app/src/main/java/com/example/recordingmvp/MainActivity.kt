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
import android.Manifest.permission.*
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.*
import android.provider.Settings
import androidx.activity.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.compose.*
import androidx.navigation.NavType
import androidx.navigation.NavBackStackEntry
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.update

private const val DETAIL_ROUTE = "录音详情/{id}?segmentId={segmentId}&startMs={startMs}"

internal fun detailRoute(id: Long, hit: SearchHit? = null): String =
    "录音详情/$id" + (hit?.let { "?segmentId=${it.segmentId}&startMs=${it.startMs}" } ?: "")

class MainActivity : ComponentActivity() {
    private val model by viewModels<RecorderViewModel>()
    private val profiles by viewModels<ProfileModel>()
    private var openRecorder by mutableStateOf(false)
    private val quickStart = QuickStart<NavBackStackEntry>()

    override fun onResume() {
        super.onResume()
        val state = model.store.session
        val granted = checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED
        state.update { it.afterPermissionCheck(granted) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRecorder = intent.getBooleanExtra("showRecorder", false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openRecorder = intent.getBooleanExtra("showRecorder", false)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = ink, background = paper, onBackground = ink)) {
                val nav = rememberNavController()
                var drawer by rememberSaveable { mutableStateOf(false) }
                val avatarFocus = remember { FocusRequester() }
                val session by model.session.collectAsStateWithLifecycle()
                val items by model.recordings.collectAsStateWithLifecycle(emptyList())
                val entry by nav.currentBackStackEntryAsState()
                val current = entry?.destination?.route
                fun open(item: RecordingEntity) { model.show(Management(item)) }
                fun go(route: String) {
                    nav.navigate(route) {
                        if (route in listOf("首页", "录音", "人物")) popUpTo("首页")
                        launchSingleTop = true
                    }
                }
                fun newRecording(source: NavBackStackEntry) {
                    if (nav.currentBackStackEntry !== source) return
                    val before = model.store.session.value
                    go("录音")
                    nav.currentBackStackEntry?.let { quickStart.request(it, before) }
                }
                fun detail(id: Long) = go(detailRoute(id))
                val inDetail = current in listOf(DETAIL_ROUTE, "AI 助手", TRANSCRIPTION_MODEL_PAGE, SPEAKER_MODEL_PAGE)
                LaunchedEffect(openRecorder, session.stage, inDetail) {
                    if (openRecorder || (!inDetail && session.stage == Stage.RecoverableInterrupted)) {
                        drawer = false
                        go("录音")
                        openRecorder = false
                    }
                }
                Surface(Modifier.fillMaxSize(), color = paper, contentColor = ink) {
                    Column(Modifier.safeDrawingPadding().imePadding()) {
                        NavHost(nav, "首页", Modifier.weight(1f)) {
                            composable("首页") { page ->
                                Home(items, session, ::go, ::open, ::detail, profiles, avatarFocus, { newRecording(page) }) { drawer = true }
                            }
                            composable("人物") { page -> PeoplePage(model.store.speakers.memory.people,
                                { id, hit -> go(detailRoute(id, hit)) }) { newRecording(page) } }
                            composable("个人资料") { ProfileScreen(profiles) { nav.popBackStack() } }
                            listOf("设置", "帮助与反馈", "隐私政策", "用户协议", "关于我们", TRANSCRIPTION_MODEL_PAGE, SPEAKER_MODEL_PAGE).forEach { page ->
                                composable(page) { SettingsPage(page, { nav.popBackStack() }, ::go, model.store) }
                            }
                            composable("录音") { page ->
                                RecorderScreen(session, ::go, {
                                    quickStart.consume(page, model.store.session.value) && nav.currentBackStackEntry === page
                                }) { id ->
                                    model.store.leaveSaved()
                                    nav.navigate(detailRoute(id)) { popUpTo("录音") { inclusive = true } }
                                }
                            }
                            composable(DETAIL_ROUTE, arguments = listOf(
                                navArgument("id") { type = NavType.LongType },
                                navArgument("segmentId") { type = NavType.LongType; defaultValue = -1L },
                                navArgument("startMs") { type = NavType.LongType; defaultValue = -1L }
                            )) { page ->
                                val args = requireNotNull(page.arguments)
                                val fromSearch = nav.previousBackStackEntry?.destination?.route == "搜索"
                                val target = if ((fromSearch || nav.previousBackStackEntry?.destination?.route == "人物") &&
                                    args.getLong("startMs") >= 0)
                                    SearchTarget(args.getLong("segmentId"), args.getLong("startMs")) else null
                                DetailScreen(args.getLong("id"), model.store.library,
                                    model.store, session.stage, ::open, { go("AI 助手") },
                                    ::go,
                                    fromSearch, target) {
                                    if (nav.currentBackStackEntry == page) nav.popBackStack()
                                }
                            }
                            composable("全部录音") { page ->
                                LibraryScreen(items, { nav.popBackStack() }, ::go, { newRecording(page) }, ::open, ::detail)
                            }
                            composable("搜索") {
                                SearchScreen(model.store.library, { nav.popBackStack() }, ::open) { id, hit ->
                                    go(detailRoute(id, hit))
                                }
                            }
                            composable("AI 助手") {
                                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center) {
                                    Text("AI 助手", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                    Text("助手将在后续版本开放", Modifier.padding(16.dp), color = muted)
                                    TextButton({ nav.popBackStack() }) { Text("返回") }
                                }
                            }
                        }
                        if (drawer && current == "首页") MyDrawer(profiles, {
                            drawer = false
                            avatarFocus.requestFocus()
                        }) { route ->
                            drawer = false
                            go(route)
                        }
                        ManagementDialogs(model, items)
                        if (current == "首页" || current == "人物")
                            Navigation(current, session.stage == Stage.Recording) { route ->
                                val source = entry ?: return@Navigation
                                if (route == "录音") newRecording(source) else if (nav.currentBackStackEntry === source) go(route)
                            }
                    }
                }
            }
        }
    }

    private fun command(action: String) {
        val intent = Intent(this, MicService::class.java).setAction(action)
        if (action == "start") {
            val store = model.store
            try { startForegroundService(intent) }
            catch (_: SecurityException) { store.session.value = microphoneFailure() }
            catch (_: Exception) { store.session.value = Session(Stage.Failed, message = "请回到应用后重新开始录音") }
        } else startService(intent)
    }

    @Composable
    private fun RecorderScreen(s: Session, go: (String) -> Unit, consumeQuickStart: () -> Boolean, view: (Long) -> Unit) {
        val store = model.store
        fun begin(permissionResult: Boolean): Boolean {
            val previous = store.session.value
            val next = previous.startRecording(checkSelfPermission(RECORD_AUDIO) == PERMISSION_GRANTED, permissionResult)
            if (next === previous || !store.session.compareAndSet(previous, next)) return false
            if (next.stage == Stage.Starting) command("start")
            return next.stage == Stage.RequestingPermission
        }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            begin(permissionResult = true)
        }
        var denied by remember { mutableStateOf(checkSelfPermission(RECORD_AUDIO) != PERMISSION_GRANTED) }
        LifecycleResumeEffect(Unit) {
            denied = checkSelfPermission(RECORD_AUDIO) != PERMISSION_GRANTED
            onPauseOrDispose { }
        }
        fun start() {
            if (begin(permissionResult = false)) {
                permission.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(RECORD_AUDIO, POST_NOTIFICATIONS) else arrayOf(RECORD_AUDIO))
            }
        }
        LaunchedEffect(Unit) {
            if (consumeQuickStart()) start()
        }
        fun settings(storage: Boolean) {
            val intent = if (storage) Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
                else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            try { startActivity(intent) }
            catch (_: android.content.ActivityNotFoundException) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        val recording = s.stage == Stage.Recording
        val paused = s.stage == Stage.Paused
        val label = when (s.stage) {
            Stage.Recording -> "录音中"
            Stage.Paused -> "已暂停"
            Stage.Finalizing -> "正在保存，请稍候"
            Stage.Starting -> "正在准备"
            Stage.RequestingPermission -> "等待授权"
            Stage.Saved -> "录音已保存"
            else -> "录音"
        }
        fun home() {
            if (s.stage == Stage.Saved) store.leaveSaved()
            go("首页")
        }
        BackHandler(enabled = s.stage == Stage.Saved) { home() }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (s.result != null) {
                val item = s.result
                Spacer(Modifier.height(64.dp))
                Icon(Icons.Outlined.Check, null, Modifier.size(76.dp).background(Color(0xFFE2F1E6), CircleShape)
                    .padding(16.dp), tint = Color(0xFF1F6B46))
                Text(label, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontWeight = FontWeight.Bold, fontSize = 24.sp)
                Text(item.title, fontSize = 18.sp)
                Text(date(item.createdAt, "yyyy年M月d日 HH:mm") + " · " + durationText(item.durationMs), color = muted)
                Action("完成", ::home)
                Action("查看录音", { view(item.id) }, soft)
                return@Column
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(::home, Modifier.panel(14)) {
                    Icon(Icons.Outlined.KeyboardArrowDown, if (recording) "最小化录音页，录音继续并返回首页" else "返回首页")
                }
                Text(label, Modifier.padding(start = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    fontSize = 21.sp, fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth().panel(16).heightIn(min = 48.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.mic), "音频输入源")
                Text("系统默认设备", Modifier.padding(start = 10.dp))
            }
            val tint = if (recording) red else ink
            Column(Modifier.padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(clock(s.elapsed), Modifier.clearAndSetSemantics { contentDescription = "当前录音时长 ${s.elapsed / 1000} 秒" },
                    fontSize = 54.sp, lineHeight = 66.sp, fontWeight = FontWeight.Bold, color = tint)
                Text(if (s.stage == Stage.Idle) "准备录音" else label, color = tint)
                Spacer(Modifier.height(18.dp))
                Wave(266, if (recording) red else Color(0xFF929889), s.levels)
            }
            Column(Modifier.fillMaxWidth().panel().padding(18.dp)) {
                var auto by remember { mutableStateOf(store.autoTranscript) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("保存后自动转写", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    Switch(auto, { auto = it; store.autoTranscript = it })
                }
                if (auto) {
                    val modelState by store.localModel.state.collectAsStateWithLifecycle()
                    if (modelState == ModelState.Ready) LanguageSelector(store)
                    else Text("请先在设置中准备本地转写模型。录音仍会保存。", color = muted)
                }
            }
            if (s.message.isNotBlank()) Text(s.message, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, color = red)
            if (s.permissionIssue || (denied && (s.stage == Stage.Failed || s.recovering))) {
                if (s.recovering && !s.permissionIssue) Text(MIC_CLOSED, color = red)
                Action("前往设置", { settings(false) }, soft)
            }
            if (s.lowSpace) Action("清理空间", { settings(true) }, soft)
            when {
                recording || paused -> {
                    val toggle = if (recording) "暂停" else "继续"
                    val onToggle = { command(if (recording) "pause" else "resume") }
                    if (LocalDensity.current.fontScale >= 1.2) {
                        Action(toggle, onToggle, Color.White)
                        Action("结束并保存", { command("stop") }, red)
                    } else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Action(toggle, onToggle, Color.White, Modifier.width(86.dp))
                        Action("结束并保存", { command("stop") }, red, Modifier.weight(1f))
                    }
                }
                s.stage == Stage.RecoverableInterrupted || (s.stage == Stage.Failed && s.file != null) -> {
                    val file = requireNotNull(s.file)
                    var confirm by remember(file) { mutableStateOf(false) }
                    if (s.deleting) Text("正在丢弃录音…")
                    else {
                        Action(if (s.stage == Stage.Failed) "重试保存" else "恢复保存", { store.retry(file) })
                        Action("丢弃录音", { confirm = true }, soft)
                    }
                    if (confirm) AlertDialog(
                        onDismissRequest = { confirm = false },
                        title = { Text("丢弃这段录音？") },
                        text = { Text("丢弃后无法恢复。") },
                        dismissButton = { TextButton({ confirm = false }) { Text("取消") } },
                        confirmButton = {
                            TextButton({ confirm = false; store.discard(file) }) { Text("丢弃", color = red) }
                        }
                    )
                }
                s.stage == Stage.Idle || s.stage == Stage.Failed -> {
                    if (denied) Text("麦克风用于录制声音，通知可在后台显示录音状态。", color = muted, fontSize = 13.sp)
                    if (s.stage == Stage.Idle || !denied || shouldShowRequestPermissionRationale(RECORD_AUDIO))
                        Action("开始录音", ::start)
                }
            }
        }
    }
}

@Composable
private fun Action(label: String, click: () -> Unit, color: Color = ink, modifier: Modifier = Modifier.fillMaxWidth()) {
    Button(click, modifier.heightIn(min = 64.dp).semantics {
        if (label == "暂停" || label == "继续") contentDescription = label + "录音"
    }, shape = RoundedCornerShape(18.dp), contentPadding = PaddingValues(10.dp),
        colors = ButtonDefaults.buttonColors(color, if (color == ink || color == red) Color.White else ink)) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}


