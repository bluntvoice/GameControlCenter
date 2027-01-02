package io.github.bluntvoice.androidgamepad

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale

private enum class Page(val label: String) {
    HOME("控制"), PROFILES("方案"), DIAGNOSTICS("诊断"), SETTINGS("设置")
}

class MainActivity : ComponentActivity() {
    private val localInput = ControllerInput()
    private val diagnosticFlow = MutableStateFlow(InputSnapshot())
    private var sampling = false
    private val resumeRevision = MutableStateFlow(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProbeRuntime.initialize(application)
        GameSession.initialize(application)
        enableEdgeToEdge()
        val callback = window.callback
        window.callback = object : Window.Callback by callback {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (sampleKey(event)) return true
                return callback.dispatchKeyEvent(event)
            }
        }
        setContent {
            val dark = isSystemInDarkTheme()
            val context = LocalContext.current
            val scheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            MaterialTheme(colorScheme = scheme) { Console() }
        }
    }

    override fun onResume() {
        super.onResume()
        GameSession.service?.keepInputServiceInForeground()
        resumeRevision.value++
    }

    override fun onPause() {
        localInput.reset()
        diagnosticFlow.value = InputSnapshot()
        super.onPause()
    }

    private fun sampleKey(event: KeyEvent): Boolean {
        if (sampling && ControllerInput.isController(event.device) && localInput.key(event, 0L)) {
            diagnosticFlow.value = InputSnapshot(localInput.state, "Activity · Gamepad", event.deviceId, event.eventTime)
            return true
        }
        return false
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (sampling && ControllerInput.isController(event.device) && event.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
            localInput.motion(event)
            diagnosticFlow.value = InputSnapshot(localInput.state, "Activity · Joystick", event.deviceId, event.eventTime)
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
    @Composable
    private fun Console() {
        val repository = GameSession.repository
        val notifications = remember { SnackbarHostState() }
        val coroutine = rememberCoroutineScope()
        fun report(text: String) { coroutine.launch { notifications.showSnackbar(text) } }
        fun change(action: () -> String) {
            runCatching(action).onSuccess(::report).onFailure { report(it.message ?: "操作失败") }
        }
        var page by rememberSaveable { mutableStateOf(Page.HOME) }
        var revision by remember { mutableIntStateOf(0) }
        val resume by resumeRevision.collectAsState()
        val profile = remember(revision, resume) { repository.load(repository.selectedId) }
        val backend = remember(revision, resume) { repository.backendChoice }
        val session by GameSession.state.collectAsStateWithLifecycle()
        var attached by remember { mutableStateOf(ControllerInput.currentController()) }
        var accessReady by remember { mutableStateOf(GameSession.service?.ready == true) }
        var foregroundProtected by remember { mutableStateOf(GameSession.service?.protectedInForeground == true) }
        var accessEnabled by remember { mutableStateOf(ControllerService.isEnabledInSettings(this)) }
        var shellReachable by remember { mutableStateOf(false) }
        var shellReady by remember { mutableStateOf(false) }
        var clock by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    attached = ControllerInput.currentController()
                    val service = GameSession.service
                    accessReady = service?.checkConnection() == true
                    foregroundProtected = service?.protectedInForeground == true
                    accessEnabled = accessReady || ControllerService.isEnabledInSettings(this@MainActivity)
                    shellReachable = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                    shellReady = shellReachable && ShellConnection.authorized()
                    clock = SystemClock.uptimeMillis()
                    delay(700)
                }
            }
        }
        LaunchedEffect(page) {
            sampling = page == Page.DIAGNOSTICS
            if (!sampling) {
                localInput.reset()
                diagnosticFlow.value = InputSnapshot()
            }
        }
        val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) change {
                val saved = repository.import(uri)
                GameSession.stop()
                repository.selectedId = saved.id
                revision++
                "已导入 ${saved.name}"
            }
        }
        fun launchGame(edit: Boolean) {
            val launch = packageManager.getLaunchIntentForPackage(profile.gamePackage)
            if (launch == null) {
                report("手机未安装《蛋仔派对》")
                return
            }
            if (GameSession.arm(profile, backend, edit)) {
                runCatching { startActivity(launch) }.onFailure {
                    GameSession.stop("无法打开游戏", GameStatus.ERROR)
                }
            }
        }
        BackHandler(page != Page.HOME) { page = Page.HOME }
        var duplicateTitle by rememberSaveable { mutableStateOf<String?>(null) }
        duplicateTitle?.let { proposed ->
            AlertDialog(
                modifier = Modifier.width(320.dp),
                onDismissRequest = { duplicateTitle = null },
                title = { Text("复制方案") },
                text = {
                    OutlinedTextField(proposed, { duplicateTitle = it }, label = { Text("副本名称") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                },
                confirmButton = {
                    TextButton(enabled = proposed.trim().length in 1..80, onClick = {
                        change {
                            val copied = repository.duplicate(profile.id, proposed)
                            GameSession.stop()
                            repository.selectedId = copied.id
                            duplicateTitle = null
                            revision++
                            "已创建并选中 ${copied.name}"
                        }
                    }) { Text("复制并选中") }
                },
                dismissButton = { TextButton(onClick = { duplicateTitle = null }) { Text("取消") } },
            )
        }
        val scrollStates = Page.entries.associateWith { entry ->
            key(entry) { rememberScrollState() }
        }
        ConsoleLayout(page, { page = it }, notifications) { currentPage, padding ->
            var viewport by remember(currentPage) { mutableStateOf(Rect.Zero) }
            val scroll = scrollStates.getValue(currentPage)
            Box(Modifier.fillMaxSize().padding(padding).onGloballyPositioned {
                val bounds = it.boundsInRoot()
                if (viewport != bounds) viewport = bounds
            },
                contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(scroll)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (currentPage) {
                        Page.HOME -> Dashboard(
                            profile, session, attached, accessReady, accessEnabled, foregroundProtected, shellReachable, shellReady, backend,
                            start = { launchGame(false) },
                            edit = { launchGame(true) },
                            stop = { GameSession.stop() },
                            openSettings = { AccessRecovery.openSettings(this@MainActivity) },
                            authorize = {
                                change {
                                    if (!shellReady) Shizuku.requestPermission(1)
                                    if (shellReady) "Shizuku 已授权" else "请在系统弹窗中完成授权"
                                }
                            },
                        )
                        Page.PROFILES -> {
                            val catalog = remember(revision, resume) { repository.all() }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("本地方案", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                TextButton(onClick = {
                                    import.launch(arrayOf("application/json", "application/octet-stream", "text/plain"))
                                }) { Text("导入方案") }
                            }
                            ProfileOrderList(catalog, profile.id, scroll, viewport, select = { item ->
                                if (item.id != profile.id) {
                                    runCatching {
                                        repository.selectedId = item.id
                                        GameSession.stop()
                                        revision++
                                        GameSession.announceProfileSwitch(profile, item)
                                    }.onFailure { report(it.message ?: "无法切换方案") }
                                }
                            }, saveOrder = { order ->
                                runCatching { repository.saveOrder(order) }.fold(
                                    onSuccess = { revision++; true },
                                    onFailure = { report(it.message ?: "无法保存方案顺序"); false },
                                )
                            })
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { launchGame(true) }, enabled = accessReady) { Text("游戏内编辑") }
                                OutlinedButton(onClick = { duplicateTitle = profile.name.take(74) + "（手机）" }) {
                                    Text("复制方案")
                                }
                                if (repository.isBuiltin(profile.id)) RestoreAction(profile) {
                                    change {
                                        GameSession.stop()
                                        val restored = repository.restore(profile.id)
                                        revision++
                                        "已恢复 ${restored.name} 的原始配置"
                                    }
                                }
                            }
                        }
                        Page.DIAGNOSTICS -> {
                            val latest by diagnosticFlow.collectAsState()
                            val background by GameSession.diagnostics.collectAsStateWithLifecycle()
                            val sample = if (latest.lastMs >= background.lastMs) latest else background
                            Diagnostics(sample, attached, profile, clock)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    GameSession.stop()
                                    startActivity(Intent(this@MainActivity, ProbeActivity::class.java)
                                        .putExtra("backend", backend.name))
                                }) { Text("触控测试") }
                                TextButton(
                                    enabled = attached?.id == sample.deviceId && sample.deviceId != null,
                                    onClick = {
                                        change {
                                            val device = requireNotNull(attached)
                                            require(clock - sample.lastMs < 3000) { "请拨动摇杆后松手，再校准中心" }
                                            repository.saveCenter(device, sample.state)
                                            revision++
                                            "已保存摇杆中心"
                                        }
                                    },
                                ) { Text("校准中心") }
                                packageManager.getLaunchIntentForPackage("cn.axi.gamepad.an")?.let { intent ->
                                    TextButton(onClick = { startActivity(intent) }) { Text("手柄·阿西西") }
                                }
                            }
                            HorizontalDivider()
                            RuntimeLogSection()
                        }
                        Page.SETTINGS -> {
                            val notificationsAllowed = remember(resume) {
                                getSystemService(NotificationManager::class.java).areNotificationsEnabled()
                            }
                            val overlayAllowed = remember(resume) { Settings.canDrawOverlays(this@MainActivity) }
                            Column {
                                SectionTitle("系统权限")
                                SettingsLink("系统通知", if (notificationsAllowed) "已允许" else "未允许") {
                                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                                }
                                SettingsLink("显示在其他应用上层",
                                    if (overlayAllowed) "已允许 · 无障碍断开后保留红点" else "可选 · 允许后可保留断连红点") {
                                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }
                                        .onFailure { report("请在系统设置中允许安卓手柄控制台显示在其他应用上层") }
                                }
                            }
                            HorizontalDivider()
                            Column {
                                SectionTitle("手柄与触控")
                                BackendSetting(backend) { option ->
                                    change {
                                        GameSession.stop()
                                        repository.backendChoice = option
                                        revision++
                                        "已保存触控后端"
                                    }
                                }
                                SwitchSetting("手柄与触屏并用", remember(revision) { repository.hybridTouch },
                                    enabled = android.os.Build.VERSION.SDK_INT >= 37 && backend != BackendChoice.ACCESSIBILITY,
                                    detail = "实验功能 · 需 Android 17 和 Shizuku，仅用于横屏游戏") { enabled ->
                                    change {
                                        GameSession.stop()
                                        repository.hybridTouch = enabled
                                        revision++
                                        if (enabled) "手柄与触屏并用已开启" else "手柄与触屏并用已关闭"
                                    }
                                }
                                SwitchSetting("切出游戏时自动暂停", remember(revision) { repository.pauseOnAppSwitch },
                                    detail = "默认关闭。切出游戏时保持连接不暂停，仅停止向其他应用注入触点并在切回后立即恢复") { enabled ->
                                    change {
                                        repository.pauseOnAppSwitch = enabled
                                        revision++
                                        if (enabled) "切出游戏时将自动暂停" else "切出游戏时将保持连接"
                                    }
                                }
                                val calibration = remember(attached, revision) { repository.calibration(attached) }
                                for (axisX in listOf(true, false)) {
                                    SwitchSetting("反转右摇杆 ${if (axisX) "X" else "Y"} 轴",
                                        if (axisX) calibration.invertRightX else calibration.invertRightY) { enabled ->
                                        change {
                                            GameSession.stop()
                                            repository.invert(axisX, enabled)
                                            revision++
                                            "已保存轴向"
                                        }
                                    }
                                }
                            }
                            Tuning(profile) { left, right, leftGain, speed, tap ->
                                change {
                                    GameSession.stop()
                                    val json = repository.editable(profile.id)
                                    json.getJSONObject("parameters")
                                        .put("leftDeadzone", left.toDouble()).put("rightDeadzone", right.toDouble())
                                        .put("leftSensitivity", leftGain.toDouble())
                                        .put("cameraPxPerSecondAt1200", speed.toDouble()).put("tapMs", tap.toInt())
                                    repository.saveEdit(profile.id, json)
                                    revision++
                                    "已保存方案参数"
                                }
                            }
                            HorizontalDivider()
                            Column {
                                SectionTitle("游戏内悬浮显示")
                                SwitchSetting("显示键位提示", remember(revision) { repository.showHints }) { enabled ->
                                    change {
                                        repository.showHints = enabled
                                        revision++
                                        if (enabled) "键位提示已开启" else "键位提示已关闭"
                                    }
                                }
                            }
                            OverlayOpacity(repository, revision) { hints, panel ->
                                change {
                                    repository.saveOverlayOpacity(hints, panel)
                                    revision++
                                    "已保存不透明度"
                                }
                            }
                            HintColors(repository, revision) { key, color ->
                                change {
                                    repository.saveHintColor(key, color)
                                    revision++
                                    if (color == null) "已恢复 ${key.label} 默认颜色" else "已保存 ${key.label} 的颜色"
                                }
                            }
                            HorizontalDivider()
                            Text("版本 ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConsoleLayout(page: Page, select: (Page) -> Unit, notifications: SnackbarHostState,
    content: @Composable (Page, PaddingValues) -> Unit) {
    val size = LocalWindowInfo.current.containerSize
    val rail = with(LocalDensity.current) { size.width >= 600.dp.toPx() && size.height >= 320.dp.toPx() }
    val icons = listOf(Icons.Filled.Home, Icons.AutoMirrored.Filled.List, Icons.Filled.Info, Icons.Filled.Settings)
    val pageState = rememberSaveableStateHolder()
    Row(Modifier.fillMaxSize()) {
        if (rail) NavigationRail {
            Page.entries.forEachIndexed { index, entry ->
                NavigationRailItem(selected = entry == page, onClick = { select(entry) },
                    icon = { Icon(icons[index], contentDescription = null) }, label = { Text(entry.label) })
            }
        }
        Scaffold(
            topBar = {
                if (!rail) TopAppBar(title = { Text(if (page == Page.HOME) "安卓手柄控制台" else page.label) })
            },
            snackbarHost = { SnackbarHost(notifications) },
            bottomBar = {
                if (!rail) NavigationBar {
                    Page.entries.forEachIndexed { index, entry ->
                        NavigationBarItem(selected = entry == page, onClick = { select(entry) },
                            icon = { Icon(icons[index], contentDescription = null) }, label = { Text(entry.label) })
                    }
                }
            },
        ) { padding ->
            pageState.SaveableStateProvider(page.name) {
                key(page) { content(page, padding) }
            }
        }
    }
}

@Composable
private fun RestoreAction(profile: Profile, restore: () -> Unit) {
    var confirm by rememberSaveable(profile.id) { mutableStateOf(false) }
    TextButton(onClick = { confirm = true }) { Text("恢复默认") }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("恢复原始配置？") },
        text = { Text("「${profile.name}」的触点和参数将被内置配置覆盖。") },
        confirmButton = { TextButton(onClick = { confirm = false; restore() }) { Text("恢复") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, Modifier.semantics { heading() }.padding(vertical = 4.dp),
        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun SettingLabel(title: String, detail: String, modifier: Modifier) {
    Column(modifier.padding(end = 12.dp, top = 8.dp, bottom = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SettingsLink(title: String, detail: String = "", expanded: Boolean? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick)
        .semantics { if (expanded != null) stateDescription = if (expanded) "已展开" else "已收起" },
        verticalAlignment = Alignment.CenterVertically) {
        SettingLabel(title, detail, Modifier.weight(1f))
        val icon = when (expanded) {
            true -> Icons.Filled.KeyboardArrowUp
            false -> Icons.Filled.KeyboardArrowDown
            null -> Icons.AutoMirrored.Filled.KeyboardArrowRight
        }
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SwitchSetting(title: String, checked: Boolean, enabled: Boolean = true, detail: String = "",
    onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        SettingLabel(title, detail, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun BackendSetting(current: BackendChoice, select: (BackendChoice) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsLink("默认触控后端", current.label(), expanded) { expanded = !expanded }
    if (expanded) Column(Modifier.selectableGroup()) {
        BackendChoice.entries.forEach { option ->
            val selected = option == current
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected, role = Role.RadioButton, onClick = {
                    expanded = false
                    if (!selected) select(option)
                }).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected, onClick = null)
                Text(option.label(), Modifier.padding(start = 12.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Dashboard(
    profile: Profile, session: GameSnapshot, attached: InputDevice?, accessReady: Boolean,
    accessEnabled: Boolean, foregroundProtected: Boolean,
    shellReachable: Boolean, shellReady: Boolean, backend: BackendChoice,
    start: () -> Unit, edit: () -> Unit, stop: () -> Unit,
    openSettings: () -> Unit, authorize: () -> Unit,
) {
    val running = session.status in setOf(GameStatus.STARTING, GameStatus.READY, GameStatus.ACTIVE, GameStatus.EDITING)
    val recovering by GameSession.recoveryInProgress.collectAsStateWithLifecycle()
    val label = if (session.status == GameStatus.STOPPED) {
        when {
            attached == null -> "未连接手柄"
            !accessReady -> "等待无障碍服务"
            backend != BackendChoice.ACCESSIBILITY && !shellReady -> "等待 Shizuku"
            else -> "可以开始"
        }
    } else session.status.label
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(profile.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text("$label · ${session.backend.ifBlank { backend.label() }}", style = MaterialTheme.typography.bodyMedium)
            if (session.detail.isNotBlank() && session.detail != profile.name) {
                Text(session.detail, style = MaterialTheme.typography.bodyMedium)
            }
            session.viewport?.let { Text("${it.width} × ${it.height} 游戏有效区域", style = MaterialTheme.typography.bodySmall) }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!running) {
            Button(onClick = start, enabled = !recovering && attached != null && accessReady &&
                (shellReady || backend == BackendChoice.ACCESSIBILITY)) {
                Text(if (session.status == GameStatus.PAUSED) "继续控制" else "开始控制")
            }
            OutlinedButton(onClick = edit, enabled = !recovering && accessReady) { Text("编辑触点") }
        }
        if (session.status != GameStatus.STOPPED) {
            if (running) Button(onClick = stop) { Text("停止控制") }
            else TextButton(onClick = stop) { Text("停止") }
        }
    }
    HorizontalDivider()
    Column {
        SectionTitle("连接状态")
        StatusRow("手柄", attached?.name ?: "未连接", attached != null)
        StatusRow("无障碍", when {
            recovering -> "正在恢复…"
            accessReady && !foregroundProtected -> "已连接，前台保护未生效"
            accessReady -> "已连接"
            accessEnabled -> "开关已开，服务未连接"
            else -> "未开启"
        }, ready = accessReady && !recovering, pending = recovering) {
            if (!accessReady && !recovering) {
                if (shellReady) TextButton(onClick = GameSession::recoverInput) {
                    Text(if (accessEnabled) "一键恢复" else "一键开启")
                }
                TextButton(onClick = openSettings) { Text("设置") }
            }
        }
        if (!accessReady) {
            Text(if (shellReady) "通过 Shizuku 仅开启或恢复本应用的手柄输入。"
                else "请在设置中开启手柄输入，或先启动并授权 Shizuku。",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        StatusRow("Shizuku", when {
            shellReady -> "已授权"
            shellReachable -> "等待授权"
            else -> "请先启动 Shizuku"
        }, ready = shellReady, pending = shellReachable) {
            if (shellReachable && !shellReady) TextButton(onClick = authorize) { Text("授权") }
        }
    }
    if (backend == BackendChoice.ACCESSIBILITY) {
        Text("无障碍注入处于兼容性验证阶段，当前设备的复合触控可能中断。",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
}

internal fun connectionDotColor(ready: Boolean, pending: Boolean) = when {
    ready -> PanelStatus.CONTROLLING.color
    pending -> PanelStatus.PAUSED.color
    else -> PanelStatus.REPAIR.color
}

@Composable
private fun StatusRow(
    label: String, value: String, ready: Boolean, pending: Boolean = false,
    action: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        val color = Color(connectionDotColor(ready, pending))
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(label, Modifier.padding(start = 12.dp, end = 8.dp).widthIn(min = 68.dp),
            style = MaterialTheme.typography.titleSmall)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        action()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Diagnostics(input: InputSnapshot, device: InputDevice?, profile: Profile, clock: Long) {
    Text(device?.name ?: "未连接手柄", style = MaterialTheme.typography.headlineSmall)
    if (device != null) Text("设备 ID ${device.id} · ${input.source.ifBlank { "等待事件" }}")
    if (input.lastMs > 0) Text("最近输入 ${(clock - input.lastMs).coerceAtLeast(0)} ms 前",
        style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        Stick("左摇杆", input.state.left, profile.parameters.leftDeadzone)
        Stick("右摇杆", input.state.right, profile.parameters.rightDeadzone)
    }
    Text("LT  ${decimal(input.state.lt)}     RT  ${decimal(input.state.rt)}",
        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button.entries.forEach { button ->
            val pressed = button in input.state.buttons
            Card(colors = CardDefaults.cardColors(containerColor = if (pressed)
                MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer)) {
                Text(button.name, Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun Stick(label: String, point: Point, deadzone: Float) {
    val active = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outline
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Canvas(Modifier.size(110.dp).semantics {
            contentDescription = "$label X ${decimal(point.x)} Y ${decimal(point.y)}"
        }) {
            val radius = size.minDimension / 2f - 5.dp.toPx()
            drawCircle(outline.copy(alpha = .55f), radius, style = Stroke(width = 1.dp.toPx()))
            drawCircle(outline.copy(alpha = .5f), radius * deadzone, style = Stroke(width = 1.dp.toPx()))
            drawLine(outline.copy(alpha = .35f), center - Offset(radius, 0f), center + Offset(radius, 0f))
            drawLine(outline.copy(alpha = .35f), center - Offset(0f, radius), center + Offset(0f, radius))
            drawCircle(active, 6.dp.toPx(), center + Offset(point.x, point.y) * radius)
        }
        Text("${decimal(point.x)} / ${decimal(point.y)}", fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelMedium)
        Text("死区 ${decimal(deadzone)}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Tuning(profile: Profile, save: (Float, Float, Float, Float, Float) -> Unit) {
    var left by remember(profile.id, profile.revision) { mutableFloatStateOf(profile.parameters.leftDeadzone) }
    var right by remember(profile.id, profile.revision) { mutableFloatStateOf(profile.parameters.rightDeadzone) }
    var leftGain by remember(profile.id, profile.revision) { mutableFloatStateOf(profile.parameters.leftSensitivity) }
    var speed by remember(profile.id, profile.revision) { mutableFloatStateOf(profile.parameters.cameraSpeed) }
    var tap by remember(profile.id, profile.revision) { mutableFloatStateOf(profile.parameters.tapMs.toFloat()) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsLink("方案参数", profile.name, expanded) { expanded = !expanded }
    if (!expanded) return
    Column {
        SettingSlider("左摇杆死区", decimal(left), left, 0f.. .4f) { left = it }
        SettingSlider("右摇杆死区", decimal(right), right, 0f.. .4f) { right = it }
        SettingSlider("左摇杆灵敏度", "${(leftGain * 100).toInt()}%", leftGain, .5f..2f) { leftGain = it }
        SettingSlider("右摇杆灵敏度", "${(speed / 8f).toInt()}% · ${speed.toInt()} px/s", speed, 50f..4000f) { speed = it }
        SettingSlider("点击时长", "${tap.toInt()} ms", tap, 24f..150f) { tap = it }
        Button(onClick = { save(left, right, leftGain, speed, tap) }) { Text("保存方案参数") }
    }
}

@Composable
private fun SettingSlider(title: String, value: String, position: Float, range: ClosedFloatingPointRange<Float>,
    update: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
    Slider(position, update, valueRange = range, modifier = Modifier.semantics {
        contentDescription = title
        stateDescription = value
    })
}

@Composable
private fun OverlayOpacity(repository: ProfileRepository, revision: Int, save: (Float, Float) -> Unit) {
    var hints by remember(revision) { mutableFloatStateOf(repository.hintOpacity) }
    var panel by remember(revision) { mutableFloatStateOf(repository.panelOpacity) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsLink("不透明度", "键位提示 ${(hints * 100).toInt()}% · 悬浮条 ${(panel * 100).toInt()}%", expanded) {
        expanded = !expanded
    }
    if (!expanded) return
    Column {
        SettingSlider("键位提示", "${(hints * 100).toInt()}%", hints, .15f..1f) { hints = it }
        SettingSlider("悬浮条", "${(panel * 100).toInt()}%", panel, .35f..1f) { panel = it }
        Button(onClick = { save(hints, panel) }) { Text("保存不透明度") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HintColors(repository: ProfileRepository, revision: Int, save: (HintKey, Int?) -> Unit) {
    var visible by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<HintKey?>(null) }
    SettingsLink("其他按键配色") {
        selected = null
        visible = true
    }
    if (!visible) return
    val key = selected
    if (key == null) {
        AlertDialog(
            onDismissRequest = { visible = false },
            title = { Text("选择按键") },
            text = {
                FlowRow(Modifier.verticalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    HintKey.entries.filter { !it.fixed }.forEach { item ->
                        val color = remember(item, revision) { repository.hintColor(item) }
                        TextButton(onClick = { selected = item }) {
                            Box(Modifier.size(9.dp).background(Color(color), CircleShape))
                            Text(item.label, Modifier.padding(start = 7.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { visible = false }) { Text("关闭") } },
        )
        return
    }
    var raw by rememberSaveable(key) {
        mutableStateOf(String.format(Locale.ROOT, "#%06X", repository.hintColor(key) and 0xFFFFFF))
    }
    val rgb = raw.trim().removePrefix("#")
    val color = if (rgb.matches(Regex("[0-9A-Fa-f]{6}"))) {
        (0xFF000000L or rgb.toLong(16)).toInt()
    } else null
    AlertDialog(
        onDismissRequest = { selected = null },
        title = { Text("${key.label} 配色") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(raw, { raw = it.take(8) }, singleLine = true,
                    isError = color == null, label = { Text("颜色值 #RRGGBB") })
                if (color != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(22.dp).background(Color(color), CircleShape))
                        Text("预览", Modifier.padding(start = 8.dp))
                    }
                }
                TextButton(onClick = {
                    save(key, null)
                    selected = null
                }) { Text("恢复默认颜色") }
            }
        },
        confirmButton = {
            TextButton(enabled = color != null, onClick = {
                if (color != null) save(key, color)
                selected = null
            }) { Text("保存颜色") }
        },
        dismissButton = { TextButton(onClick = { selected = null }) { Text("取消") } },
    )
}

@Composable
private fun RuntimeLogSection() {
    val log by GameSession.log.collectAsStateWithLifecycle()
    var showLog by rememberSaveable { mutableStateOf(true) }
    var visibleCount by rememberSaveable { mutableIntStateOf(30) }
    val ordered = remember(log) { log.asReversed() }
    val shown = ordered.take(visibleCount)
    SettingsLink("运行日志", if (log.isEmpty()) "暂无记录" else "共 ${log.size} 条 · 显示最新 ${shown.size} 条", expanded = showLog) {
        showLog = !showLog
    }
    if (!showLog) return
    if (log.isEmpty()) {
        Text("暂无控制记录", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        shown.forEach { entry ->
            Text(entry, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
        if (visibleCount < ordered.size) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { visibleCount = (visibleCount + 50).coerceAtMost(ordered.size) }) {
                    Text("加载更早 50 条")
                }
                TextButton(onClick = { visibleCount = ordered.size }) {
                    Text("显示全部 (${ordered.size})")
                }
            }
        } else if (ordered.size > 30) {
            TextButton(onClick = { visibleCount = 30 }) {
                Text("收起至最新 30 条")
            }
        }
    }
}

private fun BackendChoice.label() = when (this) {
    BackendChoice.AUTO -> "自动 · 优先 Shizuku"
    BackendChoice.ACCESSIBILITY -> "无障碍 · 兼容性测试"
    BackendChoice.SHIZUKU -> "Shizuku"
}

private fun decimal(value: Float) = String.format(Locale.ROOT, "%.2f", value)
