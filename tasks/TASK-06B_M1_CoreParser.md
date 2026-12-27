# TASK-06B：M1 本地闭环 — `:core-parser` 多模态端侧解析引擎

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI（`--model hy4.1-flash`，`0.00x` 免费）
- **独占写入目录**：仅限 `android/core-parser/`（严禁改动 `:core-domain`、`:core-data`、`:core-storage` 及其他目录）
- **功耗红线**：**严禁自己执行 `gradlew` / `gradle` 编译或测试命令**（写完代码并人工逐行核对与 `:core-domain` 接口、包名、类型 100% 匹配即可，由项目总负责人统一按 ≤ 75% 限流顺序编译验证！）

## 执行前必读
1. `CODEBUDDY.md`
2. `android/core-parser/build.gradle.kts`、`android/gradle/libs.versions.toml`
3. `android/core-domain/src/main/kotlin/me/insitu/files/core/domain/` 下全部文件（特别是 `DomainModels.kt`、`ParserContracts.kt`、`BencodeParser.kt`、`OoxmlExtractor.kt`、`TorrentParser.kt`、`VirtualClassifierEngine.kt`、`CoreContracts.kt`）
4. `docs/03_系统详细设计与接口契约.md` 第 1.1、3、6 章

## 交付清单（全部位于 `android/core-parser/`）
1. `build.gradle.kts`：确认依赖对齐 `libs.versions.toml`（`pdfbox-android`、`zip4j`、Coroutines、JUnit 5；**严禁引入 Apache POI、`okhttp3` 或闭源 GMS ML Kit**）。
2. `probe/MagicBytesFileProbe.kt`：实现 `FileProbe`，流式读取前 512 字节 Magic Bytes 还原真实格式（ZIP/APK/JAR/RAR4/RAR5/7Z/TAR/GZIP/PDF/PNG/JPEG/WEBP/GIF/MP4/ELF/GGUF/ONNX/TTF/OTF），检测伪装扩展名。
3. `text/TextAndCodeExtractor.kt`：纯文本/代码/Markdown/JSON/YAML/CSV/日志提取，自动编码探测（UTF-8/UTF-8 BOM/UTF-16 LE/BE/GBK/GB18030），1MB 截断标记，NUL 字节二进制伪装拦截。
4. `office/AndroidOoxmlExtractor.kt`：复用 `:core-domain` 的 `OoxmlExtractor`（纯 Kotlin `ZipInputStream + XmlPullParser` 提取 DOCX/XLSX/PPTX，零 `java.awt` 依赖，加密与损坏优雅降级）。
5. `pdf/PdfTextExtractor.kt`：基于 PDFBox-Android 提取文本层、保留页码分段（`content_segments`）、检测加密与扫描版 `needs_ocr`（平均每页有效字符 < 50）、100 页/200MB 防 OOM 上限。
6. `apk/ApkManifestParser.kt`：解析 `.apk` / `.apks` / `.xapk` 包头元数据（应用名、包名、`versionName`/`versionCode`、`minSdk`、分包标记），并封装与本机 `PackageManager`（`QUERY_ALL_PACKAGES`）的本地安装状态比对（未安装/已安装同版/旧版/比已安装更新/无法比对，绝不外发应用列表）。
7. `archive/ZipArchiveReader.kt`：基于 ZIP4J 流式读取 Central Directory（支持 ZIP64、UTF-8/GBK 文件名回退），输出内部目录树与 FTS 内部文件名索引；自动提取模组特征清单（`pack.mcmeta`/`fabric.mod.json`/`quilt.mod.json`/`modinfo`/`AndroidManifest.xml`/`manifest.json`）；支持单个内部文本/图片流式只读预览（不落盘）。
8. `torrent/TorrentFileAdapter.kt`：复用 `:core-domain` 的 `BencodeParser`/`TorrentParser` 从本地 `.torrent` 文件提取种子名、内部文件列表与总大小，**严禁解析/暴露 tracker announce URL，严禁联网**。
9. `media/MediaMetadataProbe.kt`：图片尺寸/EXIF 解析（GPS 强制本地隔离，默认剥离不参与检索/外发）；音视频头时长/分辨率/编码提取（不整文件读内存）。
10. `ocr/PaddleOcrEngineAdapter.kt`：实现 `:core-domain` 的 `OcrEngine` 接口，含模型就绪检测、50MP 超大图等比缩放到 ≤ 4096px、长截图切片重叠合并去重、模型未就绪优雅降级 `ocr_unavailable`（M1 先提供清晰的模型状态机与可插拔 JNI/ONNX 推理调用边界）。
11. `src/test/kotlin/me/insitu/files/core/parser/ParserModuleUnitTest.kt`：纯 JVM JUnit 5 单元测试覆盖 Magic Bytes 伪装识别、多编码中文文本探测、ZIP Central Directory 与模组清单提取、`.torrent` Bencode 适配、纯 Kotlin OOXML 提取。

## 验收自检
- [ ] 仅写入 `android/core-parser/`；
- [ ] 所有接口签名与 `:core-domain` 100% 匹配；
- [ ] 0 Apache POI、0 `okhttp3`、0 联网代码、0 明文密钥；
- [ ] 未执行任何 Gradle 编译命令。
