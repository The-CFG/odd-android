package com.thecfg.odd

import android.Manifest
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var core: OddCore
    private lateinit var cfg: Settings
    private lateinit var engine: OddEngine
    private lateinit var image: ImageEngine
    private val nav = UiNav()
    private var outTree by mutableStateOf("")

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            cfg.outTree = uri.toString()
            outTree = cfg.outTree
        }
    }

    private val isoPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) image.openUri(uri)
    }

    private fun openIsoPicker() = isoPicker.launch(arrayOf("*/*"))

    /** 파일 관리 앱에서 .iso 를 'TheODDer 로 열기' 한 경우 */
    private fun handleViewIntent(i: Intent?) {
        if (i == null || i.action != Intent.ACTION_VIEW) return
        if ((i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        i.data?.let { image.openUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        AppLog.i("앱 시작")
        core = OddCore.get(this)
        cfg = core.cfg
        engine = core.engine
        image = core.image
        core.activityAlive = true
        outTree = cfg.outTree
        // 알림(재생·작업 상태 표시) 권한은 처음 한 번만 묻는다
        if (Build.VERSION.SDK_INT >= 33 && !cfg.askedNotif &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            cfg.askedNotif = true
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { OddApp(engine, image, cfg, core.status, outTree, nav, { picker.launch(null) }, { core.scan() }, { openIsoPicker() }, { outTree = cfg.outTree }) }
        core.scan()
        handleViewIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && handleKey(nav, engine, image, keyCode, event, { openIsoPicker() }) { finish() }) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        core.scan()
        handleViewIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        core.scan()
    }

    override fun onDestroy() {
        core.activityAlive = false
        // 앱을 닫는 경우: 재생·작업 중이면 서비스가 끝날 때 정리하고, 일시정지·대기 중이면 지금 바로 정리한다
        if (isFinishing && !core.isRunning()) OddCore.shutdown()
        super.onDestroy()
    }
}

private fun mmss(s: Int) = "%02d:%02d".format(maxOf(0, s) / 60, maxOf(0, s) % 60)

internal fun human(n: Long): String {
    var v = n.toDouble()
    for (u in listOf("B", "KB", "MB", "GB")) {
        if (v < 1024 || u == "GB") return if (u == "B") "${v.toLong()}B" else "%.1f%s".format(v, u)
        v /= 1024
    }
    return ""
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OddApp(
    engine: OddEngine, image: ImageEngine, cfg: Settings, status: String, outTree: String, nav: UiNav,
    onPickFolder: () -> Unit, onRescan: () -> Unit, onOpenIso: () -> Unit, onSettingsReset: () -> Unit,
) {
    val s by engine.ui.collectAsState()
    val img by image.ui.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.msg) { if (s.msg.isNotBlank()) snackbar.showSnackbar(s.msg) }
    LaunchedEffect(img.msg) { if (img.msg.isNotBlank()) snackbar.showSnackbar(img.msg) }
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Scaffold(topBar = {
            TopAppBar(title = { Text("TheODDer") }, actions = {
                IconButton(onClick = { nav.showHelp = true }) { Icon(painterResource(R.drawable.ic_help), "도움말") }
                IconButton(onClick = { nav.showSettings = true }) { Icon(Icons.Default.Settings, "설정") }
            })
        }, snackbarHost = { SnackbarHost(snackbar) }) { pad ->
            Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
                if (img.state.isNotEmpty()) {   // ISO 파일을 여는 중이거나 보는 중
                    if (img.state == "ready") ImageScreen(img, image, nav)
                    else Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) { CircularProgressIndicator() }
                } else if (!s.connected) {
                    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                        Text(status)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = onRescan) { Text("다시 찾기") }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = onOpenIso) { Text("ISO 파일 열기") }
                    }
                } else {
                    val busy = s.job != null
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.vendor.ifBlank { "ODD" }, style = MaterialTheme.typography.titleSmall)
                            Text(
                                when (s.state) {
                                    "ready" -> listOf(s.media, if (s.kind == "audio") "오디오 CD" else "데이터 디스크")
                                        .filter { it.isNotBlank() }.joinToString(" · ")
                                    "nodisc" -> "디스크 없음"
                                    "unsupported" -> "이 드라이브가 읽을 수 없는 디스크"
                                    "unreadable" -> "디스크를 읽지 못했어요"
                                    else -> "디스크 읽는 중…"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(onClick = onOpenIso, enabled = !busy) { Text("ISO 열기") }
                        if (s.state != "ready") {   // 디스크가 열려 있으면 '작업' 메뉴의 꺼내기를 사용
                            TextButton(onClick = { engine.eject() }, enabled = !busy) { Text("꺼내기") }
                            TextButton(onClick = { engine.load() }, enabled = !busy) { Text("넣기") }
                        }
                    }
                    s.job?.let { j ->
                        Text("${j.label}  ${j.pct}%", style = MaterialTheme.typography.bodySmall)
                        LinearProgressIndicator(progress = { j.pct / 100f }, modifier = Modifier.fillMaxWidth())
                        TextButton(onClick = { engine.cancel() }) { Text("취소") }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (s.state == "ready") when (s.kind) {
                        "audio" -> AudioPane(s, engine, nav)
                        "data" -> DataPane(s, engine, nav)
                    }
                }
            }
        }
        if (nav.showSettings) SettingsDialog(cfg, outTree, onPickFolder, onShowLog = { nav.showLog = true }, onShowReset = { nav.showReset = true }) { nav.showSettings = false }
        if (nav.showLog) LogDialog { nav.showLog = false }
        if (nav.showReset) ResetDialog(cfg, onSettingsReset = { nav.showSettings = false; onSettingsReset() }) { nav.showReset = false }
        if (nav.showInfo) InfoDialog(if (img.state.isNotEmpty()) img else s) { nav.showInfo = false }
        if (nav.showMeta && s.kind == "audio") MetaEditDialog(s, engine) { nav.showMeta = false }
        if (nav.jump != null) JumpDialog(s, nav, engine)
        s.resume?.let { r ->
            AlertDialog(
                onDismissRequest = { engine.resume(false) },
                title = { Text("이어서 들을까요?") },
                text = { Text("트랙 ${r.trackNo}, ${mmss(r.posSec)} 지점까지 재생한 기록이 있어요.\n그 위치부터 이어서 재생할까요?") },
                confirmButton = { TextButton(onClick = { engine.resume(true) }) { Text("이어서 재생") } },
                dismissButton = { TextButton(onClick = { engine.resume(false) }) { Text("아니요") } },
            )
        }
        if (nav.showHelp) HelpDialog { nav.showHelp = false }
    }
}

@Composable
private fun AudioPane(s: UiState, engine: OddEngine, nav: UiNav) {
    val busy = s.job != null
    val curTrack = s.tracks.firstOrNull { it.no == s.cur }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Text(s.album.ifBlank { "오디오 CD" }, style = MaterialTheme.typography.titleMedium)
            if (s.artist.isNotBlank()) Text(s.artist, style = MaterialTheme.typography.bodyMedium)
            if (s.customized) Text("직접 입력한 정보", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            LazyColumn(Modifier.weight(1f).padding(vertical = 8.dp)) {
                itemsIndexed(s.tracks) { i, t ->
                    val sel = s.cur == t.no
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !busy) { engine.play(t.no) }
                            .background(if (sel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .padding(vertical = 10.dp, horizontal = 8.dp),
                    ) {
                        Text("%02d".format(t.no), Modifier.width(32.dp))
                        Text(
                            s.titles.getOrNull(i)?.takeIf { it.isNotBlank() } ?: "트랙 ${t.no}",
                            Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(mmss((t.end - t.start) / 75))
                    }
                }
            }
            if (curTrack != null) {
                val len = (curTrack.end - curTrack.start) / 75
                LinearProgressIndicator(progress = { s.posSec / maxOf(len, 1).toFloat() }, modifier = Modifier.fillMaxWidth())
                Text("${mmss(s.posSec)} / ${mmss(len)}", style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                val isPlaying = !(s.cur == null || s.paused)
                IconButton({ engine.prev() }, enabled = !busy) { Icon(painterResource(R.drawable.ic_skip_prev), "이전") }
                IconButton({ engine.seekBy(-10) }, enabled = !busy) { Icon(painterResource(R.drawable.ic_replay10), "10초 뒤로") }
                FilledIconButton({
                    if (s.cur == null) s.tracks.firstOrNull()?.let { engine.play(it.no) } else engine.pause()
                }, Modifier.size(56.dp), enabled = !busy) {
                    Icon(painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                        if (isPlaying) "일시정지" else "재생", Modifier.size(32.dp))
                }
                IconButton({ engine.seekBy(10) }, enabled = !busy) { Icon(painterResource(R.drawable.ic_forward10), "10초 앞으로") }
                IconButton({ engine.next() }, enabled = !busy) { Icon(painterResource(R.drawable.ic_skip_next), "다음") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("볼륨", Modifier.padding(end = 8.dp))
                Slider(s.volume.toFloat(), { engine.setVolume(it.toInt()) }, Modifier.weight(1f), valueRange = 0f..100f)
                Text("반복", Modifier.padding(horizontal = 8.dp))
                Switch(s.repeat, { engine.toggleRepeat() })
            }
            Spacer(Modifier.height(72.dp))   // 작업 버튼 자리
        }
        ActionMenu(
            listOf(
                ActionItem("현재 곡 리핑", !busy && s.cur != null) { s.cur?.let { engine.rip(listOf(it)) } },
                ActionItem("전체 리핑", !busy) { engine.rip(s.tracks.map { it.no }) },
                ActionItem("정보 편집", !busy) { nav.showMeta = true },
                ActionItem("디스크 정보") { nav.showInfo = true },
                ActionItem("꺼내기", !busy) { engine.eject() },
            ),
        )
    }
}

@Composable
private fun SettingsDialog(cfg: Settings, outTree: String, onPickFolder: () -> Unit, onShowLog: () -> Unit, onShowReset: () -> Unit, onClose: () -> Unit) {
    var autoplay by remember { mutableStateOf(cfg.autoplay) }
    var autoResume by remember { mutableStateOf(cfg.autoResume) }
    var lookup by remember { mutableStateOf(cfg.lookup) }
    var ps by remember { mutableStateOf(cfg.playSpeed) }
    var rs by remember { mutableStateOf(cfg.ripSpeed) }
    var ch by remember { mutableStateOf(cfg.chunk) }
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClose) { Text("닫기") } },
        title = { Text("설정") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("저장 위치", style = MaterialTheme.typography.labelMedium)
                TextButton(onPickFolder) {
                    Text(if (outTree.isBlank()) "앱 전용 폴더 (변경하려면 탭)" else Uri.parse(outTree).lastPathSegment ?: outTree)
                }
                Text("로그", style = MaterialTheme.typography.labelMedium)
                TextButton(onShowLog) { Text("로그 보기") }
                Text("데이터", style = MaterialTheme.typography.labelMedium)
                TextButton(onShowReset) { Text("데이터 초기화…") }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("오디오 CD 자동 재생", Modifier.weight(1f))
                    Switch(autoplay, { autoplay = it; cfg.autoplay = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("전원 재설정 후 자동으로 이어서 재생", Modifier.weight(1f))
                    Switch(autoResume, { autoResume = it; cfg.autoResume = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("앨범 정보 온라인 조회", Modifier.weight(1f))
                    Switch(lookup, { lookup = it; cfg.lookup = it })
                }
                Text("재생 속도 ${ps}배 (다음 디스크부터 적용)", style = MaterialTheme.typography.labelMedium)
                Slider(ps.toFloat(), { ps = it.toInt(); cfg.playSpeed = ps }, valueRange = 1f..24f)
                Text("읽기 속도 ${rs}배 (리핑·ISO 저장·복사)", style = MaterialTheme.typography.labelMedium)
                Slider(rs.toFloat(), { rs = it.toInt(); cfg.ripSpeed = rs }, valueRange = 1f..52f)
                Text("읽기 단위 ${ch}섹터 (소리가 끊기면 낮추세요)", style = MaterialTheme.typography.labelMedium)
                Slider(ch.toFloat(), { ch = it.toInt(); cfg.chunk = ch }, valueRange = 4f..32f, steps = 6)
            }
        },
    )
}
