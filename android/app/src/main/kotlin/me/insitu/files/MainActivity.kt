package me.insitu.files

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.component.OnboardingAndRomGuideSheet
import me.insitu.files.core.ui.component.OutboundPreviewDialog
import me.insitu.files.feature.chat.ChatTabScreen
import me.insitu.files.feature.classify.ClassifyTabScreen
import me.insitu.files.feature.clean.CleanTabScreen
import me.insitu.files.feature.govern.GovernTabScreen
import me.insitu.files.ui.M1AppCoordinator
import me.insitu.files.ui.M2AiCoordinator

private data class BottomTabItem(
    @StringRes val labelRes: Int,
    val icon: ImageVector
)

private val bottomTabs = listOf(
    BottomTabItem(R.string.tab_classify, Icons.AutoMirrored.Filled.List),
    BottomTabItem(R.string.tab_chat, Icons.AutoMirrored.Filled.Send),
    BottomTabItem(R.string.tab_clean, Icons.Default.CheckCircle)
)

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var coordinatorProvider: Provider<M1AppCoordinator>
    @Inject lateinit var aiCoordinatorProvider: Provider<M2AiCoordinator>

    private val bootScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            InSituDiagLog.error(InSituDiagLog.TAG_APP, "coordinator boot coroutine failed (non-fatal)", t)
            Log.e(TAG, "coordinator boot failed (non-fatal)", t)
            _bootErrorDetail.value = summarizeBootError(t)
            _bootState.value = BootState.FAILED
        }
    )
    private val _bootState = MutableStateFlow<BootState>(BootState.LOADING)
    private val bootState: StateFlow<BootState> = _bootState.asStateFlow()
    private val _bootErrorDetail = MutableStateFlow<String?>(null)
    private val bootErrorDetail: StateFlow<String?> = _bootErrorDetail.asStateFlow()

    private val _openSettingsEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 2)

    private val _showAutoPermission = MutableStateFlow(false)
    private var autoPermissionDismissed = false
    private var autoPermissionChainActive = false

    private var coordinator: M1AppCoordinator? = null
    private var aiCoordinator: M2AiCoordinator? = null

    /** 跳转系统「全部文件访问权限」页；返回时由 [onResume] 检测权限变化并自动续扫。 */
    private val storageSettingsLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            coordinator?.handleHostResume()
        }

    /** 跳转系统「使用情况访问」页（应用存储占用明细）；返回时刷新看板数据。 */
    private val usageSettingsLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            coordinator?.handleHostResume()
        }

    /** Android 13+ 通知权限按需申请：无论允许与否都不阻塞本地扫描。 */
    private val notificationPermissionLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 一键权限链专用：通知权限请求结束后立即跳入本应用「全部文件访问」开关页。 */
    private val autoPermissionNotificationLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            launchAllFilesAccessDirectly()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        _showAutoPermission.value = !Environment.isExternalStorageManager() && !autoPermissionDismissed
        bootCoordinators()
        setContent {
            InSituTheme {
                val state by bootState.collectAsState()
                val errorDetail by bootErrorDetail.collectAsState()
                val showAutoPermission by _showAutoPermission.collectAsState()
                val activeCoordinator = coordinator
                val activeAiCoordinator = aiCoordinator
                when {
                    state == BootState.FAILED -> BootFallback(
                        errorDetail = errorDetail,
                        onRetry = ::bootCoordinators,
                        onCopyError = ::copyBootErrorDetails
                    )
                    activeCoordinator == null || activeAiCoordinator == null -> BootLoading()
                    else -> InSituMainScaffold(
                        coordinator = activeCoordinator,
                        aiCoordinator = activeAiCoordinator,
                        showAutoPermission = showAutoPermission,
                        openSettingsEvents = _openSettingsEvents,
                        onAutoPermissionConfirm = ::startAutoPermissionChain,
                        onAutoPermissionDismiss = ::dismissAutoPermissionPrompt
                    )
                }
            }
        }
    }

    private fun bootCoordinators() {
        _bootErrorDetail.value = null
        _bootState.value = BootState.LOADING
        bootScope.launch {
            try {
                // 全程在后台线程装配 Hilt 单例，避免 Room / BundledSQLiteDriver 在主线程打开 DB。
                val active = coordinatorProvider.get()
                val activeAi = aiCoordinatorProvider.get()
                withContext(Dispatchers.Main.immediate) {
                    attachCoordinatorCallbacks(active)
                    active.start()
                    activeAi.start()
                    coordinator = active
                    aiCoordinator = activeAi
                    observeSecureWindow(activeAi)
                    _bootState.value = BootState.READY
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "coordinator boot failed (non-fatal)", t)
                Log.e(TAG, "coordinator boot failed (non-fatal)", t)
                _bootErrorDetail.value = summarizeBootError(t)
                _bootState.value = BootState.FAILED
            }
        }
    }

    /** 复制启动诊断报告（含脱敏后的错误摘要 + 诊断日志），便于真机排障。 */
    private fun copyBootErrorDetails() {
        val detail = _bootErrorDetail.value.orEmpty()
        bootScope.launch {
            val report = withContext(Dispatchers.IO) {
                buildString {
                    append("==== 原位 · InSitu 启动诊断报告 ====\n")
                    append("生成时间: ").append(InSituDiagLog.formatTime(System.currentTimeMillis())).append('\n')
                    append("启动错误摘要:\n")
                    append(detail.ifBlank { "（暂无错误摘要）" }).append("\n\n")
                    append(InSituDiagLog.exportReport(bootDeviceSummary()))
                }
            }
            withContext(Dispatchers.Main.immediate) {
                val copied = runCatching {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (clipboard == null) {
                        false
                    } else {
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText("InSitu boot diagnostic report", report)
                        )
                        true
                    }
                }.onFailure {
                    InSituDiagLog.error(InSituDiagLog.TAG_APP, "copy boot error details failed", it)
                }.getOrDefault(false)
                Toast.makeText(
                    this@MainActivity,
                    if (copied) R.string.govern_copy_success else R.string.govern_copy_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun bootDeviceSummary(): String =
        "InSitu ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | " +
            "API ${Build.VERSION.SDK_INT} | manufacturer=${Build.MANUFACTURER} | model=${Build.MODEL}"

    /** 仅保留异常类名、消息与前 4 帧堆栈，并做密钥/Token 脱敏，避免真机报错成为盲墙。 */
    private fun summarizeBootError(t: Throwable): String {
        val header = "${t.javaClass.name}: ${t.message.orEmpty()}"
        val frames = t.stackTrace.take(4).joinToString("\n") { frame ->
            "    at ${frame.className}.${frame.methodName}(${frame.fileName ?: "Unknown"}:${frame.lineNumber})"
        }
        return redactBootText("$header\n$frames".take(1_200))
    }

    private fun redactBootText(raw: String): String {
        var text = raw.replace(Regex("[\\r\\t]+"), " ").replace("\n\n+".toRegex(), "\n")
        text = BOOT_BEARER_REGEX.replace(text) { match ->
            "${match.value.substringBefore(' ', "Bearer")} ***"
        }
        text = BOOT_SECRET_BARE_REGEX.replace(text, "***")
        text = BOOT_SECRET_KV_REGEX.replace(text) { match -> "${match.groupValues[1]}=***" }
        return text.take(1_200)
    }

    private fun observeSecureWindow(activeAi: M2AiCoordinator) {
        bootScope.launch {
            activeAi.secureWindowRequired.collect { required ->
                withContext(Dispatchers.Main.immediate) {
                    if (required) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }
            }
        }
    }

    private fun attachCoordinatorCallbacks(active: M1AppCoordinator) {
        active.storageSettingsLauncher = { intent ->
            storageSettingsLauncher.launch(intent)
        }
        active.usageSettingsLauncher = { intent ->
            runCatching { usageSettingsLauncher.launch(intent) }.onFailure { runCatching { startActivity(intent) } }
        }
        active.notificationPermissionRequester = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
        active.onOpenSettingsRequested = { _openSettingsEvents.tryEmit(Unit) }
    }

    private fun startAutoPermissionChain() {
        autoPermissionChainActive = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val launched = runCatching {
                autoPermissionNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                true
            }.getOrDefault(false)
            if (!launched) launchAllFilesAccessDirectly()
        } else {
            launchAllFilesAccessDirectly()
        }
    }

    private fun launchAllFilesAccessDirectly() {
        val appIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )
        val appPageLaunched = runCatching {
            storageSettingsLauncher.launch(appIntent)
            true
        }.getOrDefault(false)
        if (!appPageLaunched) {
            val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            val fallbackLaunched = runCatching {
                storageSettingsLauncher.launch(fallback)
                true
            }.getOrDefault(false)
            if (!fallbackLaunched) {
                runCatching { startActivity(fallback) }
            }
        }
    }

    private fun dismissAutoPermissionPrompt() {
        autoPermissionDismissed = true
        autoPermissionChainActive = false
        _showAutoPermission.value = false
    }

    override fun onResume() {
        super.onResume()
        val active = coordinator
        if (active != null) attachCoordinatorCallbacks(active)
        val granted = Environment.isExternalStorageManager()
        if (granted) {
            val shouldStartScan = _showAutoPermission.value || autoPermissionChainActive
            _showAutoPermission.value = false
            autoPermissionChainActive = false
            autoPermissionDismissed = true
            active?.handleHostResume()
            if (shouldStartScan && active != null) {
                active.onStartLocalScan()
            }
            return
        }
        if (!autoPermissionDismissed) {
            _showAutoPermission.value = true
        }
        active?.handleHostResume()
    }

    override fun onDestroy() {
        val active = coordinator
        val activeAi = aiCoordinator
        if (active != null) {
            active.storageSettingsLauncher = null
            active.usageSettingsLauncher = null
            active.notificationPermissionRequester = null
            active.onOpenSettingsRequested = null
            if (isFinishing) active.stop()
        }
        if (activeAi != null && isFinishing) activeAi.stop()
        if (isFinishing) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        bootScope.cancel()
        super.onDestroy()
    }

    private enum class BootState { LOADING, READY, FAILED }

    companion object {
        private const val TAG = "MainActivity"
        private val BOOT_BEARER_REGEX = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{6,}")
        private val BOOT_SECRET_BARE_REGEX = Regex(
            "(?i)\\b(sk-[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{16,}|ghp_[A-Za-z0-9]{16,})\\b"
        )
        private val BOOT_SECRET_KV_REGEX = Regex(
            "(?i)(api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|token|secret|password|passwd|pwd|authorization|bearer|key)" +
                "\\s*[:=]\\s*([^\\s,;\"']+)"
        )
    }
}

@Composable
private fun AutoPermissionPromptDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.auto_permission_title)) },
        text = { Text(text = stringResource(R.string.auto_permission_message)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.auto_permission_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.auto_permission_later))
            }
        }
    )
}

@Composable
private fun BootLoading() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun BootFallback(
    errorDetail: String?,
    onRetry: () -> Unit,
    onCopyError: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(PaddingValues(horizontal = 24.dp)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(text = stringResource(R.string.boot_failed))
            if (!errorDetail.isNullOrBlank()) {
                Card(modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                    ) {
                        Text(
                            text = errorDetail,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRetry) {
                    Text(text = stringResource(R.string.boot_retry))
                }
                OutlinedButton(onClick = onCopyError) {
                    Text(text = stringResource(R.string.boot_copy_error))
                }
            }
        }
    }
}

@Composable
fun InSituMainScaffold(
    coordinator: M1AppCoordinator,
    aiCoordinator: M2AiCoordinator,
    showAutoPermission: Boolean = false,
    openSettingsEvents: Flow<Unit> = emptyFlow(),
    onAutoPermissionConfirm: () -> Unit = {},
    onAutoPermissionDismiss: () -> Unit = {}
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val classifyState by coordinator.classifyState.collectAsState()
    val cleanState by coordinator.cleanState.collectAsState()
    val governState by aiCoordinator.governState.collectAsState()
    val chatState by aiCoordinator.chatState.collectAsState()
    val showOnboarding by aiCoordinator.showOnboarding.collectAsState()
    val onboardingSection by aiCoordinator.onboardingSection.collectAsState()
    val outboundPreview by aiCoordinator.outboundPreview.collectAsState()
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    LaunchedEffect(aiCoordinator) {
        aiCoordinator.navigateToTab.collect { index ->
            when (index) {
                3 -> showSettings = true
                in 0..2 -> {
                    selectedTab = index
                    showSettings = false
                }
                else -> Unit
            }
        }
    }

    LaunchedEffect(openSettingsEvents) {
        openSettingsEvents.collect { showSettings = true }
    }

    LaunchedEffect(coordinator, aiCoordinator, snackbarHostState) {
        launch {
            coordinator.snackbarMessages.collect { message ->
                snackbarHostState.showSnackbar(
                    message = message,
                    duration = SnackbarDuration.Long,
                    withDismissAction = true
                )
            }
        }
        launch {
            aiCoordinator.snackbarMessages.collect { message ->
                snackbarHostState.showSnackbar(
                    message = message,
                    duration = SnackbarDuration.Long,
                    withDismissAction = true
                )
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        bottomBar = {
            if (!imeVisible) {
                NavigationBar {
                    bottomTabs.forEachIndexed { index, item ->
                        val label = stringResource(item.labelRes)
                        NavigationBarItem(
                            selected = !showSettings && selectedTab == index,
                            onClick = {
                                selectedTab = index
                                showSettings = false
                            },
                            icon = { Icon(imageVector = item.icon, contentDescription = label) },
                            label = { Text(text = label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        val modifier = Modifier
            .padding(innerPadding)
            .consumeWindowInsets(innerPadding)
        Column(modifier = modifier.fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 1.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showSettings) {
                        IconButton(onClick = { showSettings = false }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.settings_back_cd)
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            if (showSettings) R.string.tab_settings else bottomTabs[selectedTab.coerceIn(0, bottomTabs.lastIndex)].labelRes
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = if (showSettings) 0.dp else 12.dp)
                    )
                    if (!showSettings) {
                        IconButton(onClick = { showSettings = true }) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = stringResource(R.string.settings_open_cd)
                            )
                        }
                    }
                }
            }
            Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                when {
                    showSettings -> GovernTabScreen(
                        modifier = Modifier.fillMaxSize(),
                        state = governState,
                        actions = aiCoordinator.governActions
                    )
                    selectedTab == 0 -> ClassifyTabScreen(
                        modifier = Modifier.fillMaxSize(),
                        state = classifyState,
                        actions = coordinator
                    )
                    selectedTab == 1 -> ChatTabScreen(
                        modifier = Modifier.fillMaxSize(),
                        state = chatState,
                        actions = aiCoordinator.chatActions
                    )
                    else -> CleanTabScreen(
                        modifier = Modifier.fillMaxSize(),
                        state = cleanState,
                        actions = coordinator.cleanActions
                    )
                }
            }
        }
    }

    if (showAutoPermission) {
        AutoPermissionPromptDialog(
            onConfirm = onAutoPermissionConfirm,
            onDismiss = onAutoPermissionDismiss
        )
    }

    if (showOnboarding) {
        OnboardingAndRomGuideSheet(
            onDismiss = aiCoordinator::dismissOnboarding,
            initialSection = onboardingSection,
            detectedBrandId = governState.detectedBrandId,
            androidVersionLabel = governState.androidVersionLabel,
            hasAllFilesAccess = governState.health.hasAllFilesAccess,
            onOpenAllFilesSettings = aiCoordinator.governActions::onOpenAllFilesSettings,
            onOpenAppListSettings = aiCoordinator.governActions::onOpenAppListPermissionSettings,
            onOpenBatterySettings = aiCoordinator.governActions::onOpenBatterySettings,
            onOpenBackgroundSelfCheck = aiCoordinator.governActions::onOpenBackgroundSelfCheck,
            onOpenByokSetup = {
                aiCoordinator.dismissOnboarding()
                showSettings = true
            },
            onSkipOnboarding = aiCoordinator::dismissOnboarding,
            onFinishOnboarding = aiCoordinator::dismissOnboarding,
            onSkipRomSetup = aiCoordinator::dismissOnboarding
        )
    }

    outboundPreview?.let { preview ->
        OutboundPreviewDialog(
            preview = preview,
            onConfirm = aiCoordinator::onConfirmOutboundPreview,
            onCancel = aiCoordinator::onCancelOutboundPreview,
            onSecureWindowRequired = aiCoordinator::onOutboundPreviewSecureWindowRequired
        )
    }
}
