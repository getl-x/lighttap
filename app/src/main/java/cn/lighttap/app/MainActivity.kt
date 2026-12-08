package cn.lighttap.app

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val EXTRA_OPEN_PRIVATE_PANEL = "cn.lighttap.app.OPEN_PRIVATE_PANEL"

class MainActivity : ComponentActivity() {
    private val requestedPage = MutableStateFlow<DashboardPage?>(null)

    override fun onStart() {
        super.onStart()
        appModel.settingsVisible.value = true
        appModel.service.value?.pauseRun()
        appModel.privateModel.controller?.pause("已返回设置页，请查看后手动继续")
    }

    override fun onStop() {
        appModel.settingsVisible.value = false
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pageFromIntent(intent)?.let { requestedPage.value = it }
    }

    private fun pageFromIntent(intent: Intent): DashboardPage? = when {
        intent.getBooleanExtra(EXTRA_OPEN_PRIVATE_PANEL, false) -> DashboardPage.SPECIAL
        intent.hasExtra(EXTRA_OPEN_PRIVATE_PANEL) -> DashboardPage.HOME
        else -> null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLightTapEdgeToEdge()
        appModel.privateModel.session.attachTask(taskId, savedInstanceState != null)
        if (!appModel.privateModel.session.unlocked.value) appModel.privateModel.controller?.stopAndHide()
        if (savedInstanceState == null) requestedPage.value = pageFromIntent(intent)
        setContent {
            LightTapTheme {
                val session = appModel.privateModel.session
                val unlocked by session.unlocked.collectAsStateWithLifecycle()
                val request by requestedPage.collectAsStateWithLifecycle()
                var page by rememberSaveable { mutableStateOf(DashboardPage.HOME) }
                var prompt by rememberSaveable { mutableStateOf(false) }
                var password by remember { mutableStateOf("") }
                var verifying by remember { mutableStateOf(false) }
                var error by remember { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                val taps = remember { EntryTapCounter(SystemClock::elapsedRealtime) }
                fun authorizedPage(destination: DashboardPage): DashboardPage = when {
                    destination.root == DashboardPage.SPECIAL && !unlocked -> DashboardPage.HOME
                    destination == DashboardPage.DEBUG -> DashboardPage.HOME
                    else -> destination
                }
                val activePage = authorizedPage(page)
                LaunchedEffect(request, unlocked) {
                    page = authorizedPage(request ?: page)
                    if (request != null) requestedPage.value = null
                }
                BackHandler(enabled = activePage != DashboardPage.HOME || unlocked) {
                    when {
                        activePage != activePage.root -> page = activePage.root
                        activePage == DashboardPage.SPECIAL -> moveTaskToBack(true)
                        activePage != DashboardPage.HOME -> page = DashboardPage.HOME
                        else -> moveTaskToBack(true)
                    }
                }
                Dashboard(
                    model = appModel, page = activePage, unlocked = unlocked,
                    navigate = { page = authorizedPage(it) },
                    openAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    openTest = { startActivity(Intent(this, TouchTestActivity::class.java)) },
                    titleTap = { if (!unlocked && !prompt && taps.tap()) { prompt = true; error = false } },
                )
                if (prompt && !unlocked) AlertDialog(
                    onDismissRequest = {},
                    properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                    title = { Text("访问验证") },
                    text = {
                        OutlinedTextField(
                            value = password, onValueChange = { password = it.take(32); error = false },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            enabled = !verifying, singleLine = true, label = { Text("密码") }, isError = error,
                            supportingText = { if (error) Text("验证未通过") },
                        )
                    },
                    confirmButton = {
                        TextButton(enabled = !verifying && password.isNotEmpty(), onClick = {
                            verifying = true
                            val candidate = password.toCharArray()
                            password = ""
                            scope.launch {
                                val accepted = withContext(Dispatchers.Default) {
                                    runCatching {
                                        AccessVerifier.role(candidate, BuildConfig.ACCESS_SALT, BuildConfig.ACCESS_DIGEST,
                                            BuildConfig.DEBUG_ACCESS_SALT, BuildConfig.DEBUG_ACCESS_DIGEST)
                                    }.getOrNull()
                                }
                                verifying = false
                                if (accepted != null) {
                                    appModel.privateModel.unlock(accepted)
                                    page = DashboardPage.SPECIAL
                                    prompt = false
                                } else error = true
                            }
                        }) { Text(if (verifying) "验证中" else "确认") }
                    },
                    dismissButton = {
                        TextButton(enabled = !verifying, onClick = { prompt = false; password = ""; error = false }) { Text("关闭") }
                    },
                )
            }
        }
    }
}

@Composable
private fun Dashboard(
    model: AppModel, page: DashboardPage, unlocked: Boolean, navigate: (DashboardPage) -> Unit,
    openAccessibility: () -> Unit, openTest: () -> Unit, titleTap: () -> Unit,
) {
    val config by model.config.collectAsStateWithLifecycle()
    val runtime by model.runtime.collectAsStateWithLifecycle()
    val service by model.service.collectAsStateWithLifecycle()
    val screen by model.screen.collectAsStateWithLifecycle()
    val loaded by model.loaded.collectAsStateWithLifecycle()
    val storageWritable by model.storageWritable.collectAsStateWithLifecycle()
    val storageMessage by model.storageMessage.collectAsStateWithLifecycle()
    val visible by model.overlayVisible.collectAsStateWithLifecycle()
    val visitAccess by model.privateModel.session.access.collectAsStateWithLifecycle()
    val editable = loaded && storageWritable && runtime.status != RunStatus.RUNNING
    val mismatch = config.points.isNotEmpty() && screen != null && config.screen != screen
    val pages = rememberSaveableStateHolder()
    var explainService by rememberSaveable { mutableStateOf(false) }
    var clearConfirm by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(unlocked) {
        if (!unlocked) DashboardPage.entries.filter { it.root == DashboardPage.SPECIAL }.forEach { pages.removeState(it.name) }
        pages.removeState(DashboardPage.DEBUG.name)
    }
    Scaffold(
        topBar = {
            DashboardHeader(service != null, onBack = if (page != page.root) ({ navigate(page.root) }) else null, onBrandTap = titleTap)
        },
        bottomBar = { DashboardNavigation(page, unlocked, navigate, debugging = visitAccess == VisitAccess.DEBUG) },
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
    ) { insets ->
        pages.SaveableStateProvider(page.name) {
            Column(
                Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (page.root != DashboardPage.SPECIAL) {
                    storageMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
                when (page) {
                    DashboardPage.HOME -> {
                        PageHeading("工作台", "普通连点")
                        RunCard(showTarget = true) {
                            val colors = MaterialTheme.colorScheme
                            val status = when (runtime.status) {
                                RunStatus.IDLE -> if (service == null) "点击服务未开启" else "待开始"
                                RunStatus.RUNNING -> "运行中"
                                RunStatus.PAUSED -> "已暂停"
                                RunStatus.ERROR -> "已停止"
                            }
                            RunCardStatus(status)
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("当前方案", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text("${config.mode.title}模式 · ${config.points.count { it.enabled }} 个已启用动作", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            HorizontalDivider(color = colors.outlineVariant)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("停止条件", modifier = Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                                Text(when (config.stopMode) {
                                    StopMode.MANUAL -> "手动停止"
                                    StopMode.ROUNDS -> "完成 ${config.roundLimit} 轮"
                                    StopMode.DURATION -> "运行 ${config.durationMs / 1000} 秒"
                                }, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                            }
                            if (runtime.status != RunStatus.IDLE) {
                                Text("${runtime.rounds} 轮 · ${runtime.elapsedMs / 1000} 秒", style = MaterialTheme.typography.bodySmall)
                                Text(runtime.message, color = if (runtime.status == RunStatus.ERROR) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            Button(
                                onClick = { if (service == null) explainService = true else service?.showOverlay() },
                                enabled = loaded, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text(when {
                                    !loaded -> "正在读取配置…"
                                    service == null -> "开启点击服务"
                                    visible -> "悬浮控制条已显示"
                                    else -> "显示悬浮控制条"
                                }, fontWeight = FontWeight.Bold)
                            }
                            if (runtime.status == RunStatus.PAUSED || runtime.status == RunStatus.RUNNING) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (runtime.status == RunStatus.RUNNING) {
                                        OutlinedButton(onClick = { service?.pauseRun() }, modifier = Modifier.weight(1f)) { Text("暂停") }
                                    }
                                    OutlinedButton(
                                        onClick = { service?.stopRun() }, modifier = Modifier.weight(1f),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
                                    ) { Text("停止") }
                                }
                            }
                        }
                        if (mismatch) ToolCard("请重新确认点位") {
                            Text("屏幕参数与保存时不同。请显示控制条，检查并拖动点位后再确认。", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(onClick = { service?.confirmPoints() }, enabled = editable && service != null) { Text("确认当前点位") }
                        }
                        ToolCard("动作与点位", compact = true) {
                            DashboardLink(DashboardGlyph.LIST, "编辑动作", "顺序、坐标与等待") { navigate(DashboardPage.ACTIONS) }
                            HorizontalDivider()
                            DashboardLink(DashboardGlyph.TIMER, "执行条件", "执行模式、启动与停止") { navigate(DashboardPage.RULES) }
                            HorizontalDivider()
                            DashboardLink(DashboardGlyph.TARGET, "点击测试", "查看触点与计数", openTest)
                        }
                    }
                    DashboardPage.PLANS -> {
                        PageHeading("我的方案", "保存、载入和备份普通连点配置")
                        ProfileSettings(model, editable)
                    }
                    DashboardPage.ACTIONS -> {
                        PageHeading("动作编排", "${config.mode.title}模式 · ${config.points.size} 个动作")
                        ActionSettings(model, editable) { clearConfirm = true }
                    }
                    DashboardPage.RULES -> {
                        PageHeading("执行条件", "普通连点 · 当前配置")
                        ExecutionSettings(model, config, editable)
                    }
                    DashboardPage.SETTINGS -> {
                        PageHeading("设置", "点击服务、悬浮与提醒")
                        ToolCard("点击服务", compact = true) {
                            DashboardLink(DashboardGlyph.CHECK, if (service == null) "开启点击服务" else "管理点击服务",
                                "系统无障碍设置") { if (service == null) explainService = true else openAccessibility() }
                        }
                        ControlSettings(model, editable)
                        CompletionVibrationSettingsCard(model)
                    }
                    DashboardPage.SPECIAL, DashboardPage.READINESS, DashboardPage.VISIT_PARAMETERS, DashboardPage.VISIT_RECORDS -> {
                        PrivatePanel(model, page, navigate, openAccessibility)
                    }
                    DashboardPage.DEBUG -> Unit
                }
            }
        }
    }
    if (explainService) AlertDialog(
        onDismissRequest = { explainService = false }, title = { Text("开启点击服务") },
        text = { Text("轻点使用无障碍服务，在你选择的位置模拟点击并显示悬浮控制条。请在系统设置中手动开启轻点的点击服务。\n\n如果系统提示受限制，请在轻点的应用信息页中查看「允许受限制的设置」。") },
        confirmButton = { TextButton(onClick = { explainService = false; openAccessibility() }) { Text("前往系统设置") } },
        dismissButton = { TextButton(onClick = { explainService = false }) { Text("取消") } },
    )
    if (clearConfirm && page == DashboardPage.ACTIONS) AlertDialog(
        onDismissRequest = { clearConfirm = false }, title = { Text("清空全部点位？") },
        text = { Text("此操作会删除当前 ${config.points.size} 个点位。") },
        confirmButton = {
            TextButton(enabled = editable, onClick = {
                model.edit { it.copy(points = emptyList(), screen = model.screen.value) }
                clearConfirm = false
            }) { Text("清空") }
        },
        dismissButton = { TextButton(onClick = { clearConfirm = false }) { Text("取消") } },
    )
}

@Composable
private fun ExecutionSettings(model: AppModel, config: ClickConfig, editable: Boolean) {
    ToolCard("执行模式") {
        Column(Modifier.selectableGroup()) {
            ClickMode.entries.forEach { mode ->
                ChoiceRow("${mode.title}模式", selected = config.mode == mode, enabled = editable) {
                    model.edit { it.copy(mode = mode) }
                }
            }
        }
        Text(when (config.mode) {
            ClickMode.SINGLE -> "执行第一个启用的动作。"
            ClickMode.SEQUENCE -> "按编号执行启用的动作。每个动作完成后，才进入下一步。"
            ClickMode.SIMULTANEOUS -> "每轮同时执行点击或长按。单步重复须为 1，数量受系统上限限制。"
        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (config.mode == ClickMode.SIMULTANEOUS) {
            NumberRow("每轮间隔", config.groupIntervalMs, 10, 60_000, "毫秒", editable) { n -> model.edit { it.copy(groupIntervalMs = n) } }
        }
    }
    ToolCard("启动与节奏") {
        NumberRow("启动倒计时", config.startDelayMs / 1000, 0, 86_400, "秒", editable) { n -> model.edit { it.copy(startDelayMs = n * 1000) } }
        NumberRow("每轮额外等待", config.roundDelayMs / 1000, 0, 86_400, "秒", editable) { n -> model.edit { it.copy(roundDelayMs = n * 1000) } }
    }
    ToolCard("停止条件") {
        Column(Modifier.selectableGroup()) {
            StopMode.entries.forEach { mode ->
                ChoiceRow(mode.title, selected = config.stopMode == mode, enabled = editable) { model.edit { it.copy(stopMode = mode) } }
            }
        }
        when (config.stopMode) {
            StopMode.ROUNDS -> NumberRow("执行轮数", config.roundLimit, 1, 1_000_000, "轮", editable) { n -> model.edit { it.copy(roundLimit = n) } }
            StopMode.DURATION -> NumberRow("有效运行时长", config.durationMs / 1000, 1, 86_400, "秒", editable) { n -> model.edit { it.copy(durationMs = n * 1000) } }
            StopMode.MANUAL -> Unit
        }
        Text("有效时长包含启动与轮间等待，暂停不计时。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ChoiceRow(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = selected, enabled = enabled, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
