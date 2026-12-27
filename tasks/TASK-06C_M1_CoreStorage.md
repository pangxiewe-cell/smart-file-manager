# TASK-06C：M1 本地闭环 — `:core-storage` 多源收录、稳定防抖、即时找回与 `SafeFileExecutor` 唯一物理写入口

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI（`--model kimi-k3.2-flash`，`0.00x` 免费）
- **独占写入目录**：仅限 `android/core-storage/`（严禁改动 `:core-domain`、`:core-data`、`:core-parser` 及其他目录）
- **功耗红线**：**严禁自己执行 `gradlew` / `gradle` 编译或测试命令**（写完代码并人工逐行核对与 `:core-domain` 接口、包名、类型 100% 匹配即可，由项目总负责人统一按 ≤ 75% 限流顺序编译验证！）

## 执行前必读
1. `CODEBUDDY.md`
2. `android/core-storage/build.gradle.kts`、`android/gradle/libs.versions.toml`
3. `android/core-domain/src/main/kotlin/me/insitu/files/core/domain/` 下全部文件（特别是 `InSituPaths.kt`、`DomainModels.kt`、`StorageContracts.kt`、`SafeFileExecutor.kt`、`ZipSecurityValidator.kt`、`PendingActionStateMachine.kt`、`IndexRepository.kt`、`CoreContracts.kt`）
4. `docs/03_系统详细设计与接口契约.md` 第 1.1、3、6 章（含 `SafeShareUriFactory`、`WorkManager` 拓扑、跨卷原子移动与回收箱）

## 交付清单（全部位于 `android/core-storage/`）
1. `build.gradle.kts`：确认依赖对齐 `libs.versions.toml`（`WorkManager`、`zip4j`、Coroutines、JUnit 5；**严禁引入 `okhttp3` 或任何网络/遥测 SDK**）。
2. `inbox/L0InboxWriter.kt`：替换脚手架实现完整的 Share Sheet 入箱复制器——流式复制 `content://` 到 `Documents/InSitu/收件箱`（临时名 `.insitu_tmp_*` → `fsync` → 冲突自动重命名 `名称 (1).ext` → 剩余空间 < `size * 1.2` 预检拦截不留半成品），不修改源文件。
3. `channel/StorageChannelAdapters.kt`：实现 `L1DirectStorageAdapter`（所有文件访问路径遍历，跳过黑名单与下载残片）、`L2SafStorageAdapter`（`DocumentsContract` 批量查询）、`L3ShizukuReadOnlyAdapter`（P1 只读探测与优雅降级预留，严禁任何写操作）。
4. `scan/StabilityGateImpl.kt`：基于单调时钟实现文件写入稳定防抖（过滤 `.crdownload/.part/.tmp/.!bt/.!qb/.aria2/.xltd` 下载中残片与本地 AI 流式写入中的半成品）。
5. `scan/IncrementalScannerImpl.kt` & `OnDemandRelocatorImpl.kt`：前台 3 秒增量补扫、外部重命名/移动/删除/替换 `active/moved/missing/replaced` 状态自愈（无损继承虚拟分类/标签/收藏/AI 备注）、点击失效路径瞬间按内容指纹/文件名局部即时找回。
6. `executor/SafeFileExecutorImpl.kt`：**全应用唯一物理写入口**：
   - 强校验 `PendingAction` 令牌有效性与有效期 + 源文件快照一致性（大小/mtime/哈希）+ 执行器层独立校验 `protected`（模组/敏感/收藏/系统目录/BT 保种目录）硬拒绝；
   - 同卷原子 `rename`；跨卷「临时名 `.insitu_tmp_<actionId>` 复制 → `fsync` → SHA-256 校验一致 → 原子改名 → 删源」，失败清理临时文件且保留源文件；
   - 原生流式安全 ZIP 解压（调用 `:core-domain` `ZipSecurityValidator` 拦截 Zip-Slip/符号链接/Zip Bomb、支持密码仅内存不落盘、空间 1.1× 预检、冲突重命名不覆盖）；
   - 安全回收箱 `.insitu_recycle` 软删除、7 天保留期管理、原路径恢复（冲突自动重命名不覆盖）与一键 `undo(actionId)`；
   - 写操作后通知 `MediaStore` 刷新；
   - **纯 JVM 核心逻辑尽量拆出 `LocalFileOpsEngine`** 以便无模拟器也能用 JUnit 5 临时目录真实测试跨卷/回滚/解压/回收箱/白名单拒绝！
7. `share/SafeShareUriFactory.kt`：`FileProvider`（`me.insitu.files.fileprovider`）临时只读授权，供 `ACTION_VIEW` / `ACTION_SEND` 跨软件打开与分享。
8. `work/InSituWorkScheduler.kt`：`WorkManager` 约束型周期扫描、OCR 充电空闲批处理与回收箱到期检查（不申请精确闹钟，不注册开机拉起前台服务）。
9. `src/test/kotlin/me/insitu/files/core/storage/SafeFileExecutorUnitTest.kt`：纯 JVM JUnit 5 测试（使用 `@TempDir` 真实读写临时目录）验证：受保护模组硬拒绝、同卷移动与 Undo、跨卷复制校验失败不丢源、Zip-Slip 攻击包 100% 拦截 0 写入、正常 ZIP 解压 SHA-256 一致、回收箱软删除与恢复、外部挪动即时找回。

## 验收自检
- [ ] 仅写入 `android/core-storage/`；
- [ ] 所有接口签名与 `:core-domain` 100% 匹配；
- [ ] 0 `okhttp3` 依赖、0 明文密钥、L3 通道 0 写代码；
- [ ] 未执行任何 Gradle 编译命令。
