package me.insitu.files.core.data.repo

import androidx.room.PooledConnection
import androidx.room.Transactor
import androidx.room.TransactionScope
import androidx.room.useWriterConnection
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.insitu.files.core.data.db.FtsIndexStore
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.ActiveFileLockEntity
import me.insitu.files.core.data.db.entities.AnnotationEntity
import me.insitu.files.core.data.db.entities.ArchiveEntryEntity
import me.insitu.files.core.data.db.entities.ContentBlobEntity
import me.insitu.files.core.data.db.entities.ContentSegmentEntity
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.FileMetadataExtEntity
import me.insitu.files.core.data.db.entities.VirtualClassificationEntity
import me.insitu.files.core.domain.model.ActionId
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.CollapsedFileGroup
import me.insitu.files.core.domain.model.FileCopyItem
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileIndexBundle
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.MetadataExtData
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.repo.IndexRepository

/** 领域模型 → Room 实体映射（不污染 :core-domain 的纯 JVM 模型）。 */

internal fun FileIndexBundle.fileEntity(now: Long, existing: FileEntity? = null): FileEntity {
    val record = file
    val resolvedTagsJson = updatedUserTags?.let { JsonArrays.encode(it) }
        ?: existing?.userTagsJson
        ?: "[]"
    return FileEntity(
        fileId = fileId,
        physicalPath = record.physicalPath,
        displayName = record.displayName,
        extension = record.extension,
        mimeType = existing?.mimeType,
        magicType = record.magicType,
        extensionMismatch = classification.auxTags.contains("扩展名异常"),
        contentUri = record.contentUri,
        volumeId = record.volumeId,
        inode = record.inode,
        sizeBytes = record.sizeBytes,
        mtimeMs = record.mtimeMs,
        quickXxhash64 = record.quickXxhash64,
        contentHash = record.contentHash,
        sha256 = existing?.sha256,
        simhash64 = existing?.simhash64,
        state = record.state,
        contentVersion = CollapseLogic.nextContentVersion(
            existingContentHash = existing?.contentHash,
            incomingContentHash = record.contentHash,
            existingVersion = existing?.contentVersion ?: 1L,
            incomingVersion = record.contentVersion
        ),
        sourceId = record.sourceId,
        channel = record.channel.name,
        sourceTag = record.sourceTag,
        isInboxCopy = record.isInboxCopy,
        sensitiveFlag = (existing?.sensitiveFlag ?: false) || record.sensitiveFlag,
        protectedFlag = classification.protectedFlag,
        protectReason = classification.protectReason,
        isFavorite = existing?.isFavorite ?: record.isFavorite,
        userTagsJson = resolvedTagsJson,
        parseStatus = record.parseStatus.name,
        stabilityPendingSinceMs = existing?.stabilityPendingSinceMs,
        stabilityObservedMtimeMs = existing?.stabilityObservedMtimeMs,
        parseErrorCode = if (record.parseStatus == ParseStatus.OK) null else existing?.parseErrorCode,
        parseRetryCount = existing?.parseRetryCount ?: 0,
        missingSinceMs = if (record.state == "active" || record.state == "moved") null else existing?.missingSinceMs,
        lastOpenedAtMs = existing?.lastOpenedAtMs,
        firstSeenAtMs = existing?.firstSeenAtMs ?: now,
        lastSeenAtMs = now
    )
}

internal fun FileIndexBundle.classificationEntity(now: Long): VirtualClassificationEntity {
    val result = classification
    return VirtualClassificationEntity(
        fileId = fileId,
        primaryCategory = result.primaryCategory.wire,
        subCategory = result.subCategory,
        auxTagsJson = JsonArrays.encode(result.auxTags),
        resourceType = result.resourceType.wire,
        hostAppDesc = result.hostAppDesc,
        recognitionSource = result.recognitionSource,
        confidence = result.confidence.coerceIn(0.0, 1.0),
        matchedRulesJson = JsonArrays.encode(result.matchedRuleIds),
        evidenceJson = JsonArrays.encode(result.evidence),
        manualOverride = result.manualOverride,
        protectionUnlockedByUser = result.protectionUnlockedByUser,
        updatedAtMs = now
    )
}

internal fun FileIndexBundle.metadataExtEntity(): FileMetadataExtEntity? {
    val ext = metadataExt ?: return null
    return FileMetadataExtEntity(
        fileId = fileId,
        apkPackage = ext.apkPackage,
        apkVersionName = ext.apkVersionName,
        apkVersionCode = ext.apkVersionCode,
        apkMinSdk = ext.apkMinSdk,
        apkTargetSdk = ext.apkTargetSdk,
        apkLabel = ext.apkLabel,
        apkFormatKind = ext.apkFormatKind,
        apkInstallState = ext.apkInstallState,
        archiveEntryCount = ext.archiveEntryCount,
        archiveUncompressedBytes = ext.archiveUncompressedBytes,
        archiveFeaturesJson = JsonArrays.encode(ext.archiveFeatures),
        exifJson = ext.exifJson,
        mediaDurationMs = ext.mediaDurationMs,
        mediaWidth = ext.mediaWidth,
        mediaHeight = ext.mediaHeight,
        torrentMetaJson = ext.torrentMetaJson,
        torrentInfoHash = ext.torrentInfoHash,
        torrentTotalBytes = ext.torrentTotalBytes,
        torrentFileCount = ext.torrentFileCount
    )
}

internal fun FileIndexBundle.contentBlobEntity(now: Long): ContentBlobEntity? {
    val blob = contentBlob ?: return null
    return ContentBlobEntity(
        contentHash = blob.contentHash,
        normalizedText = blob.normalizedText,
        ocrText = blob.ocrText,
        normalizedSha256 = null,
        charCount = blob.normalizedText.length + blob.ocrText.length,
        truncated = blob.truncated,
        needsOcr = blob.needsOcr,
        parseState = blob.parseState.name,
        parserVersion = blob.parserVersion,
        updatedAtMs = now
    )
}

internal fun FileIndexBundle.segmentEntities(contentHash: String): List<ContentSegmentEntity> {
    return contentSegments.map { segment ->
        val kind = segment.kind.uppercase().let {
            if (it == "TEXT" || it == "OCR" || it == "TRANSCRIPT") it else "TEXT"
        }
        ContentSegmentEntity(
            segmentId = sha256Hex("$contentHash:$kind:${segment.seq}"),
            contentHash = contentHash,
            originFileId = fileId,
            seq = segment.seq.coerceAtLeast(0),
            pageNo = segment.pageNo,
            timestampMs = segment.timestampMs,
            kind = kind,
            normalizedText = segment.normalizedText
        )
    }
}

internal fun FileIndexBundle.archiveEntryEntities(): List<ArchiveEntryEntity> {
    return archiveEntries.map { entry ->
        val kind = entry.entryKind.ifBlank { "ZIP_ENTRY" }
        val path = entry.innerPath
        ArchiveEntryEntity(
            entryId = sha256Hex("$fileId|$kind|$path"),
            fileId = fileId,
            entryKind = kind,
            innerPath = path,
            innerName = entry.innerName.ifBlank { path.substringAfterLast('/').ifBlank { path } },
            uncompressedSize = entry.uncompressedSize.coerceAtLeast(0L),
            compressedSize = entry.compressedSize.coerceAtLeast(0L),
            crc32 = entry.crc32,
            isDir = entry.isDir,
            featureHit = entry.featureHit
        )
    }
}

internal fun FileIndexBundle.newAnnotationEntity(
    now: Long,
    contentHash: String?,
    contentVersion: Long
): AnnotationEntity? {
    val draft = newAnnotation ?: return null
    return AnnotationEntity(
        annotationId = draft.annotationId,
        fileId = fileId,
        contentHash = contentHash,
        contentVersion = contentVersion,
        role = draft.role.wire,
        alias = draft.alias,
        remark = draft.remark,
        tagsJson = JsonArrays.encode(draft.tags),
        importance = draft.importance,
        cleanScore = draft.cleanScore,
        contentSha256 = null,
        model = draft.model,
        promptVersion = draft.promptVersion,
        schemaVersion = draft.schemaVersion,
        isManual = draft.isManual,
        isCurrent = true,
        createdAtMs = now
    )
}

internal fun FileEntity.toRecord(): FileRecord {
    return FileRecord(
        fileId = fileId,
        physicalPath = physicalPath,
        contentUri = contentUri,
        displayName = displayName,
        extension = extension,
        magicType = magicType,
        sizeBytes = sizeBytes,
        mtimeMs = mtimeMs,
        volumeId = volumeId,
        inode = inode,
        quickXxhash64 = quickXxhash64,
        contentHash = contentHash,
        state = state,
        contentVersion = contentVersion,
        channel = ChannelType.entries.firstOrNull { it.name.equals(channel, ignoreCase = true) } ?: ChannelType.L1,
        sourceId = sourceId,
        sourceTag = sourceTag,
        isInboxCopy = isInboxCopy,
        sensitiveFlag = sensitiveFlag,
        protectedFlag = protectedFlag,
        isFavorite = isFavorite,
        parseStatus = ParseStatus.entries.firstOrNull { it.name == parseStatus } ?: ParseStatus.PENDING
    )
}

internal fun FileMetadataExtEntity.toDomain(): MetadataExtData {
    return MetadataExtData(
        apkPackage = apkPackage,
        apkVersionName = apkVersionName,
        apkVersionCode = apkVersionCode,
        apkMinSdk = apkMinSdk,
        apkTargetSdk = apkTargetSdk,
        apkLabel = apkLabel,
        apkFormatKind = apkFormatKind,
        apkInstallState = apkInstallState,
        archiveEntryCount = archiveEntryCount,
        archiveUncompressedBytes = archiveUncompressedBytes,
        archiveFeatures = JsonArrays.parse(archiveFeaturesJson),
        exifJson = exifJson,
        mediaDurationMs = mediaDurationMs,
        mediaWidth = mediaWidth,
        mediaHeight = mediaHeight,
        torrentInfoHash = torrentInfoHash,
        torrentTotalBytes = torrentTotalBytes,
        torrentFileCount = torrentFileCount,
        torrentMetaJson = torrentMetaJson
    )
}

internal fun ArchiveEntryEntity.toDomain(): ArchiveEntryData {
    return ArchiveEntryData(
        entryKind = entryKind,
        innerPath = innerPath,
        innerName = innerName,
        uncompressedSize = uncompressedSize,
        compressedSize = compressedSize,
        crc32 = crc32,
        isDir = isDir,
        featureHit = featureHit
    )
}

private fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val builder = StringBuilder(digest.size * 2)
    for (byte in digest) {
        val value = byte.toInt() and 0xFF
        builder.append(HEX_CHARS[value ushr 4]).append(HEX_CHARS[value and 0x0F])
    }
    return builder.toString()
}

private const val HEX_CHARS = "0123456789abcdef"

/**
 * IndexRepository 唯一实现：所有写操作在同一个 Room 写连接事务（TransactionScope）内完成
 * 「主表 + 分类（SQL 层保护 manual_override）+ 元数据扩展 + 正文/片段 + 压缩包条目 + 标注 + files_fts」，
 * 任一环节失败整体回滚，根治 TD-3。
 */
class IndexStoreImpl(
    private val db: InSituDatabase,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : IndexRepository {

    private val writeMutex = Mutex()
    private val ftsStore = FtsIndexStore()

    /**
     * 写事务统一入口（已核验 Room 2.7 + BundledSQLiteDriver 安全性）：
     * - `useWriterConnection` 固定占用唯一写连接，`withTransaction(IMMEDIATE)` 把该连接放入协程上下文；
     * - 事务内 DAO suspend 方法经 `performSuspending -> useConnection` 复用当前写连接（不会二次借连接）；
     * - 原生 `usePrepared`（FtsIndexStore）直接复用同一 [PooledConnection]，与主表写入同事务提交/回滚；
     * - `writeMutex` 串行化所有写事务，避免并发写事务互相等待与死锁。
     */
    private suspend fun <R> inWriteTransaction(block: suspend TransactionScope<R>.() -> R): R =
        writeMutex.withLock {
            db.useWriterConnection { transactor ->
                transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
                    block()
                }
            }
        }

    override suspend fun upsertFileBundle(bundle: FileIndexBundle) {
        inWriteTransaction {
            upsertBundleInTx(bundle, clockMs())
        }
    }

    /**
     * 每 400 条一个写事务：主表、分类、元数据、压缩包条目、正文/片段、标注与 FTS 行在同一
     * SQLite IMMEDIATE 事务中一次提交，避免逐条 fsync 造成的 15x-30x 深扫描瓶颈。
     * 事务内一次性预载来源白名单与已有主表行，消除逐条 SELECT 与无效 UPDATE。
     */
    override suspend fun upsertFileBundlesBatch(bundles: List<FileIndexBundle>) {
        if (bundles.isEmpty()) return
        for (batch in bundles.chunked(BATCH_UPSERT_SIZE)) {
            inWriteTransaction {
                val now = clockMs()
                val validSourceIds = db.scanSourceDao().listAll().map { it.sourceId }.toHashSet()
                val batchIds = batch.map { it.fileId }.distinct()
                val existingById = HashMap<String, FileEntity>(batchIds.size)
                for (chunk in batchIds.chunked(BATCH_UPSERT_SIZE)) {
                    for (row in db.fileDao().listByIds(chunk)) {
                        existingById[row.fileId] = row
                    }
                }
                for (bundle in batch) {
                    upsertBundleInTx(bundle, now, existingById, validSourceIds)
                }
            }
        }
    }

    /** 分块读取已有主分类，供全量扫描跳过无变化的重复写。 */
    override suspend fun listPrimaryCategoriesByFileIds(fileIds: Collection<String>): Map<String, String> {
        if (fileIds.isEmpty()) return emptyMap()
        val result = HashMap<String, String>(fileIds.size)
        for (chunk in fileIds.distinct().chunked(BATCH_CATEGORY_LOOKUP_SIZE)) {
            for (row in db.classificationDao().listByFileIds(chunk)) {
                result[row.fileId] = row.primaryCategory
            }
        }
        return result
    }

    private suspend fun TransactionScope<*>.upsertBundleInTx(
        bundle: FileIndexBundle,
        now: Long,
        existingById: MutableMap<String, FileEntity>? = null,
        validSourceIds: Set<String>? = null
    ) {
        val existing = if (existingById != null) existingById[bundle.fileId] else db.fileDao().getById(bundle.fileId)
        var entity = bundle.fileEntity(now, existing)
        // 外键兜底：来源尚未落库时置空 source_id，绝不因扫描协调顺序导致整批索引事务失败
        if (entity.sourceId != null) {
            val sourceExists = if (validSourceIds != null) {
                entity.sourceId in validSourceIds
            } else {
                db.scanSourceDao().getById(entity.sourceId) != null
            }
            if (!sourceExists) entity = entity.copy(sourceId = null)
        }
        if (existing == null) {
            db.fileDao().insertFile(entity)
        } else {
            db.fileDao().updateFile(entity)
        }
        existingById?.set(bundle.fileId, entity)

        upsertClassificationInTx(bundle, now)
        if (bundle.metadataExt != null) {
            bundle.metadataExtEntity()?.let { db.metadataExtDao().upsert(it) }
        }

        bundle.contentBlobEntity(now)?.let { blob ->
            db.contentBlobDao().upsert(blob)
            db.contentSegmentDao().deleteByContentHash(blob.contentHash)
            val segments = bundle.segmentEntities(blob.contentHash)
            if (segments.isNotEmpty()) {
                db.contentSegmentDao().insertAll(segments)
            }
        }

        if (bundle.replaceArchiveEntries && bundle.archiveEntries.isNotEmpty()) {
            db.archiveEntryDao().deleteByFileId(bundle.fileId)
            db.archiveEntryDao().insertAll(bundle.archiveEntryEntities())
        }

        bundle.newAnnotationEntity(now, entity.contentHash, entity.contentVersion)?.let { annotation ->
            db.annotationDao().markNonCurrent(fileId = bundle.fileId, isManual = 0)
            db.annotationDao().insert(annotation)
        }

        bundle.updatedUserTags?.let { tags ->
            db.fileDao().updateUserTags(bundle.fileId, JsonArrays.encode(tags))
        }

        syncFtsRowInTx(bundle.fileId)
    }

    /**
     * SQL 层双重防覆盖：INSERT ... ON CONFLICT(file_id) DO UPDATE 的 CASE 保护
     * `virtual_classifications.manual_override = 1 AND excluded.manual_override = 0` 时保留手工分类。
     * 辅助标签并集在 Kotlin 层先合并为合法 JSON 数组再绑定。
     */
    private suspend fun PooledConnection.upsertClassificationInTx(bundle: FileIndexBundle, now: Long) {
        val incoming = bundle.classificationEntity(now)
        val existing = db.classificationDao().getByFileId(bundle.fileId)
        val mergedAuxJson = if (existing == null) {
            incoming.auxTagsJson
        } else {
            JsonArrays.merge(existing.auxTagsJson, incoming.auxTagsJson)
        }
        val effective = incoming.copy(auxTagsJson = mergedAuxJson)
        usePrepared(UPSERT_CLASSIFICATION_SQL) { statement ->
            statement.bindText(1, effective.fileId)
            statement.bindText(2, effective.primaryCategory)
            bindNullableText(statement, 3, effective.subCategory)
            statement.bindText(4, effective.auxTagsJson)
            statement.bindText(5, effective.resourceType)
            bindNullableText(statement, 6, effective.hostAppDesc)
            statement.bindText(7, effective.recognitionSource)
            statement.bindDouble(8, effective.confidence)
            statement.bindText(9, effective.matchedRulesJson)
            statement.bindText(10, effective.evidenceJson)
            statement.bindLong(11, if (effective.manualOverride) 1L else 0L)
            statement.bindLong(12, if (effective.protectionUnlockedByUser) 1L else 0L)
            statement.bindLong(13, effective.updatedAtMs)
            statement.step()
        }
    }

    /** 单点同步 FTS：先删后插；仅 active/moved 且非 PENDING_STABILITY 进入 files_fts。 */
    private suspend fun PooledConnection.syncFtsRowInTx(fileId: String) {
        ftsStore.deleteByFileId(this, fileId)
        val row = db.ftsDao().loadFtsSourceRow(fileId) ?: return
        if (!CollapseLogic.isFtsVisible(row.fileState, row.parseStatus)) return
        val tokens = FtsRowBuilder.build(row)
        ftsStore.insertRow(this, tokens)
    }

    override suspend fun setFileStateWithFts(fileId: FileId, targetState: String) {
        inWriteTransaction {
            val now = clockMs()
            when (targetState) {
                "active", "moved" -> {
                    db.fileDao().markActive(fileId, targetState, now)
                    syncFtsRowInTx(fileId)
                }
                "missing" -> {
                    db.fileDao().markMissing(fileId, now)
                    ftsStore.deleteByFileId(this, fileId)
                }
                else -> {
                    db.fileDao().updateState(fileId, targetState)
                    ftsStore.deleteByFileId(this, fileId)
                }
            }
        }
    }

    override suspend fun getFile(fileId: FileId): FileRecord? =
        db.fileDao().getById(fileId)?.toRecord()

    override suspend fun findActiveByPath(path: String): FileRecord? =
        db.fileDao().findActiveByPath(path)?.toRecord()

    override suspend fun findRelocateCandidates(sizeBytes: Long, limit: Int): List<FileRecord> =
        db.fileDao().findRelocateCandidates(sizeBytes, limit.coerceAtLeast(0)).map { it.toRecord() }

    override suspend fun applyRelocateInTx(
        fileId: FileId,
        newPath: String,
        newContentUri: String?,
        nowMs: Long
    ): Boolean = inWriteTransaction {
        val occupant = db.fileDao().findByPath(newPath)
        if (occupant != null && occupant.fileId != fileId) {
            false
        } else {
            val displayName = displayNameOfPath(newPath)
            val updated = db.fileDao().applyRelocate(fileId, newPath, newContentUri, displayName, nowMs)
            if (updated > 0) {
                syncFtsRowInTx(fileId)
                true
            } else {
                false
            }
        }
    }

    override suspend fun markMissingInTx(fileId: FileId, nowMs: Long) {
        inWriteTransaction {
            db.fileDao().markMissing(fileId, nowMs)
            ftsStore.deleteByFileId(this, fileId)
        }
    }

    override suspend fun markMovedPairInTx(
        oldFileId: FileId,
        newEntryFileIdToDiscard: FileId?,
        newPath: String,
        nowMs: Long
    ): Boolean = inWriteTransaction {
        val occupant = db.fileDao().findByPath(newPath)
        val discardId = newEntryFileIdToDiscard?.takeIf { it != oldFileId }
        if (occupant != null && occupant.fileId != oldFileId && occupant.fileId != discardId) {
            return@inWriteTransaction false
        }
        if (discardId != null) {
            // 删除新发现的重复条目；trg_files_fts_ad 与显式删除双保险清理其 FTS 行
            db.fileDao().deleteById(discardId)
            ftsStore.deleteByFileId(this, discardId)
        }
        val displayName = displayNameOfPath(newPath)
        val updated = db.fileDao().markMovedPath(oldFileId, newPath, displayName, nowMs)
        if (updated > 0) {
            syncFtsRowInTx(oldFileId)
            true
        } else {
            false
        }
    }

    override suspend fun listCollapsedByCategory(
        category: PrimaryCategory?,
        sourceTag: String?,
        subCategory: String?,
        limit: Int,
        offset: Int
    ): List<CollapsedFileGroup> {
        val categoryWire = category?.wire
        return db.useWriterConnection { transactor ->
            transactor.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) {
                usePrepared(COLLAPSED_BY_CATEGORY_SQL) { statement ->
                bindNullableText(statement, 1, categoryWire)
                bindNullableText(statement, 2, categoryWire)
                bindNullableText(statement, 3, sourceTag)
                bindNullableText(statement, 4, sourceTag)
                bindNullableText(statement, 5, subCategory)
                bindNullableText(statement, 6, subCategory)
                statement.bindLong(7, limit.coerceAtLeast(0).toLong())
                statement.bindLong(8, offset.coerceAtLeast(0).toLong())
                val rows = ArrayList<CollapsedFileGroup>()
                while (statement.step()) {
                    rows.add(
                        CollapsedFileGroup(
                            representativeFileId = statement.getText(0).orEmpty(),
                            contentHash = statement.getText(1),
                            groupKey = statement.getText(2).orEmpty(),
                            primaryCategory = statement.getText(3).orEmpty(),
                            subCategory = statement.getText(4),
                            displayName = statement.getText(5).orEmpty(),
                            representativePath = statement.getText(6).orEmpty(),
                            sizeBytes = statement.getLong(7),
                            copyCount = statement.getInt(8),
                            wastedBytes = statement.getLong(9),
                            mtimeMs = statement.getLong(10),
                            sourceTag = statement.getText(11).orEmpty(),
                            protectedFlag = statement.getInt(12) != 0,
                            sensitiveFlag = statement.getInt(13) != 0,
                            isFavorite = statement.getInt(14) != 0
                        )
                    )
                }
                rows
                }
            }
        }
    }

    override suspend fun listCopies(contentHash: String?, anchorFileId: FileId?): List<FileCopyItem> {
        val anchor = if (anchorFileId != null) db.fileDao().getById(anchorFileId) else null
        val targetHash = contentHash?.takeIf { it.isNotBlank() }
            ?: anchor?.contentHash?.takeIf { it.isNotBlank() }
        if (targetHash == null) {
            val single = anchor ?: return emptyList()
            return listOf(
                FileCopyItem(
                    fileId = single.fileId,
                    physicalPath = single.physicalPath,
                    sizeBytes = single.sizeBytes,
                    mtimeMs = single.mtimeMs,
                    sourceTag = single.sourceTag,
                    isFavorite = single.isFavorite,
                    protectedFlag = single.protectedFlag,
                    canSelectForDedup = false,
                    protectReason = "无内容哈希，无法确认多副本"
                )
            )
        }
        val now = clockMs()
        return db.useWriterConnection { transactor ->
            transactor.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) {
                usePrepared(COPIES_SQL) { statement ->
                statement.bindText(1, targetHash)
                val raw = ArrayList<CopyRow>()
                while (statement.step()) {
                    raw.add(
                        CopyRow(
                            fileId = statement.getText(0).orEmpty(),
                            physicalPath = statement.getText(1).orEmpty(),
                            sizeBytes = statement.getLong(2),
                            mtimeMs = statement.getLong(3),
                            sourceTag = statement.getText(4).orEmpty(),
                            isFavorite = statement.getInt(5) != 0,
                            protectedFlag = statement.getInt(6) != 0,
                            sensitiveFlag = statement.getInt(7) != 0,
                            hasActiveLock = statement.getInt(8) != 0
                        )
                    )
                }
                val multiple = raw.size > 1
                raw.map { copy ->
                    val canSelect = multiple && CollapseLogic.canSelectForDedup(
                        isFavorite = copy.isFavorite,
                        protectedFlag = copy.protectedFlag,
                        sensitiveFlag = copy.sensitiveFlag,
                        mtimeMs = copy.mtimeMs,
                        nowMs = now,
                        hasActiveLock = copy.hasActiveLock
                    )
                    val protectReason = if (!multiple) {
                        "唯一副本，无重复可清理"
                    } else {
                        CollapseLogic.dedupProtectReason(
                            isFavorite = copy.isFavorite,
                            protectedFlag = copy.protectedFlag,
                            sensitiveFlag = copy.sensitiveFlag,
                            mtimeMs = copy.mtimeMs,
                            nowMs = now,
                            hasActiveLock = copy.hasActiveLock
                        )
                    }
                    FileCopyItem(
                        fileId = copy.fileId,
                        physicalPath = copy.physicalPath,
                        sizeBytes = copy.sizeBytes,
                        mtimeMs = copy.mtimeMs,
                        sourceTag = copy.sourceTag,
                        isFavorite = copy.isFavorite,
                        protectedFlag = copy.protectedFlag,
                        canSelectForDedup = canSelect,
                        protectReason = protectReason
                    )
                }
                }
            }
        }
    }

    override suspend fun getMetadataExt(fileId: FileId): MetadataExtData? =
        db.metadataExtDao().getByFileId(fileId)?.toDomain()

    override suspend fun listArchiveEntries(fileId: FileId, limit: Int, offset: Int): List<ArchiveEntryData> =
        db.archiveEntryDao()
            .listByFile(fileId, limit.coerceAtLeast(0), offset.coerceAtLeast(0))
            .map { it.toDomain() }

    override suspend fun countInRecycleBin(): Int = db.recycleBinDao().countInBin()

    override suspend fun acquireFileLocks(actionId: ActionId, fileIds: List<FileId>): List<FileId> {
        if (fileIds.isEmpty()) return emptyList()
        return inWriteTransaction {
            val distinct = fileIds.distinct()
            if (db.pendingActionDao().getById(actionId) == null) {
                return@inWriteTransaction emptyList()
            }
            val existingFileIds = db.fileDao().listByIds(distinct).map { it.fileId }.toSet()
            val existingLocks = db.activeFileLockDao().listByFileIds(distinct).associateBy { it.fileId }
            val now = clockMs()
            val acquired = ArrayList<FileId>()
            for (fileId in distinct) {
                if (fileId !in existingFileIds) continue
                val lock = existingLocks[fileId]
                if (lock == null) {
                    val rowId = db.activeFileLockDao().insertIgnore(
                        ActiveFileLockEntity(fileId = fileId, actionId = actionId, lockedAtMs = now)
                    )
                    if (rowId != -1L) acquired.add(fileId)
                } else if (lock.actionId == actionId) {
                    acquired.add(fileId)
                }
            }
            acquired
        }
    }

    override suspend fun releaseFileLocks(actionId: ActionId) {
        inWriteTransaction {
            db.activeFileLockDao().deleteByActionId(actionId)
        }
    }

    private data class CopyRow(
        val fileId: String,
        val physicalPath: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val sourceTag: String,
        val isFavorite: Boolean,
        val protectedFlag: Boolean,
        val sensitiveFlag: Boolean,
        val hasActiveLock: Boolean
    )

    companion object {
        private const val BATCH_UPSERT_SIZE = 400
        private const val BATCH_CATEGORY_LOOKUP_SIZE = 500

        internal const val UPSERT_CLASSIFICATION_SQL: String =
            "INSERT INTO virtual_classifications (" +
                "file_id, primary_category, sub_category, aux_tags_json, resource_type, " +
                "host_app_desc, recognition_source, confidence, matched_rules_json, " +
                "evidence_json, manual_override, protection_unlocked_by_user, updated_at_ms" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(file_id) DO UPDATE SET " +
                "primary_category = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.primary_category ELSE excluded.primary_category END, " +
                "sub_category = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.sub_category ELSE excluded.sub_category END, " +
                "aux_tags_json = excluded.aux_tags_json, " +
                "resource_type = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.resource_type ELSE excluded.resource_type END, " +
                "host_app_desc = COALESCE(excluded.host_app_desc, virtual_classifications.host_app_desc), " +
                "recognition_source = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.recognition_source ELSE excluded.recognition_source END, " +
                "confidence = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.confidence ELSE excluded.confidence END, " +
                "matched_rules_json = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.matched_rules_json ELSE excluded.matched_rules_json END, " +
                "evidence_json = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.evidence_json ELSE excluded.evidence_json END, " +
                "manual_override = MAX(virtual_classifications.manual_override, excluded.manual_override), " +
                "protection_unlocked_by_user = CASE WHEN virtual_classifications.manual_override = 1 AND excluded.manual_override = 0 THEN virtual_classifications.protection_unlocked_by_user ELSE excluded.protection_unlocked_by_user END, " +
                "updated_at_ms = excluded.updated_at_ms"

        internal val COLLAPSED_BY_CATEGORY_SQL: String = """
            WITH visible AS (
                SELECT f.file_id, f.content_hash, f.physical_path, f.display_name, f.size_bytes, f.mtime_ms,
                       f.source_tag, f.is_favorite, f.is_inbox_copy, f.protected_flag, f.sensitive_flag,
                       vc.primary_category, vc.sub_category, vc.manual_override,
                       CASE WHEN f.content_hash IS NULL OR f.content_hash = ''
                            THEN 'id:' || f.file_id ELSE 'hash:' || f.content_hash END AS group_key
                FROM files f
                JOIN virtual_classifications vc ON vc.file_id = f.file_id
                WHERE f.state IN ('active', 'moved')
                  AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN')
            ),
            counts AS (
                SELECT CASE WHEN f.content_hash IS NULL OR f.content_hash = ''
                            THEN 'id:' || f.file_id ELSE 'hash:' || f.content_hash END AS group_key,
                       COUNT(*) AS copy_count
                FROM files f
                WHERE f.state IN ('active', 'moved')
                  AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN')
                GROUP BY CASE WHEN f.content_hash IS NULL OR f.content_hash = ''
                              THEN 'id:' || f.file_id ELSE 'hash:' || f.content_hash END
            ),
            ranked AS (
                SELECT v.*, c.copy_count,
                       ROW_NUMBER() OVER (
                           PARTITION BY v.group_key
                           ORDER BY v.is_favorite DESC, v.manual_override DESC, v.is_inbox_copy DESC,
                                    v.mtime_ms DESC, v.file_id ASC
                       ) AS rn
                FROM visible v
                JOIN counts c ON c.group_key = v.group_key
                WHERE (? IS NULL OR v.primary_category = ?)
                  AND (? IS NULL OR v.source_tag = ?)
                  AND (? IS NULL OR v.sub_category = ?)
            )
            SELECT file_id, content_hash, group_key, primary_category, sub_category, display_name,
                   physical_path, size_bytes, copy_count,
                   (copy_count - 1) * size_bytes AS wasted_bytes,
                   mtime_ms, source_tag, protected_flag, sensitive_flag, is_favorite
            FROM ranked
            WHERE rn = 1
            ORDER BY mtime_ms DESC, group_key ASC
            LIMIT ? OFFSET ?
        """.trimIndent()

        internal const val COPIES_SQL: String =
            "SELECT f.file_id, f.physical_path, f.size_bytes, f.mtime_ms, f.source_tag, f.is_favorite, " +
                "f.protected_flag, f.sensitive_flag, " +
                "EXISTS (SELECT 1 FROM active_file_locks l WHERE l.file_id = f.file_id) AS has_lock " +
                "FROM files f WHERE f.content_hash = ? AND f.state IN ('active', 'moved') " +
                "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
                "ORDER BY f.is_favorite DESC, f.mtime_ms DESC, f.file_id ASC"

        private fun displayNameOfPath(path: String): String =
            path.trimEnd('/').substringAfterLast('/').ifBlank { path }
    }
}

private fun bindNullableText(statement: androidx.sqlite.SQLiteStatement, index: Int, value: String?) {
    if (value == null) {
        statement.bindNull(index)
    } else {
        statement.bindText(index, value)
    }
}
