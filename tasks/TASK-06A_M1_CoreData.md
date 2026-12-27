# TASK-06A：M1 本地闭环 — `:core-data` 数据库、FTS5 中文检索、多副本聚合、密钥库与规则加载器

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI（`--model deepseek-v4.1-flash`，`0.00x` 免费）
- **独占写入目录**：仅限 `android/core-data/`（严禁改动 `:core-domain`、`:core-parser`、`:core-storage` 及其他目录）
- **功耗红线**：**严禁自己执行 `gradlew` / `gradle` 编译或测试命令**（避免与并行任务争抢 CPU/功耗；写完代码并人工逐行核对与 `:core-domain` 接口、包名、类型 100% 匹配即可，由项目总负责人统一按 ≤ 75% 限流顺序编译验证！）

## 执行前必读
1. `CODEBUDDY.md`
2. `android/core-data/build.gradle.kts`、`android/gradle/libs.versions.toml`
3. `android/core-domain/src/main/kotlin/me/insitu/files/core/domain/` 下全部文件（特别是 `DomainModels.kt`、`IndexRepository.kt`、`CoreContracts.kt`、`CjkBigramTokenizer.kt`、`PrivacyFirewall.kt`）
4. `docs/03_系统详细设计与接口契约.md` 第 2 章（SQLite WAL + FTS5 DDL）与第 4.1 节（规则校验加载）

## 交付清单（全部位于 `android/core-data/`）
1. `build.gradle.kts`：确认依赖对齐 `libs.versions.toml`（Room + `sqlite-bundled` + Tink + DataStore + kotlinx-serialization + RE2/J + JUnit 5；**严禁引入 `okhttp3` 或任何网络/遥测 SDK**）。
2. `db/entities/InSituEntities.kt`：Room `@Entity` 与 `@Fts4`/`@Fts5`（或原生 SQLite FTS5 表映射）完整覆盖核心数据表：`scan_sources`、`files`、`virtual_classifications`、`file_metadata_ext`、`archive_entries`、`content_segments`、`files_fts`、`annotations`、`ai_cache`、`conversations`、`messages`、`working_sets`、`pending_actions`、`pending_action_items`、`recycle_bin`、`action_logs`、`privacy_rules`、`outbound_audit_logs`、`token_usage_ledger`、`app_signature_rules`、`residual_candidates`。
3. `db/dao/InSituDaos.kt`：核心 DAO（文件 upsert、虚拟分类读写且尊重 `manual_override`、FTS5 同步增删改、8 类虚拟分类聚合统计、按 `content_hash` 多副本折叠查询 `copy_count` + 路径清单、外部变更状态机更新、`pending_actions`/`recycle_bin`/`action_logs`、AI 缓存与预算账本）。
4. `db/InSituDatabase.kt`：RoomDatabase 定义 + `BundledSQLiteDriver` 工厂（开启 WAL 模式、外键约束、FTS5 虚拟表建表回调与 `PRAGMA integrity_check` 健康校验）。
5. `repo/IndexStore.kt`：完整实现 `:core-domain` 的 `IndexRepository` 接口，确保「主表 + 标注/分类/压缩包条目 + `files_fts`（经 `CjkBigramTokenizer` 分词）」在**同一数据库事务**原子提交（根治 TD-3）。
6. `crypto/KeyStoreVaultImpl.kt`：基于 Android Keystore + Tink（AES-256-GCM）+ Preferences DataStore 实现 API Key 加密存取与销毁（**严禁使用弃用的 `EncryptedSharedPreferences`**，严禁明文落盘或日志打印）。
7. `rules/RulePackLoader.kt`：加载并校验 `rules/v1/*.json`（≤ 1MB、严格 JSON、递归禁用密钥字段名、禁用绝对路径、RE2/J 编译校验、内置隐私规则禁公网、单事务原子导入）。
8. `src/test/kotlin/me/insitu/files/core/data/RulePackLoaderTest.kt` & `IndexDataLogicTest.kt`：纯 JVM 单元测试验证 `RulePackLoader` 对 `rules/v1/*.json` 的合法校验与恶意样本拦截、多副本折叠逻辑与 FTS 同步查询拼装。

## 验收自检
- [ ] 仅写入 `android/core-data/`；
- [ ] 所有实现类的函数签名、参数类型、返回类型与 `:core-domain` 接口 100% 严格匹配；
- [ ] 0 `okhttp3` 依赖、0 明文密钥、0 `EncryptedSharedPreferences`；
- [ ] 未执行任何 Gradle 编译命令。
