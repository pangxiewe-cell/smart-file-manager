# TASK-07D：M1 小米真机首测 4 项问题闭环修复任务单

> **来源**：老板 2026-12-25 14:48 小米真机实测 `app-debug.apk` 反馈。
> **目标**：逐条根治全部 4 项真机体验与功能 Bug，产出可直接覆盖安装的 M1-fix2 `app-debug.apk`，并通过全部单测与 G1–G6 门禁。

---

## 问题清单与根治要求

### 问题 1 & 问题 2：扫描按钮失效、扫描卡住推进不了、缺少自动弹窗请求授权
**真机现象**：
1. 分类页的「开始本地扫描」按钮点击无效。
2. 清理页的「开启本地扫描」按钮点击后，切回分类页显示正在自动扫描但一直推进不了，疑似没有文件访问权限；老板明确要求：**使用任何需要授权的功能时，自动弹出/跳转系统请求授权**。

**必须查明并根治**：
1. **逐行排查按钮回调**：
   - 检查 `ClassifyTabScreen.kt`、`ClassifyUiState.kt`、`CleanTabScreen.kt`、`CleanUiState.kt`、`M1AppCoordinator.kt`、`MainActivity.kt`：确认「分类页开始本地扫描」「立即补扫」「下拉刷新」「清理页开始扫描」「扩大授权范围」「按物理目录浏览」「APK 版本比对」全部真实绑定到有效回调，不允许空实现或静默 return。
2. **统一自动授权门卫（按需自动拉起系统授权）**：
   - 当用户触发任何需要存储权限的功能（如开始本地扫描、立即补扫、进入物理目录浏览等）且 `Environment.isExternalStorageManager() == false` 时：
     - **立即自动拉起系统授权页**：`Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))`（若设备不支持则 fallback 到 `Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION`）。
     - 若处于 Android 13+（API 33+）且启动前台扫描服务需要通知权限（`POST_NOTIFICATIONS`），同时通过 `ActivityResultLauncher` 请求通知权限（拒绝也不阻塞扫描本身）。
     - 在 `MainActivity.onResume()` 中检测权限状态变化：若用户刚从系统设置授予了「所有文件访问」返回，**自动续接先前待执行的扫描并立即刷新 UI 权限态**！
   - 若用户未授 L1 权限但仍点「扫描收件箱」或取消了授权返回：**绝对不能卡死在「扫描中」**，必须扫描 L0 收件箱目录后立刻正常结束扫描、把 `isScanning` 复位为 `false`、给出清晰状态（例如已扫描收件箱 N 项，或提示未获全部文件访问权限）。
3. **修复扫描“卡住推进不了”的真实根因**：
   - 仔细检查 `FullIndexForegroundService.kt`、`IncrementalScannerImpl.kt`、`StorageChannelAdapters.kt`、`InSituCoreModule.kt`、`M1AppCoordinator.kt`：
     - 确认前台扫描服务/协程是否在扫描 L1 根目录（`Environment.getExternalStorageDirectory()`）时真正遍历了主流共享目录（`Download`、`Documents`、`DCIM`、`Pictures`、`Movies`、`Music`、`Android/media`、主流网盘/下载目录等）且**有实时进度回调更新到 UI（已扫描数量 / 当前阶段 / 最终完成态）**；
     - 确认单文件权限异常/IO 异常不会中断整次扫描，也不会让 `isScanning` 永远停在 `true`（用 `try { ... } finally { isScanning = false }` 兜底！）；
     - 确认扫描不需要漫长等待：对于 L1 全盘扫描，优先扫描用户高频目录并分批落库刷新 UI（每批例如 50–100 个文件立刻刷新分类宫格计数，让用户在几秒内就能看到文件源源不断进来！）。

---

### 问题 3：分类必须以「文件性质自动分类」为核心，而非按固定来源分类
**真机现象**：老板反馈「分类希望能够自动根据文件性质分类，而不是按现在固定来源分类」。

**必须查明并根治**：
1. **扫描入库链路必须真正跑「文件性质识别 + 自动分类引擎」**：
   - 检查 `IncrementalScannerImpl.kt`、`M1AppCoordinator.kt`、`FullIndexForegroundService.kt`：
     - 每个被扫描/入箱的文件都必须经过真实 `MagicBytesFileProbe`（读取文件头魔数防伪装）→ 对 ZIP/APK/Torrent 触发轻量结构/头探测（`ZipArchiveReader` 检查内部 `pack.mcmeta` / `fabric.mod.json` / `mods.toml` / `AndroidManifest.xml` 等模组/安装包特征；`ApkManifestParser` 识别 APK/APKS/XAPK；`TorrentFileAdapter` 识别 `.torrent`）→ 调用 `VirtualClassificationEngine`（结合内置 `app_signature_rules` 规则包）自动判定真实 **8 大文件性质分类**（应用安装包、压缩包、图片、视频、文档、软件与游戏模组及运行资源、音频、其他）并写入 `virtual_classifications` 与 `files_fts`！
     - 绝不能只靠目录名硬编码分类，也不能把大部分文件全扔进「其他」或只按来源分组！
2. **优化分类首页视觉层级（突出性质自动分类，弱化固定来源）**：
   - 在 `ClassifyTabScreen.kt` 中：
     - **第一视觉主角**必须是 **8 大文件性质智能分类宫格**（应用安装包、压缩包、图片、视频、文档、软件与游戏模组及运行资源、音频、其他），直接放在顶部搜索栏与索引状态条下方；
     - 将「按来源筛选（微信 / QQ / 网盘等）」降级为**次要可折叠/底部或分类详情内的二次筛选条件**，不再抢占分类首页最顶部的核心位置；同时在分类标题/副标题清晰体现「按文件性质自动归类 · 原位不挪动」。

---

### 问题 4：QQ「用其他应用打开」无原位入口 + 文件夹分享到原位耗时长且收件箱/搜索均查不到
**真机现象**：
1. QQ 内部传输的文件点「用其他应用打开」时，系统面板里**没有**「原位 · InSitu」卡片。
2. 从系统文件夹「分享」到原位时，耗时很长，且完成后**收件箱与搜索均搜不到**。

**必须查明并根治**：
1. **补齐 `ACTION_VIEW` 入口（让 QQ / 微信「用其他应用打开」出现原位卡片）**：
   - 检查 `android/app/src/main/AndroidManifest.xml` 中 `ShareInboxActivity`：
     - 除现有的 `ACTION_SEND` / `ACTION_SEND_MULTIPLE` 外，补齐 `ACTION_VIEW` intent-filter（`category DEFAULT`、`mimeType="*/*"`、`scheme="content"` 与 `scheme="file"`），标签清晰（如「原位 · 存入收件箱」或复用主标），使 QQ/微信/系统文件管理的「用其他应用打开」都能直接看到并选择「原位 · InSitu」！
   - 在 `ShareInboxActivity.kt` 中正确兼容处理 `Intent.ACTION_VIEW`（从 `intent.data` 读取 URI）以及 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`（兼容 `EXTRA_STREAM` 与 `clipData`）。
   - 注意：严禁新增 `AndroidManifest.xml` 权限（仍严格保持在 `allowed-permissions.txt` 9 项白名单内）！
2. **根治「分享耗时长 + 收件箱和搜索均搜不到」的真实 Bug**：
   - **逐行追查分享入箱与索引闭环**：
     - 检查 `ShareInboxActivity.kt`、`L0InboxWriter.kt`、`InSituCoreModule.kt`、`IndexStore.kt`、`M1AppCoordinator.kt`：
     - 为什么慢？检查是否在主线程阻塞、是否同步初始化了沉重依赖、或者用无缓冲单字节拷贝 / 重复读流计算多个哈希。必须使用 64KB 缓冲流单遍边拷贝边计算轻量指纹（或先快速落盘入库，大文件耗时哈希后台异步补算），确保普通文件 < 500ms 完成入箱并立即弹 Toast 返回！
     - 为什么「收件箱和搜索均搜不到」？重点核对以下 4 处常见断链：
       1. `ShareInboxActivity` 调用 `L0InboxWriter` 写入物理文件后，**是否真的把该文件写入了 `IndexRepository`（`files` 表 + `virtual_classifications` 表 + `files_fts` 虚表）**？如果只写了物理文件没写 DB，收件箱与 FTS 搜索必然查不到！
       2. `L0InboxWriter` 写入的目录路径 与 `L0InboxReadOnlyAdapter` 扫描的目录路径、以及 `M1AppCoordinator` 过滤「收件箱」的条件（`source_id` / `source_channel` / `source_badge` / `path`）是否 100% 统一对齐！
       3. `files_fts` 写入与 `searchFts` 查询：确认中文文件名与普通文件名（如 `测试.pdf`、`合同`、`qq文件`）经 `CjkBigramTokenizer` 分词入库后，搜任意子串/文件名都能精准命中！（**请补一个 JUnit 5 单测直接验证：入箱一个中文文件 -> 收件箱列表可见 + 按性质分类可见 + FTS 搜索命中！**）
       4. `MainActivity.onResume()` 切回原位时是否触发 `M1AppCoordinator.refresh()` 立刻拉取最新 DB 数据刷新界面！

---

## 允许修改范围与绝对红线
- 允许修改：`android/app/`、`android/core-storage/`、`android/core-data/`、`android/core-ui/`、`android/feature-classify/`、`android/feature-clean/`（如需修 FTS/分类协作逻辑可改相关实现，**绝不破坏 `core-domain` 接口与现有单测**）。
- 绝对红线：
  1. 严禁新增 `AndroidManifest.xml` 权限（守住 G2 白名单）。
  2. 严禁在非 `:core-ai` 模块引入 `okhttp3` 或任何网络请求（守住 G1/G2）。
  3. 严禁在 `:core-storage` 白名单外调用物理写删 API（守住 G1）。
  4. 全部新增文案双语资源化（zh-CN + en-US）且 0 命中 `tools/check_ux_copy.py` 禁用词（守住 G4）。
  5. **严禁直接运行 `gradlew`**！所有 Gradle 编译/测试/打包必须通过：
     `powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\safe_local_build.ps1 ... -MaxCores 10`

## 验收与汇报要求
全部修复并补齐回归单测后，依次执行：
1. `powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\safe_local_build.ps1 :app:assembleDebug :architecture-test:test :core-domain:test :core-data:testDebugUnitTest :core-parser:testDebugUnitTest :core-storage:testDebugUnitTest -MaxCores 10`
2. 核验 `android/app/build/outputs/apk/debug/app-debug.apk` 内存在精确大小写的 `lib/arm64-v8a/libsqliteJni.so`。
3. 用 `D:\aab\python.exe` 跑完全套 G2–G6 门禁（`check_manifest_and_deps.py`、`check_secrets.py`、`check_ux_copy.py`、`validate_rules.py`、`check_16kb_alignment.py --apk android\app\build\outputs\apk\debug\app-debug.apk --skip-zipalign --ocr-optional`）。

完成后按「4 个问题的真实根因 + 修复清单 + 新增回归单测 + APK 路径大小 + 全套测试与 G1–G6 结果」简明汇报。
