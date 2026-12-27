package me.insitu.files.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.File
import java.io.InputStream
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import me.insitu.files.core.ai.AgentHarness
import me.insitu.files.core.ai.AgentSkillCatalog
import me.insitu.files.core.ai.AgentSkillParser
import me.insitu.files.core.ai.AiGatewayImpl
import me.insitu.files.core.ai.AiStateStore
import me.insitu.files.core.ai.ChatLocalSearchPort
import me.insitu.files.core.ai.CustomCategoryClusterer
import me.insitu.files.core.ai.CustomCategoryToolPort
import me.insitu.files.core.ai.InSituChatOrchestrator
import me.insitu.files.core.data.crypto.KeyStoreVault
import me.insitu.files.core.data.crypto.KeyStoreVaultImpl
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.InSituDatabaseFactory
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.ScanSourceEntity
import me.insitu.files.core.data.db.entities.StalledFragmentEntity
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.data.repo.DefaultScanSources
import me.insitu.files.core.data.repo.IndexStoreImpl
import me.insitu.files.core.data.rules.RulePackLoader
import me.insitu.files.core.domain.budget.BudgetLedger
import me.insitu.files.core.domain.chat.ChatToolExecutor
import me.insitu.files.core.domain.classify.DefaultVirtualClassifierEngine
import me.insitu.files.core.domain.classify.VirtualClassifierEngine
import me.insitu.files.core.domain.custom.FileRelationEngine
import me.insitu.files.core.domain.custom.LocalTagPrototypeLearner
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.FileRecord
import me.insitu.files.core.domain.model.FileStat
import me.insitu.files.core.domain.model.ParseStatus
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.parser.ArchiveReader
import me.insitu.files.core.domain.parser.ContentExtractor
import me.insitu.files.core.domain.parser.FileProbe
import me.insitu.files.core.domain.privacy.PrivacyFirewall
import me.insitu.files.core.domain.privacy.TextDesensitizer
import me.insitu.files.core.domain.repo.IndexRepository
import me.insitu.files.core.domain.storage.IncrementalScanner
import me.insitu.files.core.domain.storage.L0InboxWriter
import me.insitu.files.core.domain.storage.OnDemandRelocator
import me.insitu.files.core.domain.storage.StalledClientHint
import me.insitu.files.core.domain.storage.StalledFragmentRecord
import me.insitu.files.core.domain.storage.StorageChannelAdapter
import me.insitu.files.core.domain.storage.StabilityGate
import me.insitu.files.core.parser.RichFileMetadataExtractor
import me.insitu.files.core.parser.apk.ApkManifestParser
import me.insitu.files.core.parser.archive.ZipArchiveReader
import me.insitu.files.core.parser.office.AndroidOoxmlExtractor
import me.insitu.files.core.parser.pdf.PdfTextExtractor
import me.insitu.files.core.parser.probe.MagicBytesFileProbe
import me.insitu.files.core.parser.text.TextAndCodeExtractor
import me.insitu.files.core.parser.torrent.TorrentFileAdapter
import me.insitu.files.core.storage.channel.L1DirectStorageAdapter
import me.insitu.files.core.storage.channel.L2SafStorageAdapter
import me.insitu.files.core.storage.executor.ActionAuditLogger
import me.insitu.files.core.storage.executor.PendingActionStore
import me.insitu.files.core.storage.executor.RecycleBinStore
import me.insitu.files.core.storage.executor.SafeFileExecutorImpl
import me.insitu.files.core.storage.inbox.L0InboxWriterImpl
import me.insitu.files.core.storage.scan.DirCheckpointStore
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import me.insitu.files.core.storage.scan.IncrementalScannerImpl
import me.insitu.files.core.storage.scan.OnDemandRelocatorImpl
import me.insitu.files.core.storage.scan.ScannerCatalog
import me.insitu.files.core.storage.scan.StabilityGateImpl
import me.insitu.files.core.storage.share.SafeShareUriFactory
import me.insitu.files.core.storage.work.InSituWorkScheduler

/**
 * M1 真实依赖装配：所有具体实现来自 :core-data / :core-parser / :core-storage，
 * :app 仅做接线，不持有任何物理文件写删原语或网络栈。
 */
@Module
@InstallIn(SingletonComponent::class)
object InSituCoreModule {

    // ------------------------------------------------------------------
    // 数据层：Room / 索引仓储 / BYOK 密钥库 / 规则包
    // ------------------------------------------------------------------

    @Provides
    @Singleton
    fun provideInSituDatabase(@ApplicationContext context: Context): InSituDatabase =
        InSituDatabaseFactory.build(context)

    @Provides
    @Singleton
    fun provideIndexRepository(db: InSituDatabase): IndexRepository = IndexStoreImpl(db)

    @Provides
    @Singleton
    fun provideKeyStoreVault(@ApplicationContext context: Context): KeyStoreVault =
        KeyStoreVaultImpl.create(context)

    @Provides
    @Singleton
    fun provideRulePackLoader(): RulePackLoader = RulePackLoader()

    /** Room 源目录 / 已知文件 / 残片台账，替代内存 catalog 供扫描器与按需找回共用。 */
    @Provides
    @Singleton
    fun provideScannerCatalog(db: InSituDatabase): ScannerCatalog = RoomScannerCatalog(db)

    // ------------------------------------------------------------------
    // 解析层：探针 / 内容提取器集合 / 专用解析器
    // ------------------------------------------------------------------

    @Provides
    @Singleton
    fun provideFileProbe(): FileProbe = MagicBytesFileProbe

    @Provides
    @Singleton
    @IntoSet
    fun provideTextAndCodeExtractor(): ContentExtractor = TextAndCodeExtractor()

    @Provides
    @Singleton
    @IntoSet
    fun provideAndroidOoxmlExtractor(): ContentExtractor = AndroidOoxmlExtractor()

    @Provides
    @Singleton
    @IntoSet
    fun providePdfTextExtractor(): ContentExtractor = PdfTextExtractor()

    @Provides
    @Singleton
    fun provideApkManifestParser(@ApplicationContext context: Context): ApkManifestParser =
        ApkManifestParser(ApkManifestParser.AndroidPackageManagerStateProvider(context))

    @Provides
    @Singleton
    fun provideArchiveReader(): ArchiveReader = ZipArchiveReader()

    @Provides
    @Singleton
    fun provideTorrentFileAdapter(): TorrentFileAdapter = TorrentFileAdapter()

    @Provides
    @Singleton
    fun provideRichFileMetadataExtractor(
        archiveReader: ArchiveReader,
        apkManifestParser: ApkManifestParser
    ): RichFileMetadataExtractor = RichFileMetadataExtractor(archiveReader, apkManifestParser)

    // ------------------------------------------------------------------
    // 存储层：L0 收件箱 / 只读通道 / 稳定门 / 扫描 / 自愈 / 安全执行
    // ------------------------------------------------------------------

    @Provides
    @Singleton
    fun provideFileNatureAnalyzer(): FileNatureAnalyzer = FileNatureAnalyzer()

    @Provides
    @Singleton
    fun provideL0InboxWriter(
        @ApplicationContext context: Context,
        indexRepository: IndexRepository,
        natureAnalyzer: FileNatureAnalyzer
    ): L0InboxWriter =
        L0InboxWriterImpl(
            inboxDir = File(DefaultScanSources.l0InboxDirPath(context)),
            indexRepository = indexRepository,
            natureAnalyzer = natureAnalyzer,
            diagLogger = InSituDiagLog.logger
        )

    @Provides
    @Singleton
    fun provideDomainStabilityGate(): StabilityGate = StabilityGate()

    @Provides
    @Singleton
    fun provideStabilityGateImpl(delegate: StabilityGate): StabilityGateImpl =
        StabilityGateImpl(delegate = delegate)

    @Provides
    @Singleton
    fun provideL1DirectStorageAdapter(
        @ApplicationContext context: Context,
        gate: StabilityGate
    ): L1DirectStorageAdapter = L1DirectStorageAdapter(context = context, fragmentGate = gate)

    @Provides
    @Singleton
    @IntoSet
    fun provideL0ReadOnlyChannel(l1Delegate: L1DirectStorageAdapter): StorageChannelAdapter =
        L0InboxReadOnlyAdapter(l1Delegate)

    @Provides
    @Singleton
    @IntoSet
    fun provideL1ReadOnlyChannel(l1: L1DirectStorageAdapter): StorageChannelAdapter = l1

    @Provides
    @Singleton
    @IntoSet
    fun provideL2ReadOnlyChannel(
        @ApplicationContext context: Context,
        gate: StabilityGate
    ): StorageChannelAdapter = L2SafStorageAdapter(context = context, fragmentGate = gate)

    @Provides
    @Singleton
    fun provideOnDemandRelocator(
        indexRepository: IndexRepository,
        adapters: Set<@JvmSuppressWildcards StorageChannelAdapter>,
        catalog: ScannerCatalog
    ): OnDemandRelocator = OnDemandRelocatorImpl(
        indexRepository = indexRepository,
        adapters = adapters.toList(),
        catalog = catalog
    )

    @Provides
    @Singleton
    fun provideRoomDirCheckpointStore(db: InSituDatabase): RoomDirCheckpointStore = RoomDirCheckpointStore(db)

    @Provides
    @Singleton
    fun provideDirCheckpointStore(impl: RoomDirCheckpointStore): DirCheckpointStore = impl

    @Provides
    @Singleton
    fun provideIncrementalScanner(
        indexRepository: IndexRepository,
        adapters: Set<@JvmSuppressWildcards StorageChannelAdapter>,
        catalog: ScannerCatalog,
        stabilityGate: StabilityGateImpl,
        onDemandRelocator: OnDemandRelocator,
        @ApplicationContext context: Context,
        natureAnalyzer: FileNatureAnalyzer,
        dirCheckpointStore: DirCheckpointStore
    ): IncrementalScanner = IncrementalScannerImpl(
        indexRepository = indexRepository,
        adapters = adapters.toList(),
        catalog = catalog,
        stabilityGate = stabilityGate,
        onDemandRelocator = onDemandRelocator,
        context = context,
        natureAnalyzer = natureAnalyzer,
        diagLogger = InSituDiagLog.logger,
        dirCheckpointStore = dirCheckpointStore
    )

    @Provides
    @Singleton
    fun provideExecutorRecycleActionIndex(): ExecutorRecycleActionIndex = ExecutorRecycleActionIndex()

    @Provides
    @Singleton
    fun provideRoomPendingActionStore(
        db: InSituDatabase,
        recycleActionIndex: ExecutorRecycleActionIndex
    ): RoomPendingActionStore = RoomPendingActionStore(db, recycleActionIndex)

    @Provides
    @Singleton
    fun providePendingActionStore(impl: RoomPendingActionStore): PendingActionStore = impl

    @Provides
    @Singleton
    fun provideRoomRecycleBinStore(
        db: InSituDatabase,
        recycleActionIndex: ExecutorRecycleActionIndex
    ): RoomRecycleBinStore = RoomRecycleBinStore(db, recycleActionIndex)

    @Provides
    @Singleton
    fun provideRecycleBinStore(impl: RoomRecycleBinStore): RecycleBinStore = impl

    @Provides
    @Singleton
    fun provideActionAuditLogger(db: InSituDatabase): ActionAuditLogger = RoomActionAuditLogger(db)

    @Provides
    @Singleton
    fun provideSafeFileExecutorImpl(
        @ApplicationContext context: Context,
        indexRepository: IndexRepository,
        pendingStore: PendingActionStore,
        recycleStore: RecycleBinStore,
        auditLogger: ActionAuditLogger
    ): SafeFileExecutorImpl = SafeFileExecutorImpl(
        context = context,
        indexRepository = indexRepository,
        pendingStore = pendingStore,
        recycleStore = recycleStore,
        auditLogger = auditLogger
    )

    @Provides
    @Singleton
    fun provideSafeFileExecutor(impl: SafeFileExecutorImpl): SafeFileExecutor = impl

    @Provides
    @Singleton
    fun provideSafeShareUriFactory(@ApplicationContext context: Context): SafeShareUriFactory =
        SafeShareUriFactory(context = context)

    @Provides
    @Singleton
    fun provideInSituWorkScheduler(@ApplicationContext context: Context): InSituWorkScheduler =
        InSituWorkScheduler(context)

    // ------------------------------------------------------------------
    // 纯领域引擎：虚拟分类 / 隐私防火墙 / Token 硬熔断账本
    // ------------------------------------------------------------------

    @Provides
    @Singleton
    fun provideVirtualClassificationEngine(): VirtualClassifierEngine =
        DefaultVirtualClassifierEngine()

    @Provides
    @Singleton
    fun providePrivacyFirewall(): PrivacyFirewall = PrivacyFirewall()

    @Provides
    @Singleton
    fun provideBudgetLedger(): BudgetLedger = BudgetLedger()

    // ------------------------------------------------------------------
    // AI 层：BYOK 状态持久化 / 唯一联网出口 / 本地检索 / 对话与辅助分类
    // ------------------------------------------------------------------

    @Provides
    @Singleton
    fun provideRoomAiStateStore(
        @ApplicationContext context: Context,
        db: InSituDatabase,
        keyStoreVault: KeyStoreVault
    ): RoomAiStateStore = RoomAiStateStore(context, db, keyStoreVault)

    @Provides
    @Singleton
    fun provideAiStateStore(impl: RoomAiStateStore): AiStateStore = impl

    @Provides
    @Singleton
    fun provideAiGatewayImpl(
        privacyFirewall: PrivacyFirewall,
        budgetLedger: BudgetLedger,
        aiStateStore: AiStateStore
    ): AiGatewayImpl = AiGatewayImpl.create(
        privacyFirewall = privacyFirewall,
        budgetLedger = budgetLedger,
        stateStore = aiStateStore,
        desensitizer = TextDesensitizer()
    )

    @Provides
    @Singleton
    fun provideRoomChatLocalSearchPort(
        db: InSituDatabase,
        indexRepository: IndexRepository
    ): RoomChatLocalSearchPort = RoomChatLocalSearchPort(db, indexRepository)

    @Provides
    @Singleton
    fun provideChatLocalSearchPort(impl: RoomChatLocalSearchPort): ChatLocalSearchPort = impl

    @Provides
    @Singleton
    fun provideChatToolExecutor(
        safeFileExecutor: SafeFileExecutor,
        indexRepository: IndexRepository
    ): ChatToolExecutor = SafeFileChatToolExecutor(safeFileExecutor, indexRepository)

    @Provides
    @Singleton
    fun provideFileRelationEngine(): FileRelationEngine = FileRelationEngine

    @Provides
    @Singleton
    fun provideLocalTagPrototypeLearner(): LocalTagPrototypeLearner = LocalTagPrototypeLearner

    @Provides
    @Singleton
    fun provideCustomCategoryClusterer(gateway: AiGatewayImpl): CustomCategoryClusterer =
        CustomCategoryClusterer(gateway = gateway)

    @Provides
    @Singleton
    fun provideCustomCategoryToolPort(impl: RoomCustomCategoryService): CustomCategoryToolPort = impl

    @Provides
    @Singleton
    fun provideInSituChatOrchestrator(
        localSearch: ChatLocalSearchPort,
        toolExecutor: ChatToolExecutor,
        customCategoryPort: CustomCategoryToolPort
    ): InSituChatOrchestrator = InSituChatOrchestrator(
        localSearch = localSearch,
        toolExecutor = toolExecutor,
        customCategoryPort = customCategoryPort
    )

    // ------------------------------------------------------------------
    // 智能体层：SKILL.md 技能目录 + 多步 ReAct 执行骨架（AgentHarness）
    // ------------------------------------------------------------------

    @Provides
    @Singleton
    fun provideAgentSkillCatalog(@ApplicationContext context: Context): AgentSkillCatalog {
        val skills = SKILL_ASSET_DIRS.mapNotNull { dir ->
            runCatching {
                val markdown = context.assets
                    .open("skills/$dir/SKILL.md")
                    .bufferedReader()
                    .use { it.readText() }
                AgentSkillParser.parse(markdown)
            }.getOrNull()
        }
        return AgentSkillCatalog(skills)
    }

    @Provides
    @Singleton
    fun provideAgentHarness(
        aiGateway: AiGatewayImpl,
        skillCatalog: AgentSkillCatalog
    ): AgentHarness = AgentHarness(aiGateway, skillCatalog)

    private val SKILL_ASSET_DIRS: List<String> = listOf(
        "file-search-and-inspect",
        "custom-category-organizer",
        "file-operations",
        "storage-and-scan",
        "preference-memory"
    )
}

/**
 * L0 收件箱只读视图：委托 L1 直连只读适配器，仅将通道标识修正为 [ChannelType.L0]，
 * 不引入任何额外文件读写能力；收件箱写入统一收口在 [L0InboxWriterImpl]。
 */
internal class L0InboxReadOnlyAdapter(
    private val delegate: L1DirectStorageAdapter
) : StorageChannelAdapter {
    override val channel: ChannelType = ChannelType.L0

    override suspend fun probeAccess(source: ScanSourceSpec): SourceAccessState =
        delegate.probeAccess(source)

    override fun walk(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> =
        delegate.walk(source, maxDepth).map { entry ->
            entry.copy(
                location = entry.location.copy(channel = ChannelType.L0),
                sourceId = source.sourceId,
                sourceTag = source.sourceTag
            )
        }

    override suspend fun stat(location: FileLocation): FileStat? = delegate.stat(location)

    override fun openRead(location: FileLocation): InputStream = delegate.openRead(location)

    override suspend fun findChildren(
        dir: FileLocation,
        nameFilter: String?,
        limit: Int
    ): List<DiscoveredEntry> = delegate.findChildren(dir, nameFilter, limit)

    override suspend fun listSiblingDirs(parentOfDir: String, limit: Int): List<String> =
        delegate.listSiblingDirs(parentOfDir, limit)

    override suspend fun resolveOpenUri(location: FileLocation): String? =
        delegate.resolveOpenUri(location)
}

/**
 * 基于 Room 的扫描台账实现：源目录、已知文件与残片记录全部持久化，
 * 进程重启后仍可完成增量自愈，不依赖内存态。
 */
internal class RoomScannerCatalog(
    private val db: InSituDatabase
) : ScannerCatalog {

    override suspend fun getSources(sourceIds: List<String>?): List<ScanSourceSpec> {
        val all = db.scanSourceDao().listAll()
        val filter = sourceIds?.toSet()
        return all.filter { filter == null || it.sourceId in filter }.map { it.toSpec() }
    }

    override suspend fun listKnownFiles(sourceId: String): List<FileRecord> {
        val result = ArrayList<FileRecord>()
        var offset = 0
        while (offset < MAX_KNOWN_FILES) {
            val page = db.fileDao().listFtsVisible(PAGE_SIZE, offset)
            if (page.isEmpty()) break
            page.filter { it.sourceId == sourceId }.forEach { result.add(it.toRecord()) }
            if (page.size < PAGE_SIZE) break
            offset += PAGE_SIZE
        }
        return result
    }

    /** 调用方已通过 IndexRepository 在同一流程中落库，此处无需重复写库。 */
    override suspend fun recordKnownFile(record: FileRecord) = Unit

    override suspend fun recordFragment(fragment: StalledFragmentRecord) {
        db.stalledFragmentDao().upsertAll(listOf(fragment.toEntity()))
    }

    override suspend fun listFragments(): List<StalledFragmentRecord> =
        db.stalledFragmentDao().listOlderThan(Long.MAX_VALUE, MAX_FRAGMENTS).map { it.toRecord() }

    override suspend fun removeFragments(fragmentIds: Collection<String>) {
        if (fragmentIds.isEmpty()) return
        val paths = db.stalledFragmentDao().listOlderThan(Long.MAX_VALUE, MAX_FRAGMENTS)
            .filter { it.fragmentId in fragmentIds }
            .map { it.path }
        paths.chunked(500).forEach { chunk ->
            db.stalledFragmentDao().deleteByPaths(chunk)
        }
    }

    private fun ScanSourceEntity.toSpec(): ScanSourceSpec = ScanSourceSpec(
        sourceId = sourceId,
        name = name,
        channel = runCatching { ChannelType.valueOf(channel) }.getOrDefault(ChannelType.L1),
        rootUri = rootUri,
        canonicalRootPath = canonicalRootPath,
        templateId = templateId,
        sourceTag = sourceTag,
        enabled = enabled,
        maxDepth = maxDepth,
        maxFileSizeBytes = maxFileSizeBytes,
        includeGlobs = parseStringArray(includeGlobsJson),
        excludeGlobs = parseStringArray(excludeGlobsJson),
        status = runCatching { SourceAccessState.valueOf(status) }.getOrDefault(SourceAccessState.AVAILABLE)
    )

    private fun FileEntity.toRecord(): FileRecord = FileRecord(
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
        channel = runCatching { ChannelType.valueOf(channel) }.getOrDefault(ChannelType.L1),
        sourceId = sourceId,
        sourceTag = sourceTag,
        isInboxCopy = isInboxCopy,
        sensitiveFlag = sensitiveFlag,
        protectedFlag = protectedFlag,
        isFavorite = isFavorite,
        parseStatus = runCatching { ParseStatus.valueOf(parseStatus) }.getOrDefault(ParseStatus.PENDING)
    )

    private fun StalledFragmentEntity.toRecord(): StalledFragmentRecord = StalledFragmentRecord(
        fragmentId = fragmentId,
        path = path,
        volumeId = volumeId,
        parentDir = parentDir,
        fragmentExt = fragmentExt,
        clientHint = runCatching { StalledClientHint.valueOf(clientHint) }
            .getOrDefault(StalledClientHint.UNKNOWN),
        sizeBytes = sizeBytes,
        mtimeMs = mtimeMs,
        lastSeenAtMs = lastSeenAtMs
    )

    private fun StalledFragmentRecord.toEntity(): StalledFragmentEntity = StalledFragmentEntity(
        fragmentId = fragmentId,
        path = path,
        volumeId = volumeId,
        parentDir = parentDir,
        fragmentExt = fragmentExt,
        clientHint = clientHint.name,
        sizeBytes = sizeBytes,
        mtimeMs = mtimeMs,
        lastSeenAtMs = lastSeenAtMs
    )

    private fun parseStringArray(raw: String): List<String> = runCatching {
        val element = Json.parseToJsonElement(raw)
        if (element is JsonArray) {
            element.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        } else emptyList()
    }.getOrDefault(emptyList())

    companion object {
        private const val PAGE_SIZE: Int = 10_000
        private const val MAX_KNOWN_FILES: Int = 200_000
        private const val MAX_FRAGMENTS: Int = 50_000
    }
}
