package me.insitu.files.core.ui.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.insitu.files.core.ui.InSituRadius
import me.insitu.files.core.ui.InSituSemanticColors
import me.insitu.files.core.ui.InSituShapes
import me.insitu.files.core.ui.InSituSpacing
import me.insitu.files.core.ui.InSituTheme
import me.insitu.files.core.ui.R

private class MutableArchiveNode(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val featureHit: String?,
    val children: LinkedHashMap<String, MutableArchiveNode> = LinkedHashMap()
)

private data class ArchiveNode(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val featureHit: String?,
    val children: List<ArchiveNode>
)

private fun insertArchiveNode(
    map: MutableMap<String, MutableArchiveNode>,
    segments: List<String>,
    index: Int,
    parentPath: String,
    entry: ArchiveEntryUi
) {
    val segment = segments[index]
    val path = if (parentPath.isEmpty()) segment else "$parentPath/$segment"
    val isLeaf = index == segments.lastIndex
    val node = map[segment] ?: MutableArchiveNode(
        name = segment,
        path = path,
        isDir = !isLeaf || entry.isDir,
        sizeBytes = if (isLeaf) entry.uncompressedSize else 0L,
        featureHit = if (isLeaf) entry.featureHit else null
    ).also { map[segment] = it }
    if (!isLeaf) {
        insertArchiveNode(node.children, segments, index + 1, path, entry)
    }
}

private fun MutableArchiveNode.toImmutable(): ArchiveNode {
    val sortedChildren = children.values
        .sortedWith(compareByDescending<MutableArchiveNode> { it.isDir || it.children.isNotEmpty() }.thenBy { it.name.lowercase() })
        .map { it.toImmutable() }
    return ArchiveNode(
        name = name,
        path = path,
        isDir = isDir || sortedChildren.isNotEmpty(),
        sizeBytes = sizeBytes,
        featureHit = featureHit,
        children = sortedChildren
    )
}

private fun buildArchiveTree(entries: List<ArchiveEntryUi>): List<ArchiveNode> {
    val roots = LinkedHashMap<String, MutableArchiveNode>()
    entries.forEach { entry ->
        val normalized = entry.innerPath.replace('\\', '/').trim('/')
        if (normalized.isBlank()) return@forEach
        val segments = normalized.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return@forEach
        insertArchiveNode(roots, segments, 0, "", entry)
    }
    return roots.values
        .sortedWith(compareByDescending<MutableArchiveNode> { it.isDir || it.children.isNotEmpty() }.thenBy { it.name.lowercase() })
        .map { it.toImmutable() }
}

private fun flattenArchiveTree(
    nodes: List<ArchiveNode>,
    expanded: Set<String>,
    query: String
): List<Pair<ArchiveNode, Int>> {
    val result = mutableListOf<Pair<ArchiveNode, Int>>()
    val q = query.trim().lowercase()
    fun matches(node: ArchiveNode): Boolean =
        q.isEmpty() || node.name.lowercase().contains(q) || node.path.lowercase().contains(q)
    fun subtreeMatches(node: ArchiveNode): Boolean =
        matches(node) || node.children.any { subtreeMatches(it) }
    fun visit(list: List<ArchiveNode>, depth: Int) {
        for (node in list) {
            if (q.isNotEmpty()) {
                if (!subtreeMatches(node)) continue
                result.add(node to depth)
                if (node.isDir && node.children.isNotEmpty()) visit(node.children, depth + 1)
            } else {
                result.add(node to depth)
                if (node.isDir && node.path in expanded) visit(node.children, depth + 1)
            }
        }
    }
    visit(nodes, 0)
    return result
}

private fun highlightText(text: String, query: String, style: SpanStyle): AnnotatedString {
    val q = query.trim()
    if (q.isEmpty()) return AnnotatedString(text)
    val lowerText = text.lowercase()
    val lowerQuery = q.lowercase()
    val builder = AnnotatedString.Builder()
    var start = 0
    while (start < text.length) {
        val index = lowerText.indexOf(lowerQuery, start)
        if (index < 0) {
            builder.append(text.substring(start))
            break
        }
        if (index > start) builder.append(text.substring(start, index))
        val end = (index + q.length).coerceAtMost(text.length)
        builder.pushStyle(style)
        builder.append(text.substring(index, end))
        builder.pop()
        start = end
    }
    return builder.toAnnotatedString()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ArchivePreviewSheet(
    data: ArchivePreviewData,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onNextPreview: () -> Unit = {},
    onOpenExternalBt: (() -> Unit)? = null,
    onOpenModEvidence: (() -> Unit)? = null,
    onSaveEntry: (ArchiveEntryUi) -> Unit = {},
    onChooseTargetDir: (() -> Unit)? = null,
    onOpenWithOtherApp: (() -> Unit)? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors: InSituSemanticColors = InSituTheme.semanticColors
    val clipboardManager = LocalClipboardManager.current
    val view = LocalView.current

    var query by remember(data.archiveName) { mutableStateOf("") }
    var expandedDirs by remember(data.archiveName) { mutableStateOf(setOf<String>()) }
    var password by remember(data.archiveName) { mutableStateOf("") }
    var copied by remember(data.archiveName) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }

    val zipSlipRejected = data.isZipSlipRejected
    val rejectAnnounce = stringResource(R.string.insitu_ui_archive_zip_slip_announce)
    LaunchedEffect(data.archiveName, zipSlipRejected) {
        if (zipSlipRejected) view.announceForAccessibility(rejectAnnounce)
    }

    val tree = remember(data.entries) { buildArchiveTree(data.entries) }
    val visibleNodes = remember(tree, expandedDirs, query) { flattenArchiveTree(tree, expandedDirs, query) }
    val entryByPath = remember(data.entries) { data.entries.associateBy { it.innerPath.trim('/') } }
    val highlightStyle = SpanStyle(
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onPrimaryContainer,
        background = MaterialTheme.colorScheme.primaryContainer
    )

    val requiredFree = data.requiredFreeBytes
        ?: data.safetyReport?.requiredFreeBytes
        ?: (data.entries.filter { !it.isDir }.sumOf { it.uncompressedSize } * 11L / 10L)
    val availableFree = data.availableFreeBytes
    val spaceInsufficient = availableFree != null && availableFree < requiredFree
    val passwordRequired = data.encrypted && password.isBlank()
    val unsupportedFormat = data.unsupportedFormat == ArchiveFormatSupport.P1_RAR_7Z_OPEN_ONLY
    val nextEnabled = !zipSlipRejected && !spaceInsufficient && !passwordRequired && !unsupportedFormat

    val modHint = data.internalModHint || data.entries.any {
        it.featureHit in setOf("pack.mcmeta", "manifest.json", "modinfo", "fabric.mod.json")
    }
    val torrentMeta = data.torrentMeta
    val searchA11y = stringResource(R.string.insitu_ui_archive_search_a11y)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
        shape = RoundedCornerShape(topStart = InSituRadius.radiusSheet, topEnd = InSituRadius.radiusSheet),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = InSituSpacing.xl)
                .padding(bottom = InSituSpacing.xl),
            verticalArrangement = Arrangement.spacedBy(InSituSpacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                Icon(
                    imageVector = if (data.isTorrent) Icons.AutoMirrored.Filled.List else Icons.Default.Build,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(26.dp)
                )
                Text(
                    text = if (data.isTorrent) {
                        stringResource(R.string.insitu_ui_archive_torrent_title)
                    } else {
                        stringResource(R.string.insitu_ui_archive_title)
                    },
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
            ) {
                if (data.isTorrent) {
                    InsituBadge(
                        text = stringResource(R.string.insitu_ui_archive_badge_torrent),
                        icon = Icons.Default.Lock,
                        containerColor = colors.localOnly.container,
                        contentColor = colors.localOnly.onContainer
                    )
                } else {
                    InsituNeutralBadge(
                        text = stringResource(R.string.insitu_ui_archive_badge_no_extract),
                        icon = Icons.Default.Info
                    )
                }
                if (data.encrypted) {
                    InsituBadge(
                        text = stringResource(R.string.insitu_ui_archive_encrypted_badge),
                        icon = Icons.Default.Lock,
                        containerColor = colors.modProtection.container,
                        contentColor = colors.modProtection.onContainer
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.insitu_ui_file_real_path),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(data.physicalPath))
                            copied = true
                        },
                        modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Icon(
                            imageVector = if (copied) Icons.Default.Check else Icons.Default.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(InSituSpacing.xs))
                        Text(
                            text = if (copied) {
                                stringResource(R.string.insitu_ui_file_path_copied)
                            } else {
                                stringResource(R.string.insitu_ui_file_copy_path)
                            }
                        )
                    }
                }
                Surface(
                    shape = InSituShapes.chip,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    MonoPathText(
                        path = data.physicalPath,
                        modifier = Modifier.padding(InSituSpacing.sm)
                    )
                }
            }

            Text(
                text = if (data.isTorrent && torrentMeta != null) {
                    stringResource(
                        R.string.insitu_ui_archive_torrent_meta,
                        torrentMeta.name,
                        torrentMeta.fileCount,
                        formatFileSize(torrentMeta.totalBytes)
                    )
                } else {
                    stringResource(
                        R.string.insitu_ui_archive_meta,
                        formatFileSize(data.archiveSizeBytes),
                        data.entries.size
                    )
                },
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (data.isTorrent) {
                Surface(
                    shape = InSituShapes.card,
                    color = colors.localOnly.container,
                    contentColor = colors.localOnly.onContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = colors.localOnly.foreground,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.insitu_ui_archive_torrent_note),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.localOnly.onContainer
                        )
                    }
                }
            }

            if (zipSlipRejected) {
                val rejections = data.zipSlipRejections
                Surface(
                    shape = InSituShapes.card,
                    color = colors.irreversible.container,
                    contentColor = colors.irreversible.onContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = colors.irreversible.foreground,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(R.string.insitu_ui_archive_zip_slip_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.irreversible.onContainer
                            )
                        }
                        Text(
                            text = stringResource(R.string.insitu_ui_archive_zip_slip_reason, rejections.size),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.irreversible.onContainer
                        )
                        if (rejections.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.insitu_ui_archive_zip_slip_risks_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.irreversible.onContainer
                            )
                            rejections.take(20).forEach { rejection ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    MonoPathText(
                                        path = rejection.rawName,
                                        color = colors.irreversible.onContainer
                                    )
                                    Text(
                                        text = rejection.reason,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.irreversible.onContainer
                                    )
                                }
                            }
                            if (rejections.size > 20) {
                                Text(
                                    text = stringResource(R.string.insitu_ui_archive_zip_slip_more, rejections.size - 20),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.irreversible.onContainer
                                )
                            }
                        }
                    }
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_archive_zip_slip_back))
                }
                return@Column
            }

            if (!data.isTorrent && unsupportedFormat) {
                Surface(
                    shape = InSituShapes.card,
                    color = colors.modProtection.container,
                    contentColor = colors.modProtection.onContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.insitu_ui_archive_rar7z_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.modProtection.onContainer,
                        modifier = Modifier.padding(InSituSpacing.md)
                    )
                }
            }

            if (modHint && !data.isTorrent) {
                Surface(
                    shape = InSituShapes.card,
                    color = colors.modProtection.container,
                    contentColor = colors.modProtection.onContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(InSituSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                    ) {
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = colors.modProtection.foreground,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.insitu_ui_archive_mod_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.modProtection.onContainer
                            )
                        }
                        if (onOpenModEvidence != null) {
                            TextButton(
                                onClick = onOpenModEvidence,
                                modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                            ) {
                                Text(text = stringResource(R.string.insitu_ui_archive_view_evidence))
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = searchA11y },
                singleLine = true,
                placeholder = { Text(text = stringResource(R.string.insitu_ui_archive_search_placeholder)) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null
                    )
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { query = "" },
                            modifier = Modifier.size(InSituSpacing.minTouchTarget)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = stringResource(R.string.insitu_ui_archive_search_clear)
                            )
                        }
                    }
                } else {
                    null
                }
            )

            if (visibleNodes.isEmpty()) {
                Text(
                    text = stringResource(
                        if (data.entries.isEmpty()) R.string.insitu_ui_archive_empty else R.string.insitu_ui_archive_no_results
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    itemsIndexed(
                        items = visibleNodes,
                        key = { index, pair -> "$index-${pair.first.path}" }
                    ) { _, pair ->
                        val node = pair.first
                        val depth = pair.second
                        val expanded = node.path in expandedDirs
                        val expandLabel = stringResource(
                            if (expanded) R.string.insitu_ui_archive_collapse_dir_a11y else R.string.insitu_ui_archive_expand_dir_a11y,
                            node.name
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = (depth * 16).dp)
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                                .clip(InSituShapes.chip)
                                .clickable(
                                    enabled = node.isDir,
                                    role = Role.Button
                                ) {
                                    if (node.isDir) {
                                        expandedDirs = if (expanded) {
                                            expandedDirs - node.path
                                        } else {
                                            expandedDirs + node.path
                                        }
                                    }
                                }
                                .padding(horizontal = InSituSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                        ) {
                            if (node.isDir) {
                                Icon(
                                    imageVector = if (expanded || query.isNotBlank()) {
                                        Icons.Default.KeyboardArrowDown
                                    } else {
                                        Icons.Default.KeyboardArrowRight
                                    },
                                    contentDescription = expandLabel,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.List,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Text(
                                text = highlightText(node.name, query, highlightStyle),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            if (!node.isDir) {
                                if (node.featureHit != null) {
                                    InsituBadge(
                                        text = node.featureHit,
                                        icon = Icons.Default.Info,
                                        containerColor = colors.modProtection.container,
                                        contentColor = colors.modProtection.onContainer
                                    )
                                }
                                Text(
                                    text = formatFileSize(node.sizeBytes),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(
                                    onClick = {
                                        val entry = entryByPath[node.path] ?: ArchiveEntryUi(
                                            innerPath = node.path,
                                            innerName = node.name,
                                            uncompressedSize = node.sizeBytes
                                        )
                                        onSaveEntry(entry)
                                    },
                                    modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                                ) {
                                    Text(text = stringResource(R.string.insitu_ui_archive_save_entry))
                                }
                            } else {
                                Text(
                                    text = formatCount(node.children.size),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            if (data.isTorrent) {
                Text(
                    text = stringResource(R.string.insitu_ui_archive_torrent_no_move),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_ui_archive_close))
                    }
                    if (onOpenExternalBt != null) {
                        Button(
                            onClick = onOpenExternalBt,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_archive_torrent_open_bt))
                        }
                    }
                }
                return@Column
            }

            if (unsupportedFormat) {
                Text(
                    text = stringResource(R.string.insitu_ui_archive_unsupported_format_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                    ) {
                        Text(text = stringResource(R.string.insitu_ui_archive_cancel))
                    }
                    if (onOpenWithOtherApp != null) {
                        Button(
                            onClick = onOpenWithOtherApp,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_archive_open_other_app))
                        }
                    }
                }
                return@Column
            }

            Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                Text(
                    text = stringResource(R.string.insitu_ui_archive_target_dir),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(InSituSpacing.xs)
                ) {
                    Surface(
                        shape = InSituShapes.chip,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.weight(1f)
                    ) {
                        MonoPathText(
                            path = data.suggestedTargetDir ?: stringResource(
                                R.string.insitu_ui_archive_target_default_name,
                                data.archiveName
                            ),
                            modifier = Modifier.padding(InSituSpacing.sm)
                        )
                    }
                    if (onChooseTargetDir != null) {
                        TextButton(
                            onClick = onChooseTargetDir,
                            modifier = Modifier.defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                        ) {
                            Text(text = stringResource(R.string.insitu_ui_archive_target_choose))
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.insitu_ui_archive_target_protected_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (data.encrypted) {
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(text = stringResource(R.string.insitu_ui_archive_password_label)) },
                    visualTransformation = PasswordVisualTransformation()
                )
                Text(
                    text = stringResource(R.string.insitu_ui_archive_password_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (data.passwordError) {
                    Text(
                        text = stringResource(R.string.insitu_ui_archive_password_error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.irreversible.foreground
                    )
                }
                if (data.unsupportedEncryptionNote != null) {
                    Text(
                        text = stringResource(R.string.insitu_ui_archive_unsupported_encryption),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.modProtection.foreground
                    )
                }
            }

            if (availableFree != null) {
                val ratio = if (requiredFree <= 0L) 1f else {
                    (requiredFree.toFloat() / availableFree.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                }
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(
                            R.string.insitu_ui_archive_space_label,
                            formatFileSize(availableFree),
                            formatFileSize(requiredFree)
                        ),
                        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (spaceInsufficient) {
                        Text(
                            text = stringResource(R.string.insitu_ui_archive_space_insufficient),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.irreversible.foreground
                        )
                    }
                }
            }

            if (data.conflictMappings.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(InSituSpacing.xs)) {
                    Text(
                        text = stringResource(R.string.insitu_ui_archive_conflict_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    data.conflictMappings.forEach { mapping ->
                        Text(
                            text = stringResource(
                                R.string.insitu_ui_archive_conflict_row,
                                mapping.originalName,
                                mapping.renamedName
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            if (passwordRequired) {
                Text(
                    text = stringResource(R.string.insitu_ui_archive_password_required),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.irreversible.foreground
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(InSituSpacing.sm)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_archive_cancel))
                }
                Button(
                    onClick = onNextPreview,
                    enabled = nextEnabled,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = InSituSpacing.minTouchTarget)
                ) {
                    Text(text = stringResource(R.string.insitu_ui_archive_next))
                }
            }
        }
    }
}
