# TASK-07E：根治「分享/扫描 0 文件」致命 Bug + 内置本地诊断日志与报错面板

> **背景**：2026-12-25 15:51 小米真机复测确认 QQ「用其他应用打开」与扫描/授权按钮已修好，但「分享和扫描依然扫不到任何文件」。经源码审计已 100% 锁定 3 个根因，并同步采纳老板建议加入**应用内本地诊断日志与报错面板**。

---

## 一、已实锤的 3 个根因

1. **头号元凶（100% 导致分享和扫描 0 文件）**：`android/core-data/src/main/kotlin/me/insitu/files/core/data/db/InSituDatabase.kt` 中 `InSituDatabaseFactory.schemaCallback` 仅覆盖了旧版 `onCreate(db: SupportSQLiteDatabase)` 与 `onOpen(db: SupportSQLiteDatabase)`。而在 Room 2.7 + `.setDriver(InSituPragmaDriver())`（底层 `BundledSQLiteDriver`）下，框架**只回调 `onCreate(connection: SQLiteConnection)` / `onOpen(connection: SQLiteConnection)`**，导致 `files_fts` 虚拟表与 2 个触发器**从未在真机数据库中创建**！结果每次 `IndexStoreImpl.upsertFileBundle()` 走到 `syncFtsRowInTx` 都必抛 `SQLiteException: no such table: files_fts` 并回滚整笔事务，随后被 `runCatching` 静默吞掉。
2. **二号元凶（导致无 L1 权限时 L0 分享必败）**：`DefaultScanSources.l0InboxDirPath()` 将 L0 收件箱放到了公共存储 `/storage/emulated/0/InSitu/收件箱`，在 Android 11–15 未授 `MANAGE_EXTERNAL_STORAGE` 时无写权限（`EACCES`）。必须改为应用专属目录 `context.getExternalFilesDir("inbox")`（兜底 `File(context.filesDir, "inbox")`），实现 Android 11–15 全版本 **0 权限必可写**。
3. **三号问题（静默吞错导致无法排障 + Room 2.7 写事务真实验证）**：
   - `IncrementalScannerImpl`、`L0InboxWriterImpl`、`ShareInboxActivity`、`M1AppCoordinator` 多处静默吞错，失败无可见报错与日志记录。
   - 必须通过真实 SQLite/Room 集成测试验证 `InSituDatabase` 创建 `files_fts` 且 `IndexStoreImpl.upsertFileBundle()` 无死锁、无回滚、入库与 FTS 搜索均成功。

---

## 二、分工拆解

### 子任务 A（`deepseek-v4.1-flash` 0.00x，范围仅限 `android/core-data/` 和 `android/core-storage/`，严禁运行 gradle）
1. **修复 `InSituDatabase.kt`**：
   - 在 `InSituSchema` 新增 `ensureFtsObjects(connection: SQLiteConnection)`（使用 `androidx.sqlite.execSQL` 执行 `FTS_CREATE_SQL`、`TRIGGER_GC_BLOB_SQL`、`TRIGGER_FTS_AD_SQL`）；
   - `InSituDatabaseFactory.schemaCallback` 同时覆盖 Room 2.7 的 `onCreate(connection: SQLiteConnection)` 与 `onOpen(connection: SQLiteConnection)` 调用 `InSituSchema.ensureFtsObjects(connection)`（同时保留兼容旧签名）；
   - 新增 `suspend fun verifyFtsTableExists(db: InSituDatabase): Boolean` 查询 `sqlite_master` 确认 `files_fts` 存在。
2. **核验 `IndexStoreImpl.kt`**：
   - 检查 `inWriteTransaction` 下调用 `db.*Dao()` 与 `syncFtsRowInTx` 在 Room 2.7 `BundledSQLiteDriver` 下是否存在写连接池重入隐患（如有则改用安全事务模式确保不死锁），并在 `core-data` 补齐测试验证真实 SQLite 建表 + `files_fts` 存在 + 事务写入与查询全通。
3. **修复 `DefaultScanSources.kt`**：
   - 新增 `l0InboxDirPath(context: Context): String`：优先 `context.getExternalFilesDir("inbox")`，为 null 时兜底 `File(context.filesDir, "inbox")`；`ensureSources(db, hasAllFilesAccess, context)` 将 L0 收件箱登记为该零权限路径（同时兼容更新旧 `l0_inbox_default` 记录的 `rootUri`/`canonicalRootPath`）。
4. **新建纯本地诊断日志库 `InSituDiagLog.kt`（放于 `android/core-data/src/main/kotlin/me/insitu/files/core/data/diag/InSituDiagLog.kt`）**：
   - 零联网、零敏感内容/密钥泄露（仅记录时间戳、级别 `INFO/WARN/ERROR`、模块标签 `DB/SCAN/SHARE/PERM/APP`、摘要与精简异常类型/消息/首 5 行堆栈）。
   - 内存 RingBuffer（300 条，暴露 `StateFlow<List<DiagLogEntry>>`）+ 本地滚动日志文件（`File(filesDir, "logs/insitu_diag.log")`，超 512KB 时截断重写保留后半段）。
   - **G1 红线提醒**：`core-data` 内严禁出现以下 9 个 Konsist 禁词字面量：`.delete(`、`.deleteRecursively(`、`.renameTo(`、`FileOutputStream(`、`Files.move(`、`Files.copy(`、`Files.delete(`、`executeDirect(`、`forceDelete(`！请用 Kotlin `File.appendText(...)` / `File.writeText(...)` 实现日志滚动！
5. **消除 `core-storage` 静默吞错**：
   - 在 `IncrementalScannerImpl` 与 `L0InboxWriterImpl` 增加可选的诊断回调参数 `diagLogger: ((level: String, tag: String, message: String, error: Throwable?) -> Unit)? = null`（保持默认值 `null` 向后兼容全部现有单测！），记录：每源探测结果（目录是否存在/可读）、发现条目数、成功入库数、失败数及首条真实异常详情，不再把 DB/IO 失败黑盒吞掉。

### 子任务 B（`kimi-k3.2-flash` 0.00x，范围仅限 `android/feature-govern/`，严禁运行 gradle）
- 升级 `GovernTabScreen.kt`（保持默认参数向后兼容 `GovernTabScreen(modifier: Modifier = Modifier, ...)`）：
  - 新增 `GovernUiState`、`GovernActions`、`DiagLogItemUi`、`DiagHealthSnapshot`、`DiagFilter`。
  - 在「治理」Tab 顶部呈现清晰的**「运行健康与诊断自检」**卡片（DB & FTS5 状态、L0 收件箱可写状态、L1 全部文件权限状态、最近扫描发现/入库/失败统计、一键「运行自检」按钮）。
  - 内置**「运行诊断日志与报错中心」**：筛选芯片（全部 / 仅错误 / 扫描 / 分享入箱 / 数据库）、按倒序展示最近日志（级别徽标遵循图标+文字+色彩三通道，点击可展开错误详情）、一键「复制诊断报告」「导出/分享日志」「刷新」「清空」。
  - 保留原有 BYOK / 隐私防火墙占位说明卡片（标注 M2 即将上线）。
  - 全部可见文案双语资源化（`res/values/strings.xml` + `res/values-en-rUS/strings.xml`），0 命中 `tools/check_ux_copy.py` 禁词，0 违规 API。

### 子任务 C（A、B 完成后，范围仅限 `android/app/` + 全量验测打包）
1. `InSituApplication.kt`：初始化 `InSituDiagLog.init(this)`，安装未捕获异常记录器写入诊断日志（不吞系统崩溃流程，但先落盘便于排障），后台初始化规则包与 DB 健康检查结果写入诊断日志。
2. `InSituCoreModule.kt`：将 `DefaultScanSources.l0InboxDirPath(context)` 传入 `L0InboxWriterImpl`，并将 `InSituDiagLog` 回调注入 `IncrementalScannerImpl` 与 `L0InboxWriterImpl`。
3. `res/xml/file_paths.xml`：补充 `<external-files-path name="insitu_ext_inbox" path="inbox/" />`、`<files-path name="insitu_int_inbox" path="inbox/" />`、`<files-path name="insitu_diag_logs" path="logs/" />`（支持 0 权限分享收件箱文件与导出诊断日志）。
4. `ShareInboxActivity.kt` & `M1AppCoordinator.kt` & `MainActivity.kt`：
   - 分享与扫描全链路写入 `InSituDiagLog`；若出现入库/权限/IO 失败，界面显式给出具体原因提示（并引导点「治理 → 诊断日志」查看/复制）；
   - 将 `GovernTabScreen` 真实接通 `InSituDiagLog`、自检动作（校验 `sqlite_master` 存在 `files_fts`、校验 L0 目录可写、校验 L1 权限与扫描源数）、一键复制到剪贴板、通过 `FileProvider` 系统分享日志文本/文件。
5. 通过 10 核限流脚本完成编译、全部单测（含新增 DB FTS5 真库单测）与 G1–G6 门禁校验：
   - `powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\safe_local_build.ps1 :app:assembleDebug :architecture-test:test :core-domain:test :core-data:testDebugUnitTest :core-parser:testDebugUnitTest :core-storage:testDebugUnitTest -MaxCores 10`
   - `D:\aab\python.exe` 跑全套 G2–G6 并确认 APK 内含精确原名 `lib/arm64-v8a/libsqliteJni.so`。
