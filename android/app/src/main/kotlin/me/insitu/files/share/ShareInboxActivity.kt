package me.insitu.files.share

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.insitu.files.R
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.data.repo.DefaultScanSources
import me.insitu.files.core.data.rules.BuiltInModSignatureRules
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.storage.InboxIngestRequest
import me.insitu.files.core.domain.storage.InboxIngestResult
import me.insitu.files.core.domain.storage.L0InboxWriter
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.di.RoomCustomCategoryService

/**
 * Share Sheet / Open With（ACTION_SEND、ACTION_SEND_MULTIPLE、ACTION_VIEW）接收入口：
 * 将外部共享文件通过 [L0InboxWriter] 以 64KB 缓冲流式复制到原位收件箱，并在同一工作协程内
 * 立即完成 Magic Bytes 探测 + 性质自动分类 + `IndexRepository`（files / virtual_classifications / files_fts）写通。
 * 入箱成功后弹出「收录到自定义文件夹」，支持一键选已有分类或新建文件夹并收录。
 *
 * 只读打开来源 Uri（`contentResolver.openInputStream`），绝不修改、移动或删除源文件；
 * 任何失败只展示脱敏结果文案，不向用户泄露异常堆栈。
 */
@AndroidEntryPoint
class ShareInboxActivity : ComponentActivity() {

    @Inject
    lateinit var inboxWriter: L0InboxWriter

    @Inject
    lateinit var db: InSituDatabase

    @Inject
    lateinit var natureAnalyzer: FileNatureAnalyzer

    @Inject
    lateinit var customCategoryService: RoomCustomCategoryService

    private val uiState = mutableStateOf<InboxUiState>(InboxUiState.Working)
    private var ingestJob: Job? = null
    private var autoFinishJob: Job? = null
    private var assignInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            InSituTheme {
                ShareInboxDialog(
                    state = uiState.value,
                    onDismiss = { finish() },
                    onAssignExisting = { path ->
                        assignSharedFiles(targetPath = path, createNew = false, memoryHint = "")
                    },
                    onCreateAndAssign = { path, hint ->
                        assignSharedFiles(targetPath = path, createNew = true, memoryHint = hint)
                    },
                    onSkip = { finish() }
                )
            }
        }
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        ingestJob?.cancel()
        autoFinishJob?.cancel()
        assignInFlight = false
        val uris = extractIncomingUris(incoming)
        val action = incoming?.action.orEmpty()
        InSituDiagLog.info(
            InSituDiagLog.TAG_SHARE,
            "share received: action=$action, uriCount=${uris.size}"
        )
        if (uris.isEmpty()) {
            InSituDiagLog.warn(InSituDiagLog.TAG_SHARE, "share received with no resolvable URI: action=$action")
            uiState.value = InboxUiState.Empty
            autoFinish(EMPTY_AUTO_FINISH_DELAY_MS)
            return
        }

        uiState.value = InboxUiState.Working
        ingestJob = lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    DefaultScanSources.ensureSources(db, Environment.isExternalStorageManager(), applicationContext)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    InSituDiagLog.error(InSituDiagLog.TAG_SHARE, "ensure scan sources failed before ingest", t)
                }
                try {
                    natureAnalyzer.setRules(BuiltInModSignatureRules.load(db))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    InSituDiagLog.warn(InSituDiagLog.TAG_SHARE, "load mod signature rules failed", t)
                }
                ingestAll(uris, incoming?.type)
            }
            InSituDiagLog.log(
                if (outcome.failureCount == 0) InSituDiagLog.LEVEL_INFO else InSituDiagLog.LEVEL_WARN,
                InSituDiagLog.TAG_SHARE,
                "share ingest finished: success=${outcome.successCount}, failed=${outcome.failureCount}, " +
                    "insufficientSpace=${outcome.insufficientSpace}"
            )
            val allFailed = outcome.successCount == 0 && outcome.failureCount > 0
            Toast.makeText(
                this@ShareInboxActivity,
                resultMessage(outcome),
                if (allFailed) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
            if (outcome.successCount > 0 && outcome.fileIds.isNotEmpty()) {
                val (categoryPaths, suggestedPath) = withContext(Dispatchers.IO) {
                    val categories = try {
                        customCategoryService.listAllCategories()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        InSituDiagLog.warn(InSituDiagLog.TAG_SHARE, "list categories for share inbox failed", t)
                        emptyList()
                    }
                    val paths = categories.map { it.categoryPath }
                    val suggested = suggestCategoryForSharedFile(categories, outcome.firstName, outcome.firstExt)
                    paths to suggested
                }
                uiState.value = outcome.copy(
                    availableCategories = categoryPaths,
                    suggestedPath = suggestedPath
                )
            } else {
                uiState.value = outcome
                autoFinish(
                    if (outcome.successCount > 0) RESULT_AUTO_FINISH_DELAY_MS
                    else FAILURE_AUTO_FINISH_DELAY_MS
                )
            }
        }
    }

    private fun assignSharedFiles(targetPath: String, createNew: Boolean, memoryHint: String) {
        if (assignInFlight) return
        val finished = uiState.value as? InboxUiState.Finished ?: return
        val fileIds = finished.fileIds
        if (fileIds.isEmpty()) {
            finish()
            return
        }
        val normalized = CustomCategoryNode.normalizePath(targetPath)
        if (normalized.isEmpty()) {
            Toast.makeText(this, "请输入有效的文件夹路径", Toast.LENGTH_SHORT).show()
            return
        }
        assignInFlight = true
        ingestJob?.cancel()
        ingestJob = lifecycleScope.launch {
            var assigned = 0
            try {
                assigned = withContext(Dispatchers.IO) {
                    if (createNew) {
                        val created = customCategoryService.createCategory(normalized, memoryHint.trim())
                        if (created == null) {
                            InSituDiagLog.warn(
                                InSituDiagLog.TAG_SHARE,
                                "create category failed before share assignment: $normalized"
                            )
                            return@withContext 0
                        }
                    }
                    customCategoryService.assignFiles(fileIds, normalized)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(
                    InSituDiagLog.TAG_SHARE,
                    "assign shared files failed: path=$normalized, createNew=$createNew",
                    t
                )
                assigned = 0
            } finally {
                assignInFlight = false
            }
            if (assigned > 0) {
                Toast.makeText(this@ShareInboxActivity, "已收录到「$normalized」", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                Toast.makeText(this@ShareInboxActivity, "收录未成功，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        ingestJob?.cancel()
        autoFinishJob?.cancel()
        super.onDestroy()
    }

    private suspend fun ingestAll(uris: List<Uri>, fallbackMime: String?): InboxUiState.Finished {
        var successCount = 0
        var failureCount = 0
        var insufficientSpace = false
        val ingestedFileIds = ArrayList<String>()
        var firstName: String? = null
        var firstExt: String? = null
        for (uri in uris) {
            val meta = resolveMeta(uri)
            val name = meta.first
            val mime = runCatching { contentResolver.getType(uri) }.getOrNull() ?: fallbackMime
            InSituDiagLog.info(
                InSituDiagLog.TAG_SHARE,
                "ingest start: name=$name, mime=${mime.orEmpty()}, declaredSize=${meta.second ?: "unknown"}, uri=$uri"
            )
            val result = try {
                inboxWriter.ingestIntoInbox(
                    InboxIngestRequest(
                        originalDisplayName = name,
                        declaredMimeType = mime,
                        declaredSizeBytes = meta.second,
                        sourceChannelTag = SOURCE_CHANNEL_TAG,
                        openSourceStream = {
                            contentResolver.openInputStream(uri)
                                ?: throw IOException("source stream unavailable")
                        }
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Exception) {
                InSituDiagLog.error(InSituDiagLog.TAG_SHARE, "ingest exception: name=$name", t)
                InboxIngestResult.Failure("${t.javaClass.simpleName}: ${t.message.orEmpty()}", false)
            }
            when (result) {
                is InboxIngestResult.Success -> {
                    successCount++
                    ingestedFileIds.add(result.fileId)
                    if (firstName == null) {
                        firstName = name
                        firstExt = name.substringAfterLast('.', "").lowercase()
                            .takeIf { it.isNotBlank() }
                    }
                    InSituDiagLog.info(
                        InSituDiagLog.TAG_SHARE,
                        "ingest success: name=$name, fileId=${result.fileId}, bytes=${result.sizeBytes}, path=${result.finalPath}"
                    )
                }
                is InboxIngestResult.Failure -> {
                    failureCount++
                    insufficientSpace = insufficientSpace || result.insufficientSpace
                    InSituDiagLog.error(
                        InSituDiagLog.TAG_SHARE,
                        "ingest failed: name=$name, reason=${result.reason}, insufficientSpace=${result.insufficientSpace}"
                    )
                }
            }
        }
        return InboxUiState.Finished(
            successCount = successCount,
            failureCount = failureCount,
            insufficientSpace = insufficientSpace,
            fileIds = ingestedFileIds,
            firstName = firstName,
            firstExt = firstExt
        )
    }

    private fun suggestCategoryForSharedFile(
        categories: List<CustomCategoryNode>,
        fileName: String?,
        ext: String?
    ): String? {
        if (categories.isEmpty()) return null
        val lowerName = fileName.orEmpty().lowercase()
        val lowerExt = ext.orEmpty().lowercase()
        var bestPath: String? = null
        var bestScore = 0
        for (node in categories) {
            var score = 0
            val pathLower = node.categoryPath.lowercase()
            val hint = node.memoryHint.trim().lowercase()
            if (lowerExt.isNotEmpty() && (pathLower.contains(lowerExt) || hint.contains(lowerExt))) {
                score += 1
            }
            for (segment in node.categoryPath.split('/')) {
                val seg = segment.trim().lowercase()
                if (seg.length >= 2 && lowerName.contains(seg)) score += 4
            }
            if (hint.isNotEmpty()) {
                for (token in hint.split(Regex("[\\s,，、;；/|]+"))) {
                    if (token.length >= 2 && lowerName.contains(token)) score += 3
                }
                if (lowerName.isNotEmpty() && hint.contains(lowerName)) score += 2
            }
            if (score > bestScore) {
                bestScore = score
                bestPath = node.categoryPath
            }
        }
        return bestPath ?: categories.first().categoryPath
    }

    private fun resolveMeta(uri: Uri): Pair<String, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        val s = cursor.getLong(sizeIdx)
                        if (s >= 0L) size = s
                    }
                }
            }
        }
        val resolvedName = name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.takeIf { it.isNotBlank() }
            ?: FALLBACK_DISPLAY_NAME
        return resolvedName to size
    }

    private fun resultMessage(state: InboxUiState.Finished): String = when {
        state.successCount > 0 && state.failureCount == 0 ->
            getString(R.string.share_inbox_result_success, state.successCount)
        state.successCount > 0 ->
            getString(R.string.share_inbox_result_partial, state.successCount, state.failureCount)
        state.insufficientSpace -> getString(R.string.share_inbox_insufficient_space)
        else -> getString(R.string.share_inbox_result_failed)
    }

    private fun autoFinish(delayMs: Long) {
        autoFinishJob?.cancel()
        autoFinishJob = lifecycleScope.launch {
            delay(delayMs)
            if (!isFinishing && !isDestroyed) finish()
        }
    }

    private fun extractIncomingUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val collected = LinkedHashSet<Uri>()
        intent.data?.let { collected.add(it) }
        when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris: ArrayList<Uri>? = IntentCompat.getParcelableArrayListExtra(
                    intent, Intent.EXTRA_STREAM, Uri::class.java
                )
                uris.orEmpty().filterNotNull().forEach { collected.add(it) }
            }
            Intent.ACTION_SEND -> {
                val uri: Uri? = IntentCompat.getParcelableExtra(
                    intent, Intent.EXTRA_STREAM, Uri::class.java
                )
                if (uri != null) collected.add(uri)
            }
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { collected.add(it) }
            }
        }
        return collected.toList()
    }

    companion object {
        private const val SOURCE_CHANNEL_TAG: String = "SHARE_SHEET"
        private const val FALLBACK_DISPLAY_NAME: String = "shared_file"
        private const val RESULT_AUTO_FINISH_DELAY_MS: Long = 380L
        private const val FAILURE_AUTO_FINISH_DELAY_MS: Long = 2_800L
        private const val EMPTY_AUTO_FINISH_DELAY_MS: Long = 600L
    }
}

private sealed interface InboxUiState {
    data object Working : InboxUiState
    data object Empty : InboxUiState
    data class Finished(
        val successCount: Int,
        val failureCount: Int,
        val insufficientSpace: Boolean,
        val fileIds: List<String> = emptyList(),
        val firstName: String? = null,
        val firstExt: String? = null,
        val availableCategories: List<String> = emptyList(),
        val suggestedPath: String? = null
    ) : InboxUiState
}

@Composable
private fun ShareInboxDialog(
    state: InboxUiState,
    onDismiss: () -> Unit,
    onAssignExisting: (String) -> Unit,
    onCreateAndAssign: (String, String) -> Unit,
    onSkip: () -> Unit
) {
    var newPath by remember { mutableStateOf("") }
    var newHint by remember { mutableStateOf("") }
    val showChooser = state is InboxUiState.Finished &&
        state.successCount > 0 &&
        state.fileIds.isNotEmpty()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = true, dismissOnClickOutside = false)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(InSituSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
            ) {
                Text(
                    text = if (showChooser) "收录到自定义文件夹" else stringResource(R.string.share_inbox_title),
                    style = MaterialTheme.typography.titleLarge
                )
                when (state) {
                    InboxUiState.Working -> {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                        Text(
                            text = stringResource(R.string.share_inbox_working),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    InboxUiState.Empty -> {
                        Text(
                            text = stringResource(R.string.share_inbox_empty),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    is InboxUiState.Finished -> {
                        val summary = when {
                            state.successCount > 0 && state.failureCount == 0 ->
                                stringResource(R.string.share_inbox_result_success, state.successCount)
                            state.successCount > 0 ->
                                stringResource(R.string.share_inbox_result_partial, state.successCount, state.failureCount)
                            state.insufficientSpace -> stringResource(R.string.share_inbox_insufficient_space)
                            else -> stringResource(R.string.share_inbox_result_failed)
                        }
                        Text(text = summary, style = MaterialTheme.typography.bodyMedium)
                        if (showChooser) {
                            if (state.availableCategories.isNotEmpty()) {
                                Text(
                                    text = "选择已有文件夹，点击即可收录",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 200.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                                ) {
                                    state.availableCategories.forEach { path ->
                                        val recommended = path == state.suggestedPath
                                        Surface(
                                            shape = InSituShapes.tile,
                                            color = if (recommended) {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainerLow
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(InSituShapes.tile)
                                                .clickable { onAssignExisting(path) }
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(
                                                    horizontal = InSituSpacing.md,
                                                    vertical = InSituSpacing.sm
                                                ),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                                            ) {
                                                Text(
                                                    text = path,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                if (recommended) {
                                                    Text(
                                                        text = "推荐",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        fontWeight = FontWeight.SemiBold
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Text(
                                text = "新建文件夹并收录",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            OutlinedTextField(
                                value = newPath,
                                onValueChange = { newPath = it },
                                singleLine = true,
                                label = { Text("文件夹路径") },
                                placeholder = { Text("路径，如 学习/资料") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = newHint,
                                onValueChange = { newHint = it },
                                singleLine = true,
                                label = { Text("记忆备注（可选）") },
                                placeholder = { Text("如：课程名或用途") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = { onCreateAndAssign(newPath.trim(), newHint.trim()) },
                                enabled = newPath.isNotBlank(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "新建文件夹并收录")
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.share_inbox_policy_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (showChooser) {
                    TextButton(
                        onClick = onSkip,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    ) {
                        Text(text = "仅入库不归类")
                    }
                } else {
                    Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                        Text(text = stringResource(R.string.share_inbox_close))
                    }
                }
            }
        }
    }
}
