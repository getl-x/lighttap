package cn.lighttap.app

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun PrivatePanel(model: AppModel, page: DashboardPage, navigate: (DashboardPage) -> Unit, openAccessibility: () -> Unit) {
    val local = model.privateModel
    val access by local.session.access.collectAsStateWithLifecycle()
    val debugging = access == VisitAccess.DEBUG
    val settings by local.settings.collectAsStateWithLifecycle()
    val task by local.selectedTask.collectAsStateWithLifecycle()
    val taskStates = VisitTask.entries.associateWith { local.visitState(it).collectAsStateWithLifecycle().value }
    val state = taskStates.getValue(task)
    val otherActive = taskStates.any { (other, status) -> other != task && status.active }
    val anyActive = state.active || otherActive
    val taskTitle = "${task.title}任务"
    val taskGlyph = when (task) {
        VisitTask.POPULATION -> DashboardGlyph.LIST
        VisitTask.HOUSING -> DashboardGlyph.HOUSE
        VisitTask.ENTERPRISE -> DashboardGlyph.CASE
    }
    val service by model.service.collectAsStateWithLifecycle()
    val screen by model.screen.collectAsStateWithLifecycle()
    val taskProbes = VisitTask.entries.associateWith { local.probeResult(it).collectAsStateWithLifecycle().value }
    val probe = taskProbes.getValue(task)
    val storageError by local.storageError.collectAsStateWithLifecycle()
    val saving by local.saving.collectAsStateWithLifecycle()
    val cacheBusy by local.runtimeCacheBusy.collectAsStateWithLifecycle()
    val controller = local.controller
    val context = LocalContext.current
    val supported = Build.VERSION.SDK_INT >= 30
    val probing = taskProbes.values.any { it == "正在只读检查，未执行操作" }
    val owner = LocalLifecycleOwner.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(settings.recognition, service) {
        if (settings.recognition == VisitRecognition.IMAGE) local.controller?.warmImageRecognition()
    }
    val targetInstalled = remember(revision) {
        runCatching { context.packageManager.getApplicationInfo(PrivateModel.TARGET, 0) }.isSuccess
    }
    val checks = listOf(
        "点击服务" to (service != null),
        "目标应用已安装" to targetInstalled,
        "屏幕参数可读" to (screen != null),
        "画面核验能力 · Android 11 及以上" to supported,
    )
    val allReady = checks.all { it.second }
    when (page) {
        DashboardPage.SPECIAL -> {
            PageHeading(if (debugging) "走访调试" else "专用任务",
                if (debugging) "填表后返回待办，按间隔重复测试" else "走访填报 · 蒙政通")
            VisitSwitch(task) { local.selectedTask.value = it }
            val canArm = allReady && !anyActive && !probing && !saving && !cacheBusy && settings.error(debugging) == null && storageError == null
            val status = when {
                state.active -> state.message
                otherActive -> "另一项走访任务正在运行"
                cacheBusy -> "正在清理运行缓存…"
                probing -> "正在只读检查"
                saving -> "正在保存设置…"
                storageError != null -> "设置保存失败"
                !allReady -> "请完成开始前检查"
                settings.error(debugging) != null -> "请检查运行参数"
                else -> state.message.takeIf { state.rounds > 0 } ?: "可开始逐步运行"
            }
            RunCard {
                val colors = MaterialTheme.colorScheme
                val roundsLabel = if (debugging) "调试轮" else "轮成功"
                RunCardStatus(if (state.active || state.rounds > 0) "运行状态 · ${state.rounds} $roundsLabel" else "运行状态")
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(status, style = if (state.active) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    val recognition = if (settings.recognition == VisitRecognition.IMAGE) "图像识别" else "控件识别"
                    val mode = when {
                        state.active && state.execution == VisitExecution.STEP_TEST -> VisitRunMode.ONCE.label
                        settings.mode == VisitRunMode.COUNT -> "目标 ${settings.countText} 轮"
                        else -> settings.mode.label
                    }
                    Text("$recognition · $mode · 间隔 ${settings.waitText} 秒", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                storageError?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
                if (state.active) {
                    if (state.pendingSubmission) Text("正在等待返回待办页，期间不会再次提交。", color = colors.tertiary)
                    if (state.status == VisitStatus.WAITING && state.remainingWaitMs > 0) {
                        val waitLabel = if (debugging) "距返回" else "提交间隔剩余"
                        Text("$waitLabel ${countdown(state.remainingWaitMs)}", style = MaterialTheme.typography.titleMedium)
                    }
                    Text("下一步：${state.step.label(debugging)}", color = colors.onSurfaceVariant)
                    Text("返回目标应用，通过控制条继续或暂停。", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = { controller?.stop() }, modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
                    ) { Text("停止任务") }
                }
            }
            if (!state.active) {
                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    VisitModeCard(
                        glyph = taskGlyph, title = "逐步运行",
                        description = if (debugging) "每一步完成后暂停，返回前需手动继续。" else "每一步完成后暂停，提交前需手动继续。",
                        action = "进入逐步运行", enabled = canArm, emphasized = true,
                    ) { controller?.arm(VisitExecution.STEP_TEST, task) }
                    VisitModeCard(
                        glyph = if (task == VisitTask.POPULATION) DashboardGlyph.TIMER else taskGlyph,
                        title = when {
                            debugging -> "自动调试"
                            settings.recognition == VisitRecognition.IMAGE -> "正式运行 · 图像备用"
                            else -> "正式运行"
                        },
                        description = if (debugging) "填表、返回待办并倒计时，按设定轮数运行。"
                            else "按运行设置执行，控制条显示进度和提交倒计时。",
                        action = if (debugging) "进入自动调试" else "进入正式运行", enabled = canArm, emphasized = false,
                    ) { controller?.arm(VisitExecution.FORMAL, task) }
                    Text("回到对应的待办列表，用悬浮控制条开始。", color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            ToolCard("准备与管理", compact = true) {
                DashboardLink(DashboardGlyph.CHECK, "开始前检查",
                    if (allReady) "4 项环境检查就绪" else "${checks.count { it.second }}/${checks.size} 项已就绪") { navigate(DashboardPage.READINESS) }
                HorizontalDivider()
                DashboardLink(DashboardGlyph.SETTINGS, "运行参数",
                    if (debugging) "识别方式、轮数与调试间隔" else "识别方式、轮数与提交间隔") { navigate(DashboardPage.VISIT_PARAMETERS) }
                HorizontalDivider()
                DashboardLink(DashboardGlyph.HISTORY, "记录与诊断", "运行记录、只读检查与缓存") { navigate(DashboardPage.VISIT_RECORDS) }
            }
        }
        DashboardPage.READINESS -> {
            PageHeading("开始前检查", taskTitle)
            ToolCard("环境检查") {
                checks.forEach { (label, ready) -> ReadinessRow(label, ready) }
                if (service == null) OutlinedButton(onClick = openAccessibility) { Text("开启点击服务") }
            }
        }
        DashboardPage.VISIT_PARAMETERS -> {
            PageHeading("运行参数", taskTitle)
            VisitParameters(local, settings, task, debugging, editable = !anyActive, recognitionEditable = !anyActive && !probing && !saving)
        }
        DashboardPage.VISIT_RECORDS -> {
            PageHeading("记录与诊断", taskTitle)
            VisitRecords(model, state, probe, task, debugging, service != null && !otherActive, cacheBusy)
        }
        else -> Unit
    }
}

@Composable
private fun VisitModeCard(
    glyph: DashboardGlyph, title: String, description: String, action: String,
    enabled: Boolean, emphasized: Boolean, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(17.dp),
        color = colors.surface, border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(38.dp).background(if (emphasized) colors.primaryContainer else colors.surfaceVariant, RoundedCornerShape(11.dp)),
                    contentAlignment = Alignment.Center,
                ) { DashboardIcon(glyph, if (emphasized) colors.onPrimaryContainer else colors.onSurfaceVariant) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(description, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            if (emphasized) {
                Button(onClick = onClick, enabled = enabled, modifier = button) { Text(action) }
            } else {
                OutlinedButton(onClick = onClick, enabled = enabled, modifier = button) { Text(action) }
            }
        }
    }
}

@Composable
private fun VisitSwitch(task: VisitTask, select: (VisitTask) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(4.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (option in VisitTask.entries) {
                val selected = option == task
                Surface(
                    onClick = { select(option) },
                    selected = selected,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    color = if (selected) colors.surface else colors.surfaceVariant,
                    border = if (selected) BorderStroke(1.dp, colors.outlineVariant) else null,
                ) {
                    Box(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                        Text(option.title, color = if (selected) colors.primary else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}

private val VisitRunMode.label: String get() = when (this) {
    VisitRunMode.ONCE -> "执行一次"
    VisitRunMode.COUNT -> "指定轮数"
    VisitRunMode.CONTINUOUS -> "持续运行"
}

@Composable
private fun VisitParameters(local: PrivateModel, settings: VisitSettings, task: VisitTask, debugging: Boolean,
                            editable: Boolean, recognitionEditable: Boolean) {
    var details by rememberSaveable { mutableStateOf(false) }
    ToolCard("识别方式") {
        Column(Modifier.selectableGroup()) {
            VisitRecognition.entries.forEach { recognition ->
                ChoiceRow(recognition.title, selected = settings.recognition == recognition, enabled = recognitionEditable) {
                    local.edit { it.copy(recognition = recognition) }
                }
            }
        }
        Text("图像识别在本机处理截图。", style = MaterialTheme.typography.bodySmall)
    }
    ToolCard(if (debugging) "轮数与调试间隔" else "轮数与提交间隔") {
        Column(Modifier.selectableGroup()) {
            VisitRunMode.entries.forEach { mode ->
                ChoiceRow(mode.label, selected = settings.mode == mode, enabled = editable) { local.edit { it.copy(mode = mode) } }
            }
        }
        if (settings.mode == VisitRunMode.COUNT) OutlinedTextField(
            value = settings.countText, onValueChange = { value -> local.edit { it.copy(countText = value) } },
            label = { Text("成功轮数") }, enabled = editable, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = settings.waitText, onValueChange = { value -> local.edit { it.copy(waitText = value) } },
            label = { Text(if (debugging) "两次返回最小间隔（秒）" else "两次提交最小间隔（秒）") }, enabled = editable, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
            supportingText = { Text(if (debugging) "范围 61～86400 秒。确认回到待办后开始计时。"
                else "范围 61～86400 秒。填写和核验计入间隔。") }, isError = settings.error(debugging) != null,
        )
        settings.error(debugging)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = { details = !details }) { Text(if (details) "收起运行说明" else "查看计时与核验规则") }
        if (details) {
            Text(if (debugging) "表单核验后点击左上角返回。待办列表确认后开始计时，暂停期间计时继续。"
                else "提交后，从首次识别到待办页按钮或空列表提示开始计时。等待返回期间禁止再次提交，暂停期间计时继续。",
                style = MaterialTheme.typography.bodySmall)
            Text("待办为空时会先复核。指定轮数未完成时保留进度，可刷新待办后继续。", style = MaterialTheme.typography.bodySmall)
            Text(when (task) {
                VisitTask.HOUSING -> "检查地址使用住所地址，为空时填写松州园小区。走访描述填写无异常。已有不同内容时暂停。"
                VisitTask.POPULATION -> "检查地址填写松州园小区，走访描述填写无异常。已有其他内容或状态异常时停止。"
                VisitTask.ENTERPRISE -> "检查地址使用表单上方的地址，读不到唯一地址时暂停。走访描述填写无异常。"
            },
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun VisitRecords(model: AppModel, state: VisitState, probe: String, task: VisitTask, debugging: Boolean, serviceReady: Boolean, cacheBusy: Boolean) {
    val local = model.privateModel
    val history by local.visitHistory(task, debugging).collectAsStateWithLifecycle()
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var clear by rememberSaveable { mutableStateOf(false) }
    ToolCard("本次运行记录") {
        Text("已执行：${state.lastStep}\n本步结果：${state.result.ifBlank { "尚无" }}", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "收起近期记录" else "近期记录 · ${history.size}") }
        if (showHistory) {
            Text("最多保留本次应用运行的 30 条状态。", style = MaterialTheme.typography.bodySmall)
            val formatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
            history.asReversed().forEach { event ->
                HorizontalDivider()
                Text("${formatter.format(Date(event.timeMs))} · ${event.rounds} 轮 · ${event.step}\n${event.message}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    ToolCard("诊断工具") {
        Text("只读检查：$probe", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { clear = true }, enabled = serviceReady && !cacheBusy) {
            Text(if (cacheBusy) "正在清理运行缓存…" else "清理运行缓存")
        }
    }
    VisitDebugSettingsCard(local)
    CompletionVibrationSettingsCard(model)
    VisitReminderSettings()
    if (clear) AlertDialog(
        onDismissRequest = { clear = false }, title = { Text("清理运行缓存？") },
        text = { Text("清理会停止任务，并清除运行步骤、计数、待处理状态及识图缓存。请回到待办列表重新开始。") },
        confirmButton = {
            TextButton(enabled = serviceReady && !cacheBusy, onClick = { local.controller?.clearRuntimeCache(task); clear = false }) { Text("确认清理") }
        },
        dismissButton = { TextButton(onClick = { clear = false }) { Text("取消") } },
    )
}

@Composable
private fun VisitReminderSettings() {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    val notification = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { revision++ }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val allowed = remember(revision) { context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() }
    ToolCard("任务提醒") {
        Text("正式运行每 5 分钟短震两下。工作日 11:15、17:00 正在运行时，显示顶部提醒与无声通知。", style = MaterialTheme.typography.bodySmall)
        Text(if (allowed) "系统通知已允许" else "系统通知未允许", color = if (allowed) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary)
        TextButton(onClick = {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notification.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("管理提醒通知") }
    }
}

@Composable
private fun ReadinessRow(label: String, ready: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(if (ready) "就绪" else "待完成", color = if (ready) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
    }
}
