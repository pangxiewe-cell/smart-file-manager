# TASK-07B2：M1 最终实景接线、Debug APK 打包与 G1–G6 门禁校验

> **定位**：M1（P0 本地闭环 Alpha）最后 5% 收尾任务。可由 WorkBuddy 桌面客户端（选择 `Hy4.1 flash · 0.00x`）直接执行，无需切换代理节点。

## 1. 当前进度
- `:core-domain`（30/30）、`:core-parser`（8/8）、`:core-data`（24/24）、`:core-storage`（26/26）全部跑绿。
- `:core-ui`、`:feature-classify`、`:feature-clean` 编译通过且 G4 0 违规。
- `:app` 已完成 `di/InSituCoreModule.kt`、`share/ShareInboxActivity.kt`、`index/FullIndexForegroundService.kt`、`InSituApplication.kt` 与离线 `assets/rules/v1/`。

## 2. 本任务必做清单（仅限修改 `android/app/`）

1. **修复 1 行缺失导入**：
   - 打开 `android/app/src/main/kotlin/me/insitu/files/di/InSituCoreModule.kt`，补上 `import dagger.multibindings.IntoSet`（并排查其他可能缺失的 import）。
2. **新建 `android/app/src/main/kotlin/me/insitu/files/ui/M1AppCoordinator.kt` 并接入 `MainActivity.kt`**：
   - 先阅读真实签名：`InSituCoreModule.kt`、`MainActivity.kt`、`android/feature-classify/.../ClassifyUiState.kt` & `ClassifyTabScreen.kt`、`android/feature-clean/.../CleanUiState.kt` & `CleanTabScreen.kt`。
   - `@Inject` 注入 `IndexRepository`、`IncrementalScanner`、`OnDemandRelocator`、`SafeFileExecutor`、`ArchiveReader`、`TorrentFileAdapter`、`ApkManifestParser`、`SafeShareUriFactory` 等，暴露 `StateFlow<ClassifyUiState>`、`StateFlow<CleanUiState>` 及对应 `ClassifyActions`、`CleanActions`。
   - **分类页实景接线**：8 类统计/列表、本地 FTS 搜索、下拉补扫与前台全量扫描、多副本展开与一键去重进 PendingAction、外部挪动即时找回、ZIP/Torrent 预览、APK 版本比对、SafeShareUriFactory 系统分享/打开、10 秒 Undo。
   - **清理页实景接线**：存储构成统计、模组/敏感保护数、7 类规则候选（**全部默认不勾选**）、烂尾下载残片天数滑块、PendingAction 两阶段预览执行、安全回收箱恢复与二次彻底删除、审计日志 24 小时撤销。
   - **空态与权限兜底**：首次空库或仅 L0 收件箱权限下平滑进入 S1/S2 态，不崩、不弹窗轰炸、零联网。
   - 在 `MainActivity.kt` 中注入 `M1AppCoordinator`，将真实 `state` 与 `actions` 传入 `ClassifyTabScreen` 和 `CleanTabScreen`，并在启动时触发一次轻量本地索引刷新。
3. **限流编译与打包（严禁直接运行 `gradlew`！）**：
   - 必须且只能通过 ≤75% 限流脚本执行：
     ```powershell
     powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\safe_local_build.ps1 :app:assembleDebug :architecture-test:test -MaxCores 10
     ```
   - 若有 Hilt/KSP/Kotlin/资源编译错误，在 `android/app/` 内闭环修复并重跑上述命令，直至 `BUILD SUCCESSFUL` 且产出 `android/app/build/outputs/apk/debug/app-debug.apk`。
4. **全套 G2–G6 门禁校验（使用 `D:\aab\python.exe`）**：
   ```powershell
   D:\aab\python.exe tools\check_manifest_and_deps.py
   D:\aab\python.exe tools\check_secrets.py
   D:\aab\python.exe tools\check_ux_copy.py
   D:\aab\python.exe tools\validate_rules.py
   D:\aab\python.exe tools\check_16kb_alignment.py android\app\build\outputs\apk\debug\app-debug.apk
   ```
   若 G1–G6 任一门禁不通过，在 `android/app/` 内修复并重跑至全绿。

## 3. 绝对红线
- 严禁修改 `android/core-domain/` 或其他非 `app/` 模块。
- 严禁新增 `AndroidManifest.xml` 权限（守住 `allowed-permissions.txt` 9 项白名单）。
- 严禁在 `app/` 引入 `okhttp3` 或调用任何物理文件破坏性写删 API（`.delete(` / `.renameTo(` / `FileOutputStream(` / `Files.move/copy/delete`）。
- 全部新增可见文案须资源化至 `res/values/strings.xml` 与 `res/values-en-rUS/strings.xml`，0 命中 `tools/check_ux_copy.py` 禁用词。
- 严禁直接执行 `gradlew`，所有 Gradle 命令必须经 `tools/safe_local_build.ps1` 且 `-MaxCores <= 12`。

## 4. 汇报格式
完成后请简明回报：
1. 生成/修改文件清单；
2. `app-debug.apk` 路径与体积；
3. G1–G6 每一项门禁的 PASS/FAIL 与核心数字。
