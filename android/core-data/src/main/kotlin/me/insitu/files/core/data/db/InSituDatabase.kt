package me.insitu.files.core.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.PooledConnection
import androidx.room.Transactor
import androidx.room.migration.Migration
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import java.io.File
import me.insitu.files.core.data.diag.InSituDiagLog
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.execSQL
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import me.insitu.files.core.data.db.dao.ActionLogDao
import me.insitu.files.core.data.db.dao.ActiveFileLockDao
import me.insitu.files.core.data.db.dao.AiCacheDao
import me.insitu.files.core.data.db.dao.AnnotationDao
import me.insitu.files.core.data.db.dao.AppSignatureRuleDao
import me.insitu.files.core.data.db.dao.ArchiveEntryDao
import me.insitu.files.core.data.db.dao.BudgetLedgerDao
import me.insitu.files.core.data.db.dao.ClassificationDao
import me.insitu.files.core.data.db.dao.ContentBlobDao
import me.insitu.files.core.data.db.dao.ContentSegmentDao
import me.insitu.files.core.data.db.dao.ConversationDao
import me.insitu.files.core.data.db.dao.CustomCategoryDao
import me.insitu.files.core.data.db.dao.DirCheckpointDao
import me.insitu.files.core.data.db.dao.FileDao
import me.insitu.files.core.data.db.dao.FtsDao
import me.insitu.files.core.data.db.dao.MessageDao
import me.insitu.files.core.data.db.dao.MetadataExtDao
import me.insitu.files.core.data.db.dao.OutboundAuditDao
import me.insitu.files.core.data.db.dao.PendingActionDao
import me.insitu.files.core.data.db.dao.PendingActionItemDao
import me.insitu.files.core.data.db.dao.PrivacyRuleDao
import me.insitu.files.core.data.db.dao.RecycleBinDao
import me.insitu.files.core.data.db.dao.ResidualCandidateDao
import me.insitu.files.core.data.db.dao.ScanSourceDao
import me.insitu.files.core.data.db.dao.StalledFragmentDao
import me.insitu.files.core.data.db.dao.UserPreferenceDao
import me.insitu.files.core.data.db.dao.WorkingSetDao
import me.insitu.files.core.data.db.entities.ActionLogEntity
import me.insitu.files.core.data.db.entities.ActiveFileLockEntity
import me.insitu.files.core.data.db.entities.AiCacheEntity
import me.insitu.files.core.data.db.entities.AnnotationEntity
import me.insitu.files.core.data.db.entities.AppSignatureRuleEntity
import me.insitu.files.core.data.db.entities.ArchiveEntryEntity
import me.insitu.files.core.data.db.entities.BudgetReservationEntity
import me.insitu.files.core.data.db.entities.ContentBlobEntity
import me.insitu.files.core.data.db.entities.ContentSegmentEntity
import me.insitu.files.core.data.db.entities.ConversationEntity
import me.insitu.files.core.data.db.entities.CustomCategoryEntity
import me.insitu.files.core.data.db.entities.DirScanCheckpointEntity
import me.insitu.files.core.data.db.entities.FileCustomCategoryEntity
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.FileRelationEntity
import me.insitu.files.core.data.db.entities.FileMetadataExtEntity
import me.insitu.files.core.data.db.entities.MessageEntity
import me.insitu.files.core.data.db.entities.OutboundAuditLogEntity
import me.insitu.files.core.data.db.entities.PendingActionEntity
import me.insitu.files.core.data.db.entities.PendingActionItemEntity
import me.insitu.files.core.data.db.entities.PrivacyRuleEntity
import me.insitu.files.core.data.db.entities.RecycleBinEntity
import me.insitu.files.core.data.db.entities.ResidualCandidateEntity
import me.insitu.files.core.data.db.entities.ScanSourceEntity
import me.insitu.files.core.data.db.entities.StalledFragmentEntity
import me.insitu.files.core.data.db.entities.TagPrototypeEntity
import me.insitu.files.core.data.db.entities.TokenUsageLedgerEntity
import me.insitu.files.core.data.db.entities.UserPreferenceEntity
import me.insitu.files.core.data.db.entities.VirtualClassificationEntity
import me.insitu.files.core.data.db.entities.WorkingSetEntity
import me.insitu.files.core.data.repo.FtsQuerySql
import me.insitu.files.core.data.repo.FtsSearchSpec
import me.insitu.files.core.data.repo.FtsTokenRow
import me.insitu.files.core.domain.model.CollapsedFileGroup

@Database(
    entities = [
        ScanSourceEntity::class,
        FileEntity::class,
        ContentBlobEntity::class,
        VirtualClassificationEntity::class,
        FileMetadataExtEntity::class,
        ArchiveEntryEntity::class,
        ContentSegmentEntity::class,
        AnnotationEntity::class,
        AiCacheEntity::class,
        ConversationEntity::class,
        MessageEntity::class,
        WorkingSetEntity::class,
        PendingActionEntity::class,
        PendingActionItemEntity::class,
        ActiveFileLockEntity::class,
        RecycleBinEntity::class,
        ActionLogEntity::class,
        PrivacyRuleEntity::class,
        OutboundAuditLogEntity::class,
        TokenUsageLedgerEntity::class,
        BudgetReservationEntity::class,
        AppSignatureRuleEntity::class,
        ResidualCandidateEntity::class,
        StalledFragmentEntity::class,
        CustomCategoryEntity::class,
        FileCustomCategoryEntity::class,
        FileRelationEntity::class,
        TagPrototypeEntity::class,
        DirScanCheckpointEntity::class,
        UserPreferenceEntity::class
    ],
    version = 3,
    exportSchema = true
)
abstract class InSituDatabase : RoomDatabase() {
    abstract fun scanSourceDao(): ScanSourceDao
    abstract fun fileDao(): FileDao
    abstract fun classificationDao(): ClassificationDao
    abstract fun metadataExtDao(): MetadataExtDao
    abstract fun archiveEntryDao(): ArchiveEntryDao
    abstract fun contentBlobDao(): ContentBlobDao
    abstract fun contentSegmentDao(): ContentSegmentDao
    abstract fun annotationDao(): AnnotationDao
    abstract fun ftsDao(): FtsDao
    abstract fun pendingActionDao(): PendingActionDao
    abstract fun pendingActionItemDao(): PendingActionItemDao
    abstract fun activeFileLockDao(): ActiveFileLockDao
    abstract fun recycleBinDao(): RecycleBinDao
    abstract fun actionLogDao(): ActionLogDao
    abstract fun privacyRuleDao(): PrivacyRuleDao
    abstract fun aiCacheDao(): AiCacheDao
    abstract fun outboundAuditDao(): OutboundAuditDao
    abstract fun budgetLedgerDao(): BudgetLedgerDao
    abstract fun appSignatureRuleDao(): AppSignatureRuleDao
    abstract fun residualCandidateDao(): ResidualCandidateDao
    abstract fun stalledFragmentDao(): StalledFragmentDao
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun workingSetDao(): WorkingSetDao
    abstract fun customCategoryDao(): CustomCategoryDao
    abstract fun dirCheckpointDao(): DirCheckpointDao
    abstract fun userPreferenceDao(): UserPreferenceDao
}

/** FTS5 虚拟表与兜底触发器的唯一 DDL 定义（与 docs/03 2.2 节一致）。 */
object InSituSchema {
    const val FTS_TABLE_NAME: String = "files_fts"

    val FTS_CREATE_SQL: String = """
        CREATE VIRTUAL TABLE IF NOT EXISTS files_fts USING fts5(
            file_id UNINDEXED,
            title,
            alias,
            path_text,
            body_text,
            ocr_text,
            ai_remark,
            ai_tags,
            user_tags,
            aux_tags,
            inner_names,
            apk_meta,
            source_text,
            tokenize = 'unicode61 remove_diacritics 2'
        )
    """.trimIndent()

    val TRIGGER_GC_BLOB_SQL: String = """
        CREATE TRIGGER IF NOT EXISTS trg_files_gc_blob AFTER DELETE ON files
        BEGIN
            DELETE FROM content_blobs
            WHERE content_hash = OLD.content_hash
              AND NOT EXISTS (SELECT 1 FROM files WHERE content_hash = OLD.content_hash);
        END
    """.trimIndent()

    val TRIGGER_FTS_AD_SQL: String = """
        CREATE TRIGGER IF NOT EXISTS trg_files_fts_ad AFTER DELETE ON files
        BEGIN
            DELETE FROM files_fts WHERE file_id = OLD.file_id;
        END
    """.trimIndent()

    fun ensureFtsObjects(db: SupportSQLiteDatabase) {
        db.execSQL(FTS_CREATE_SQL)
        db.execSQL(TRIGGER_GC_BLOB_SQL)
        db.execSQL(TRIGGER_FTS_AD_SQL)
    }

    /**
     * Room 2.7 + BundledSQLiteDriver 新驱动回调入口：在 [SQLiteConnection] 上幂等创建
     * files_fts 虚拟表与两个兜底触发器（与旧 SupportSQLiteDatabase 版本等价）。
     */
    fun ensureFtsObjects(connection: SQLiteConnection) {
        connection.execSQL(FTS_CREATE_SQL)
        connection.execSQL(TRIGGER_GC_BLOB_SQL)
        connection.execSQL(TRIGGER_FTS_AD_SQL)
    }
}

/**
 * 包裹 BundledSQLiteDriver：打开连接时确保父目录存在，并仅执行安全的会话级 PRAGMA。
 *
 * 重要（Room 2.7.0-alpha12 字节码实锤）：
 * 1. `Pool.tryOpenNewConnection()` 先 CAS 递增 `size` 再调用 `connectionFactory`（即本类 open）；
 *    一旦 open 抛异常，slot 永久泄漏（size 已等于 capacity，但 connections[i] 仍为 null 且
 *    channel 为空），后续所有 acquire 都会卡死到 30s 超时。因此 open 成功后的每条 PRAGMA
 *    都必须独立 runCatching，绝不把 PRAGMA 异常抛回连接池。
 * 2. `BaseRoomConnectionManager.configureJournalMode()` 已在唯一写连接上执行
 *    `PRAGMA journal_mode = WAL`，`setJournalMode(WRITE_AHEAD_LOGGING)` 也由 Room 管理；
 *    open() 对每个连接（含 `PRAGMA query_only = 1` 的只读 Reader）重复设置 journal_mode
 *    会争抢写锁/只读失败，必须移除。
 * 3. synchronous=NORMAL / wal_autocheckpoint 属于写连接级设置，移入 schemaCallback.onOpen。
 */
class InSituPragmaDriver(
    private val delegate: SQLiteDriver = BundledSQLiteDriver()
) : SQLiteDriver {

    override fun open(fileName: String): SQLiteConnection {
        val fileLabel = fileName.substringAfterLast('/')
        if (fileName != IN_MEMORY) {
            runCatching { File(fileName).parentFile?.mkdirs() }
                .onFailure {
                    InSituDiagLog.warn(InSituDiagLog.TAG_DB, "SQLite parent dir ensure failed: $fileLabel", it)
                }
        }
        val connection = try {
            delegate.open(fileName)
        } catch (t: Throwable) {
            InSituDiagLog.error(InSituDiagLog.TAG_DB, "SQLite open failed: $fileLabel", t)
            throw t
        }
        var applied = 0
        for (pragma in PRAGMAS) {
            val ok = runCatching {
                val statement = connection.prepare(pragma)
                try {
                    statement.step()
                } finally {
                    statement.close()
                }
            }.onFailure {
                InSituDiagLog.warn(InSituDiagLog.TAG_DB, "SQLite session PRAGMA skipped: $pragma", it)
            }.isSuccess
            if (ok) applied++
        }
        InSituDiagLog.info(
            InSituDiagLog.TAG_DB,
            "SQLite open ok: $fileLabel, sessionPragmas=$applied/${PRAGMAS.size}"
        )
        return connection
    }

    companion object {
        const val IN_MEMORY: String = ":memory:"

        /** 仅会话级安全 PRAGMA（逐条独立容错）；WAL/synchronous/autocheckpoint 由 Room 写连接管理。 */
        val PRAGMAS: List<String> = listOf(
            "PRAGMA busy_timeout=5000",
            "PRAGMA foreign_keys=ON",
            "PRAGMA cache_size=-32768",
            "PRAGMA temp_store=FILE"
        )
    }
}

object InSituDatabaseFactory {
    const val DB_FILE_NAME: String = "insitu.db"

    /**
     * v1 -> v2 迁移：新增自定义多级分类、绑定、文件关系图、本地标签原型与目录扫描检查点 5 张表。
     * DDL 与 [CustomCategoryEntity] 等 5 个 @Entity 的列/主键/索引严格一致，幂等 IF NOT EXISTS。
     * Room 2.7 自定义 SQLiteDriver 走 [SQLiteConnection] 重载；兼容模式走 [SupportSQLiteDatabase] 重载。
     */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(connection: SQLiteConnection) {
            for (sql in MIGRATION_1_2_SQL) connection.execSQL(sql)
        }

        override fun migrate(db: SupportSQLiteDatabase) {
            for (sql in MIGRATION_1_2_SQL) db.execSQL(sql)
        }
    }

    private val MIGRATION_1_2_SQL: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `custom_categories` (" +
            "`category_path` TEXT NOT NULL, `parent_path` TEXT, `display_name` TEXT NOT NULL, " +
            "`memory_hint` TEXT NOT NULL, `created_by` TEXT NOT NULL, `sort_order` INTEGER NOT NULL, " +
            "`file_count` INTEGER NOT NULL, `created_at_ms` INTEGER NOT NULL, " +
            "PRIMARY KEY(`category_path`))",
        "CREATE INDEX IF NOT EXISTS `idx_custom_categories_parent` ON `custom_categories` (`parent_path`)",
        "CREATE INDEX IF NOT EXISTS `idx_custom_categories_sort` ON `custom_categories` (`sort_order`)",
        "CREATE TABLE IF NOT EXISTS `file_custom_categories` (" +
            "`file_id` TEXT NOT NULL, `category_path` TEXT NOT NULL, `source` TEXT NOT NULL, " +
            "`confidence` REAL NOT NULL, `memory_note` TEXT NOT NULL, `status` TEXT NOT NULL, " +
            "`updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`file_id`, `category_path`))",
        "CREATE INDEX IF NOT EXISTS `idx_fcc_category_status` ON `file_custom_categories` (`category_path`, `status`)",
        "CREATE INDEX IF NOT EXISTS `idx_fcc_file_id` ON `file_custom_categories` (`file_id`)",
        "CREATE TABLE IF NOT EXISTS `file_relations` (" +
            "`src_file_id` TEXT NOT NULL, `dst_file_id` TEXT NOT NULL, `relation_type` TEXT NOT NULL, " +
            "`weight` REAL NOT NULL, `reason` TEXT NOT NULL, " +
            "PRIMARY KEY(`src_file_id`, `dst_file_id`))",
        "CREATE INDEX IF NOT EXISTS `idx_file_relations_dst` ON `file_relations` (`dst_file_id`)",
        "CREATE INDEX IF NOT EXISTS `idx_file_relations_type` ON `file_relations` (`relation_type`)",
        "CREATE TABLE IF NOT EXISTS `tag_prototypes` (" +
            "`category_path` TEXT NOT NULL, `keyword_weights_json` TEXT NOT NULL, " +
            "`ext_weights_json` TEXT NOT NULL, `source_weights_json` TEXT NOT NULL, " +
            "`positive_count` INTEGER NOT NULL, `negative_count` INTEGER NOT NULL, " +
            "`updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`category_path`))",
        "CREATE TABLE IF NOT EXISTS `dir_scan_checkpoints` (" +
            "`dir_path` TEXT NOT NULL, `last_scan_at_ms` INTEGER NOT NULL, `file_count` INTEGER NOT NULL, " +
            "`scan_cursor` TEXT, `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`dir_path`))"
    )

    /**
     * v2 -> v3 非破坏迁移：新增用户偏好记忆表 user_preferences 与两个索引。
     * 列名/类型/NOT NULL/DEFAULT 及索引名与 [UserPreferenceEntity] 的 Room schema 校验完全一致。
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(connection: SQLiteConnection) {
            for (sql in MIGRATION_2_3_SQL) connection.execSQL(sql)
        }

        override fun migrate(db: SupportSQLiteDatabase) {
            for (sql in MIGRATION_2_3_SQL) db.execSQL(sql)
        }
    }

    val MIGRATION_2_3_SQL: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `user_preferences` (" +
            "`pref_id` TEXT NOT NULL, `kind` TEXT NOT NULL, `key_topic` TEXT NOT NULL, " +
            "`rule_text` TEXT NOT NULL, `target_category_path` TEXT NOT NULL DEFAULT '', " +
            "`weight` REAL NOT NULL DEFAULT 1.0, `source` TEXT NOT NULL DEFAULT 'USER', " +
            "`updated_at_ms` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`pref_id`))",
        "CREATE INDEX IF NOT EXISTS `index_user_preferences_kind_updated_at_ms` " +
            "ON `user_preferences` (`kind`, `updated_at_ms`)",
        "CREATE INDEX IF NOT EXISTS `index_user_preferences_key_topic` " +
            "ON `user_preferences` (`key_topic`)"
    )

    /** 写连接专属 PRAGMA：仅在 schemaCallback 中作用于 Room 的唯一写连接，逐条独立容错。 */
    private val WRITER_PRAGMAS: List<String> = listOf(
        "PRAGMA synchronous=NORMAL",
        "PRAGMA wal_autocheckpoint=1000"
    )

    private fun applyWriterPragmas(connection: SQLiteConnection, stage: String) {
        for (pragma in WRITER_PRAGMAS) {
            runCatching { connection.execSQL(pragma) }
                .onFailure {
                    InSituDiagLog.warn(InSituDiagLog.TAG_DB, "writer PRAGMA skipped ($stage): $pragma", it)
                }
        }
    }

    private fun ensureFtsObjectsLogged(connection: SQLiteConnection, stage: String) {
        runCatching { InSituSchema.ensureFtsObjects(connection) }
            .onSuccess {
                InSituDiagLog.info(InSituDiagLog.TAG_DB, "ensureFtsObjects ok ($stage)")
            }
            .onFailure {
                InSituDiagLog.error(InSituDiagLog.TAG_DB, "ensureFtsObjects failed ($stage)", it)
            }
    }

    /**
     * 建库/开库回调：创建 files_fts 虚拟表与两个兜底触发器（幂等 IF NOT EXISTS）。
     * Room 2.7 使用自定义 SQLiteDriver 时只回调 SQLiteConnection 重载；
     * 旧 SupportSQLiteDatabase 重载继续保留以兼容 Room 兼容模式/旧调用方。
     */
    val schemaCallback: RoomDatabase.Callback = object : RoomDatabase.Callback() {
        override fun onCreate(db: SupportSQLiteDatabase) {
            super.onCreate(db)
            InSituSchema.ensureFtsObjects(db)
        }

        override fun onOpen(db: SupportSQLiteDatabase) {
            super.onOpen(db)
            InSituSchema.ensureFtsObjects(db)
        }

        override fun onCreate(connection: SQLiteConnection) {
            applyWriterPragmas(connection, "onCreate")
            ensureFtsObjectsLogged(connection, "onCreate")
        }

        override fun onOpen(connection: SQLiteConnection) {
            applyWriterPragmas(connection, "onOpen")
            ensureFtsObjectsLogged(connection, "onOpen")
        }
    }

    fun build(
        context: Context,
        dbCallback: RoomDatabase.Callback = schemaCallback
    ): InSituDatabase {
        val appContext = context.applicationContext ?: context
        val dbFile = appContext.getDatabasePath(DB_FILE_NAME)
        val dbDir = dbFile.parentFile
        val dirReady = runCatching {
            if (dbDir != null && !dbDir.exists()) dbDir.mkdirs()
            dbDir?.isDirectory == true
        }.getOrDefault(false)
        InSituDiagLog.info(
            InSituDiagLog.TAG_DB,
            "database path prepared: $DB_FILE_NAME, dirReady=$dirReady, absolute=${dbFile.isAbsolute}"
        )
        // Room 2.7 自定义 SQLiteDriver 会把 name 原样传给 driver.open()，不会自动解析
        // context.getDatabasePath()，也不会创建 databases/ 父目录；必须传绝对路径。
        return Room.databaseBuilder(
            appContext,
            InSituDatabase::class.java,
            dbFile.absolutePath
        )
            .setDriver(InSituPragmaDriver())
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addCallback(dbCallback)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .fallbackToDestructiveMigrationOnDowngrade(false)
            .build()
    }

    /**
     * 健康校验：在写连接上执行 PRAGMA integrity_check，首行结果为 "ok" 才视为健康。
     * 启动后台对账时调用，不阻塞主线程。
     */
    suspend fun integrityCheck(db: InSituDatabase): Boolean {
        return db.useWriterConnection { transactor ->
            transactor.withTransaction(Transactor.SQLiteTransactionType.DEFERRED) {
                usePrepared("PRAGMA integrity_check") { statement ->
                    if (!statement.step()) {
                        false
                    } else {
                        statement.getText(0) == "ok"
                    }
                }
            }
        }
    }

    const val FTS_EXISTS_SQL: String =
        "SELECT 1 FROM sqlite_master WHERE name = ? AND type = 'table' LIMIT 1"

    /**
     * 健康校验：查询 sqlite_master 确认 files_fts 虚拟表真实存在。
     * 走轻量读连接（不占用唯一写连接，避免首启自检与规则包导入/扫描写入争抢）；
     * 供启动自检与诊断面板「运行自检」调用，不阻塞主线程。
     */
    suspend fun verifyFtsTableExists(db: InSituDatabase): Boolean {
        return db.useReaderConnection { transactor ->
            transactor.usePrepared(FTS_EXISTS_SQL) { statement ->
                statement.bindText(1, InSituSchema.FTS_TABLE_NAME)
                statement.step()
            }
        }
    }
}

/** FTS5 搜索命中的主表行（供仓储层组装搜索结果）。 */
data class FtsSearchHitRow(
    val fileId: String,
    val physicalPath: String,
    val displayName: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val rankScore: Double,
    val bodySnippet: String
)

/**
 * files_fts 原生 SQL 访问器：所有方法都要求调用方已处于 Room 写连接事务作用域
 * （TransactionScope / PooledConnection），从而与主表、标注、分类写入同一事务提交（根治 TD-3）。
 */
class FtsIndexStore {

    suspend fun deleteByFileId(scope: PooledConnection, fileId: String) {
        scope.usePrepared(DELETE_BY_FILE_ID_SQL) { statement ->
            statement.bindText(1, fileId)
            statement.step()
        }
    }

    suspend fun insertRow(scope: PooledConnection, tokens: FtsTokenRow) {
        scope.usePrepared(INSERT_SQL) { statement ->
            statement.bindText(1, tokens.fileId)
            statement.bindText(2, tokens.title)
            statement.bindText(3, tokens.alias)
            statement.bindText(4, tokens.pathText)
            statement.bindText(5, tokens.bodyText)
            statement.bindText(6, tokens.ocrText)
            statement.bindText(7, tokens.aiRemark)
            statement.bindText(8, tokens.aiTags)
            statement.bindText(9, tokens.userTags)
            statement.bindText(10, tokens.auxTags)
            statement.bindText(11, tokens.innerNames)
            statement.bindText(12, tokens.apkMeta)
            statement.bindText(13, tokens.sourceText)
            statement.step()
        }
    }

    suspend fun deleteAll(scope: PooledConnection) {
        scope.usePrepared("DELETE FROM files_fts") { statement ->
            statement.step()
        }
    }

    suspend fun search(scope: PooledConnection, spec: FtsSearchSpec): List<FtsSearchHitRow> {
        return scope.usePrepared(spec.sql) { statement ->
            bindSpecArgs(statement, spec)
            val rows = ArrayList<FtsSearchHitRow>()
            while (statement.step()) {
                rows.add(
                    FtsSearchHitRow(
                        fileId = statement.getText(0).orEmpty(),
                        physicalPath = statement.getText(1).orEmpty(),
                        displayName = statement.getText(2).orEmpty(),
                        sizeBytes = statement.getLong(3),
                        mtimeMs = statement.getLong(4),
                        rankScore = statement.getDouble(5),
                        bodySnippet = statement.getText(6).orEmpty()
                    )
                )
            }
            rows
        }
    }

    suspend fun searchCollapsed(scope: PooledConnection, spec: FtsSearchSpec): List<CollapsedFileGroup> {
        return scope.usePrepared(spec.sql) { statement ->
            bindSpecArgs(statement, spec)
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

    suspend fun countFts(scope: PooledConnection): Int {
        return scope.usePrepared("SELECT COUNT(*) FROM files_fts") { statement ->
            if (statement.step()) statement.getInt(0) else 0
        }
    }

    suspend fun countExpected(scope: PooledConnection): Int {
        return scope.usePrepared(COUNT_EXPECTED_SQL) { statement ->
            if (statement.step()) statement.getInt(0) else 0
        }
    }

    suspend fun findOrphanFileIds(scope: PooledConnection, limit: Int): List<String> {
        return scope.usePrepared(FIND_ORPHAN_SQL) { statement ->
            statement.bindLong(1, limit.coerceAtLeast(0).toLong())
            val rows = ArrayList<String>()
            while (statement.step()) {
                statement.getText(0)?.let { rows.add(it) }
            }
            rows
        }
    }

    private fun bindSpecArgs(statement: androidx.sqlite.SQLiteStatement, spec: FtsSearchSpec) {
        statement.bindText(1, spec.matchExpr)
        val limit = (spec.args.getOrNull(1) as? Number)?.toLong() ?: 0L
        val offset = (spec.args.getOrNull(2) as? Number)?.toLong() ?: 0L
        statement.bindLong(2, limit)
        statement.bindLong(3, offset)
    }

    companion object {
        const val DELETE_BY_FILE_ID_SQL: String = "DELETE FROM files_fts WHERE file_id = ?"

        val INSERT_SQL: String = """
            INSERT INTO files_fts (
                file_id, title, alias, path_text, body_text, ocr_text,
                ai_remark, ai_tags, user_tags, aux_tags, inner_names, apk_meta, source_text
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()

        const val COUNT_EXPECTED_SQL: String =
            "SELECT COUNT(*) FROM files f WHERE f.state IN ('active', 'moved') " +
                "AND f.parse_status <> 'PENDING_STABILITY' " +
                "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN')"

        const val FIND_ORPHAN_SQL: String =
            "SELECT t.file_id FROM files_fts t LEFT JOIN files f ON f.file_id = t.file_id " +
                "WHERE f.file_id IS NULL OR f.state NOT IN ('active', 'moved') " +
                "OR f.parse_status = 'PENDING_STABILITY' " +
                "OR EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = t.file_id AND rb.state = 'IN_BIN') " +
                "LIMIT ?"
    }
}
