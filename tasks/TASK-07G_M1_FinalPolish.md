# TASK-07G：M1 终极体验打磨与核心算法纠偏（按新 0 噪音自测审查标准执行）

> **目标**：一次彻底根治 2026-12-26 小米真机复测暴露的 4 大体验硬伤（扫描范围窄、分类错误、无法预览、卡片大且按钮多），并严格通过 **G1–G7 门禁 + 40 条分类黄金集 + 真 SQLite 跨层单测 + 异模型差量 Code Review + Compose 本地预览看图** 后交付 M1 终版 APK。

---

## 一、分工与边界（零文件重叠，全走 `0.00x` 免费模型）

### 子任务 A（`deepseek-v4.1-flash` 0.00x，仅限修改 `android/core-data/`、`android/core-parser/`、`android/core-storage/`，严禁运行 gradle）
1. **全机 `/storage/emulated/0` 扫描**（`DefaultScanSources.kt` + `StorageChannelAdapters.kt`）：
   - 获得 L1 `allFilesAccess` 时，以 `/storage/emulated/0` 整盘根注册唯一全机源 `sourceId = "l1_full_storage"`（`maxDepth = 16`，名称「全机存储」），同时停用/去重旧的碎片预设源避免同一文件双扫；
   - `L1DirectStorageAdapter` 遍历时精准跳过系统硬墙与垃圾缓存：`Android/data`、`Android/obb`、`.thumbnails`、`.insitu_recycle`、`.insitu_tmp`、`.Trash*`、`lost+found`、各级 `cache`/`code_cache`/`.cache`/`tmp`、`0` 字节 `.nomedia` 占位；
   - 按路径特征自动推导精准 `sourceTag`（`Download/WeiXin` → `WECHAT`、`QQfile_recv`/`Download/QQ` → `QQ`、`BaiduNetdisk` → `BAIDU_NETDISK`、`Quark` → `QUARK`、`AliYunPan` → `ALI_YUN_PAN`、`ThunderDownload` → `THUNDER`、`123pan` → `PAN_123`、`Screenshots` → `SCREENSHOT`、`DCIM/Camera` → `CAMERA`、`sound_recorder`/`Recordings` → `RECORDER`、`Download` → `DOWNLOAD` 等），保留来源筛选能力。
2. **分类算法 100% 纠偏 + 全格式覆盖**：
   - 修复 `BuiltInModSignatureRules.kt:27` 解析 `magic_signatures` 的错层代码（`match.array("magic_signatures").firstOrNull()?.str("hex")`）；
   - 升级 `MagicBytesFileProbe.kt` 与 `FileNatureAnalyzer.kt`：
     - ISO BMFF `ftyp` 品牌补齐 `heic`/`heix`/`hevc`/`mif1`/`msf1`/`avif` → `PrimaryCategory.IMAGE`；`3gp4`/`3gp5`/`qt  ` → `VIDEO`；`M4A `/`M4B ` → `AUDIO`；
     - 完整覆盖真实安卓移动端后缀（即使魔数未命中或文本无头也能准确归类）：
       - **IMAGE**: `jpg,jpeg,png,webp,gif,bmp,heic,heif,avif,dng,raw,cr2,nef,arw,svg,ico,tif,tiff`
       - **VIDEO**: `mp4,m4v,mkv,mov,avi,wmv,flv,webm,3gp,3g2,ts,m2ts,rmvb,rm,mpg,mpeg,vob,f4v`
       - **AUDIO**: `mp3,m4a,aac,wav,flac,ogg,opus,amr,awb,wma,ape,mid,midi,aiff,caf,m4b`
       - **DOCUMENT**: `pdf,doc,docx,xls,xlsx,ppt,pptx,wps,et,dps,txt,md,markdown,rtf,epub,mobi,azw3,csv,tsv,json,jsonl,xml,yaml,yml,html,htm,log,ini,cfg,conf,properties,srt,vtt,kt,kts,java,py,js,ts,tsx,jsx,c,cpp,h,hpp,go,rs,sql,sh,bat,ps1`
       - **ARCHIVE**: `zip,rar,7z,tar,gz,tgz,bz2,xz,zst,iso,cab,lz4,cbr,cbz,torrent`
       - **APK**: `apk,apks,xapk,apkm`
       - **MOD_RESOURCE**: 仅真实模组/依赖资源（`.so/.dex/.jar/.mcpack/.mcaddon/.mcworld/.gguf/.onnx/.tflite/.safetensors/.ttf/.otf/.ttc/.pak/.obb` 或 ZIP 含 `pack.mcmeta`/`fabric.mod.json`/`mods.toml`/`mcmod.info` 等），绝不误把普通图片/视频/文档判成模组！
   - 在 `InSituDaos.kt`（`FileDao`）新增按 `primary_category` 分页联查 `listVisibleByCategory(categoryWire: String, limit: Int, offset: Int)`（以及 `VirtualCategoryWire.fromWire(raw: String?)` 大小写不敏感工具），支持 7,400+ 文件按分类直查 SQL 不漏项！
3. **修复 `SafeShareUriFactory.kt`（根治“无法预览”核心 Bug + 零拷贝秒开）**：
   - `buildViewIntent()` 改为 **`setDataAndType(uri, target.mimeType)`**（严禁分开写 `data =` 和 `type =`！）；
   - 补全 `guessMimeType()` 覆盖图片/视频/音频/文档/压缩包/APK 全格式；
   - L1 物理文件优先直接尝试 `FileProvider.getUriForFile(context, authority, sourceFile)` **零复制秒开**，仅当 `FileProvider` 不支持该路径时才回退 `stagingStore.stage(...)`！
4. **新增 2 套硬核测试（0 噪音、必过）**：
   - **40 条安卓全格式分类黄金单测**（`ClassificationGoldenBenchmarkTest.kt`，JUnit 5 `@ParameterizedTest`，覆盖小米拍照/录音/办公/视频/压缩包/APK/真模组 ZIP vs 含 `manifest.json` 普通 ZIP/伪装扩展名等 40 条用例，断言 **40/40 100% 命中**）；
   - **真 SQLite 跨层分类聚合与按类查询测试**（`core-data`）：写入全部 8 类文件（小写 wire）→ 验证 `aggregateByPrimaryCategory()`、`listVisibleByCategory()` 与大小写不敏感映射 100% 一致；
   - 补充 `SafeShareUriFactory` `guessMimeType` 与零拷贝逻辑单测。

---

### 子任务 B（`kimi-k3.2-flash` 0.00x，仅限修改 `android/core-ui/`、`android/feature-classify/`、`android/feature-clean/`，严禁运行 gradle）
1. **极简清爽 3 行 `FileItemCard` 重构（严格视觉预算！）**：
   - **硬约束**：列表卡片高度 **~72–80dp**（一屏可看 7–8 个文件），卡片外按钮 **最多 1 个（右侧 `⋮` `Icons.Default.MoreVert`，48dp 触控区）**，彻底移除原先的“真实路径+复制路径整行”、“灰色大路径框”和底部一排 4 个文字按钮！
   - **3 行结构**：
     - 左侧：`40.dp` 圆角图标；对于图片类型文件，用零依赖异步 `LocalImageThumbnail`（`BitmapFactory` `inSampleSize` + 内存 `LruCache` on `Dispatchers.IO`）平滑显示真实缩略图，失败回退图片图标；
     - 第 1 行：文件名（`titleSmall` / 15sp 半粗，单行省略）；
     - 第 2 行：精简真实路径（11–12sp 等宽单行 `MiddleEllipsis`，淡色 `onSurfaceVariant`，保持“原位可见”且零冗余）；
     - 第 3 行：`大小 · 日期` + 仅在需要时同行展示 1–2 个极短徽标（`模组保护` / `3 处副本` / `仅本地` / `旧版 APK`）；
     - 右侧：多选态显示 `Checkbox`，常态只显示 **1 个 `⋮` 图标按钮**！
   - **点击 `⋮` 弹出 `FileActionBottomSheet`**：展示完整物理路径 +「复制路径」+ 清晰菜单项（预览 / 用其他应用打开 / 分享 / 显式移动到 / 解压 / 版本比对 / 查看保护依据 / 展开多副本与一键去重 / 移入回收箱）。
   - **保持 `FileItemCard(...)` 公开参数向后兼容**；新增 `@Preview(showBackground = true) fun FileItemCardSlimPreview()`（含 3 张典型文件卡：图片、文档、带 3 副本的模组压缩包），供 `compose-preview` 本地渲染验收！
2. **新增内置轻量预览组件（`:core-ui`）**：
   - `ImagePreviewDialog(data: ImagePreviewData, onOpenWith, onShare, onDismiss)`：深色全屏看图弹窗，异步解码高清图（限最大边 2048px 防 OOM），支持双指缩放/双击还原，底部 3 按钮（用其他应用打开 / 分享 / 关闭）；
   - `TextPreviewSheet(data: TextPreviewData, onCopyAll, onOpenWith, onShare, onDismiss)`：纯文本/Markdown/JSON/代码/日志只读阅读器 BottomSheet（等宽可滚动，支持复制全部 / 用其他应用打开 / 分享）。
3. **接入 `ClassifyUiState` / `ClassifyTabScreen` / `CleanTabScreen`**：
   - `ClassifyUiState` 新增可选 `imagePreview: ImagePreviewData? = null`、`textPreview: TextPreviewData? = null`；`ClassifyActions` 新增带默认空实现的 `onDismissImagePreview()`、`onDismissTextPreview()`；
   - 在 `ClassifyTabScreen` 渲染 `ImagePreviewDialog` 与 `TextPreviewSheet`；确保所有 `LazyColumn` 带 `key` 与 `contentType`；
   - 全部新增文案双语资源化（zh-CN + en-US），0 命中 `tools/check_ux_copy.py` 禁用词，0 Konsist 违规 API。

---

### 子任务 C（`deepseek-v4.1-flash` 或 `kimi-k3.2-flash` 完成 `android/app/` 接线，然后由**异模型 `hy4.1-flash`** 专职做差量 Code Review + 10 核限流打包与 G1–G7 总验）
1. **`android/app/` 接线**：
   - `M1AppCoordinator.kt`：
     - **彻底消灭 `VirtualCategory.valueOf(`**，全部替换为大小写不敏感 `VirtualCategoryWire.fromWire(...)`（包括卡片映射、`buildCategoryTiles`、`buildStorageOverview`）；
     - 进入分类详情时优先按分类直查 SQL `listVisibleByCategory`，确保 7,400+ 文件零漏显；
     - **彻底消灭 `onFileClick` 的 `else -> Unit`**：图片 → `ImagePreviewDialog`；文本/代码/JSON/MD/CSV/日志 → 读取前 128KB 打开 `TextPreviewSheet`；ZIP/Torrent → `ArchivePreviewSheet`；APK → `ApkCompareCard`；视频/音频/PDF/Office/其他 → 零拷贝 `openOrShare(file, share = false)`（使用已修复的 `setDataAndType`）；
     - 扫描结束写入一条 `INFO [SCAN] category summary: APK=..., ARCHIVE=..., IMAGE=..., VIDEO=..., DOCUMENT=..., MOD=..., AUDIO=..., OTHER=...` 到 `InSituDiagLog`。
   - `res/xml/file_paths.xml`：新增 `<external-path name="external_root" path="." />` 支持 L1 已授权文件零拷贝生成 `FileProvider` URI；
   - `InSituApplication.kt`：`if (BuildConfig.DEBUG)` 开启轻量 `StrictMode`（`penaltyLog` + 写入 `InSituDiagLog.warn("STRICT", ...)`，绝不 `penaltyDeath` 闪退用户）。
2. **专职异模型审查 + 10 核限流全量验测（`hy4.1-flash` 0.00x）**：
   - 先跑全量构建与单测：`safe_local_build.ps1 :app:assembleDebug :architecture-test:test :core-domain:test :core-data:testDebugUnitTest :core-parser:testDebugUnitTest :core-storage:testDebugUnitTest -MaxCores 10`；
   - 跑全套 **G1–G7 门禁**（含新 `tools/check_android_pitfalls.py --apk android\app\build\outputs\apk\debug\app-debug.apk`）；
   - 全绿后只针对本次修改的关键文件做 1 轮差量 Code Review（确认 0 P0 缺陷），最后通过 `compose-preview` 渲染 `FileItemCardSlimPreview` 核验卡片紧凑美观后交付老板复测！
