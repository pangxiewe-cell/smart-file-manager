# 原位 · InSitu

> **文件不动，秩序自生** · *Files stay. Clarity follows.*

**原位 · InSitu**（全称 InSitu File Steward，包名 `me.insitu.files`）是一款面向 Android 11–15+ 的开源、本地优先（Local-First）智能文件管理应用：用**非破坏性虚拟分类**把散落在手机各处的安装包、压缩包、图片、视频、文档、录音与软件/游戏运行模组整理成清晰可查的逻辑视图，**绝不擅自改动文件的物理路径**。

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg)](LICENSE)
[![Platform: Android 11+](https://img.shields.io/badge/Platform-Android%2011%2B%20(API%2030%2B)-3DDC84.svg)](#快速开始)
[![Local-First](https://img.shields.io/badge/Cloud-Official%20Backend%20Zero-brightgreen.svg)](#四条安全与隐私底线)

---

## English Overview

**InSitu** is an open-source, local-first Android file steward. It builds a **virtual taxonomy** over files scattered across shared storage and app download folders — without ever moving, renaming, or touching their physical paths. It identifies APKs, archives, documents, media, and **software/game mods and runtime resources** (which are automatically protected from cleanup), indexes them with SQLite FTS5 (including 2-character Chinese search), runs on-device OCR via open-source PaddleOCR, and offers optional **BYOK** AI assistance through a single audited gateway. There is **zero official cloud backend, zero account system, zero telemetry, and zero advertising SDK**. Licensed under GPL-3.0-or-later.

---

## 核心特性

当前版本 **`v1.0.0-beta1`（测试第一版）** 已收敛为 **3 大主 Tab（空间 / 助手 / 看板）+ 顶栏齿轮设置页** 的极简形态，去除了冗余操作按钮与刷屏横幅，底层保留非破坏性虚拟分类、安全回收箱与三层隐私防火墙。

| 模块 | 已落地能力（v1.0.0-beta1） |
|---|---|
| **整体形态：3-Tab + 顶栏齿轮设置** | 底部仅保留「空间 / 助手 / 看板」三个主 Tab；BYOK 端点与密钥、Token 预算、隐私防火墙、权限指引、诊断日志与回收箱等设置统一收进**顶栏齿轮设置页**，主界面无冗余操作按钮与刷屏横幅 |
| **「空间」页：7 大性质分类 + 自定义分类文件夹** | **7 大基础性质分类**：文档 / 图片 / 音视频 / 安装包 / 压缩包 / 软件 / 其他（**软件内部私有目录自动聚合折叠**，文件原位不动、物理路径不改）；**用户自定义分类文件夹**：支持记忆备注、文件夹内实时搜索；支持**全机 14,000+ 文件高精准归类与两阶段大模型增强**（本地规则先行、BYOK 大模型按需增强）；支持系统分享/转发**直达自定义文件夹** |
| **「助手」页：开放技能 + 双模式 + 三级权限** | 遵循 **agentskills.io** 开放标准的 **5 大工具技能**（检索、分类管理、文件操作、存储体检、偏好记忆）；支持**「普通对话 / 查询工作」双模式**；提供 **L1 只读 / L2 逻辑自治 / L3 全权自动确认** 三级权限（删改一律走安全回收箱兜底，可撤销）；**Room v3 偏好记忆持久化**与 **Android Keystore 加密存储**；BYOK 零官方云端，保留 Token 日/月硬熔断、首次外发预演与三层隐私防火墙脱敏 |
| **「看板」页：100% 透明存储与空间体检** | 基于 **`StorageStatsManager`** 的全机 **100% 透明存储看板**（已整理文件 + 各应用占用 **Top 25** + 系统与保留 + 剩余可用，**仅用于空间统计，零 `UsageStatsManager` 行为监控**）；内置**全机大文件、精确重复文件、卸载残留、烂尾下载残片**四类体检，支持详情预览、移入回收箱与撤销（Pending Action 两阶段确认 + 可视化预览卡片） |
| **本地检索与下载后治理底座** | SQLite WAL + FTS5 + CJK Bigram 预分词（2 字中文可命中）；纯 JVM 解析 PDF / OOXML / 图片 / ZIP 目录；ZIP 预览与解压（防 Zip-Slip / Zip Bomb）；下载源模板来源标签与残片后缀过滤；`.torrent` Bencode 元数据解析写入 FTS5（未下载先搜索、保种不挪窝） |
| **质量与体量** | **273/273 单元测试通过（39 个测试集）**、**G1–G7 全门禁通过**（含 Android/Kotlin 高发踩坑静态检查）、R8 混淆与资源裁剪后 **Release APK 仅 ~11.1 MB**，**16KB 页对齐全绿** |

> **当前边界（诚实说明）**：端侧离线 **PaddleOCR 真实模型权重**（当前已预留 `OcrEngine` 接口）与 **RAR/7Z 原生解压**、**Shizuku 可选只读增强** 均计划在 **M3（v1.0 正式版）** 交付；`.torrent` 仅做元数据解析，不含 BT 下载/做种功能。

---

## 四条安全与隐私底线

1. **零官方云端（Zero-Backend / Local-First）**：没有官方后端服务器、没有账号登录、没有云托管存储、没有订阅与广告；文件本体、SQLite/FTS5 索引、虚拟分类、标注、对话历史与审计日志 100% 保存在用户手机本地。应用内不内置自动更新后端与静默下载。
2. **零遥测（Zero Telemetry）**：不集成任何统计、广告、崩溃上报、推送或闭源 GMS SDK；全应用只有 `:core-ai` 模块允许依赖 OkHttp 并访问用户显式配置的模型端点（CI 门禁 G1/G2 静态强制）。`QUERY_ALL_PACKAGES` 获取的应用列表仅在本机内存/数据库使用，绝不上传、不导出。
3. **非破坏性优先（Virtual Taxonomy First）**：分类与索引是只读逻辑映射，绝不移动用户文件；模组与运行依赖资源默认锁定保护；任何写操作（移动、重命名、删除、清理、解压写入）必须经过 **Pending Action 两阶段确认 + 可视化预览 + 应用内安全回收箱 + 可追溯操作日志**，回收箱默认保留 7 天且支持撤销。
4. **安全与隐私默认拒绝（Safe & Fail-Closed）**：API Key 仅存于 Android Keystore + Tink（AES-256-GCM）加密存储，明文不落盘、不进日志、不进备份；隐私规则求值异常默认拦截外发；Zip-Slip / Zip Bomb 与符号链接条目在校验器层硬拒绝；`allowBackup=false`、`data_extraction_rules` 禁止备份密钥与隐私数据。

---

## 当前阶段

当前已发布测试第一版 **`v1.0.0-beta1`（`versionName = 1.0.0-beta1`）**，完成 M0 工程底座、M1 数据/解析/存储底座、M2 BYOK 与对话能力及全量体验优化封板，进入真机测试与打磨阶段。

- 设计文档：`docs/01_需求分析说明书_PRD.md`（v1.2）、`docs/02_产品概念设计方案.md`（v1.1）、`docs/03_系统详细设计与接口契约.md`、`docs/04_UI交互规格与设计系统.md` 已定稿。
- 已落地：11 个 Gradle 模块 + `:architecture-test`、4 套开源规则包（`rules/v1/`）、3-Tab（空间 / 助手 / 看板）+ 顶栏齿轮设置页、agentskills.io 5 大工具技能与三级权限、StorageStatsManager 透明存储看板。
- 质量基线：273/273 单元测试通过（39 个测试集）、G1–G7 全门禁通过、R8 后 Release APK ~11.1 MB、16KB 页对齐全绿。
- **下一阶段 M3（v1.0 正式版）**：交付端侧离线 PaddleOCR 真实模型权重、RAR/7Z 原生解压、Shizuku 可选只读增强，详见 `tasks/README.md` 的 M3 规划入口。

---

## 仓库结构

```text
.
├── android/                     # Android 多模块 Gradle 工程（M0 底座）
│   ├── app/                     # 应用入口、Manifest、Share Sheet 收件箱、FileProvider
│   ├── core-domain/             # 纯 Kotlin JVM 领域模型、隐私防火墙、Zip 校验、Bencode、FTS 分词
│   ├── core-data/               # SQLite WAL + FTS5 索引仓储、规则包原子导入
│   ├── core-parser/             # Magic Bytes、PDF/OOXML/图片/压缩包/APK/种子解析
│   ├── core-storage/            # SafeFileExecutor、L0 收件箱、回收箱、分享 URI
│   ├── core-ai/                 # 唯一联网出口 AiGateway（OkHttp 仅允许出现在此模块）
│   ├── core-ui/                 # Material 3 设计令牌与可复用组件
│   ├── feature-classify/        # Tab ① 空间（7 大性质分类 + 自定义分类文件夹）
│   ├── feature-chat/            # Tab ② 助手（agentskills.io 技能 / BYOK 对话）
│   ├── feature-clean/           # Tab ③ 看板（透明存储构成与空间体检）
│   ├── feature-govern/          # 顶栏齿轮设置页承载（BYOK / 隐私 / 权限 / 诊断）
│   └── architecture-test/       # Konsist 架构红线单测（CI 门禁 G1）
├── rules/v1/                    # 内置开源 JSON 规则包 + JSON Schema（v1）
│   ├── download_sources.json    # 下载源模板 / 残片后缀 / 烂尾规则 / 稳定防抖
│   ├── app_signature_rules.json # 模组与依赖资源签名规则
│   ├── privacy_rules.json       # 三层隐私防火墙与脱敏规则
│   ├── residual_rules.json      # 卸载残留「目录↔包名」映射（P1 预留 Schema）
│   └── schemas/                 # 4 套 JSON Schema（Draft 2020-12）
├── tools/                       # 纯 Python 3 标准库校验与基准脚本（零 pip 依赖）
│   ├── check_manifest_and_deps.py  # G2：权限白名单 + 零遥测/okhttp 依赖审计
│   ├── check_secrets.py            # G3：全仓明文密钥扫描
│   ├── check_ux_copy.py            # G4：12 类 UX 严禁词扫描
│   ├── validate_rules.py           # G5：规则包 JSON / 密钥字段 / 绝对路径 / RE2 校验
│   ├── check_16kb_alignment.py     # G6：APK zip 对齐 + ELF PT_LOAD 0x4000（V1/V2/V3）
│   ├── check_android_pitfalls.py   # G7 补充：Android/Kotlin 高发踩坑静态检查与 APK .so 大小写校验
│   └── gen_benchmark_corpus.py     # 10,000 文件确定性基准语料 + ground truth
├── docs/                        # PRD、概念设计、详细设计与接口契约、UI 交互规格
├── tasks/                       # 里程碑任务单
├── .github/workflows/ci.yml     # G1–G7 阻断式 CI 门禁 + 手动云端打包 APK
├── README.md / PRIVACY.md / SECURITY.md / CONTRIBUTING.md / LICENSE
```

---

## 快速开始

### 环境要求

- **JDK 17**（Temurin 推荐）
- **Android SDK**：`platforms;android-35`、`build-tools;35.0.0`、`platform-tools`；自编译原生库需要 **NDK r28+**（`28.0.13004108`）
- **Python 3.10+**（仅标准库，**无需 `pip install`**）
- 可选：Git Bash / WSL（Windows 下运行 shell 步骤）

### 本机 Android Studio 构建

1. 安装 Android Studio（Koala 或更新版本）与 Android SDK 35。
2. 打开仓库中的 `android/` 目录（不要打开仓库根目录），等待 Gradle Wrapper（Gradle 8.10.2）同步完成。
3. 连接 Android 11+ 真机或启动模拟器，点击 **Run** 运行 `:app`。
4. 或使用命令行：

```bash
cd android
./gradlew :core-domain:test :architecture-test:test
./gradlew :app:assembleDebug
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
```

> **Release 签名说明**：发布版本请使用自己的 keystore 签名（不要提交到仓库）。签名配置与校验和说明遵循 NFR-O4 可复现构建要求；每个 GitHub Release 附 APK 的 SHA-256。Windows PowerShell 校验示例：`Get-FileHash .\app-release.apk -Algorithm SHA256`。

### GitHub Actions 云端打包 APK（无需本机 Android 环境）

仓库内置 `.github/workflows/ci.yml`，支持 `workflow_dispatch` 一键云端打包并上传 Artifact：

1. 打开 GitHub 仓库的 **Actions** → **InSitu CI — Red-Line Gates (G1–G7)** → **Run workflow**。
2. `build_type` 选择：
   - `debug`：产出可直接安装到手机的 Debug APK；
   - `release`：产出 Release APK（若仓库 Secrets 配置了 `INSITU_KEYSTORE_BASE64`、`INSITU_KEYSTORE_PASSWORD`、`INSITU_KEY_ALIAS`、`INSITU_KEY_PASSWORD` 则由构建配置签名，否则为未签名 Release APK）；
   - `both`（默认）：同时产出并上传 Debug 与 Release APK。
3. 等待 7 道门禁（G1–G7）全部通过后，在本次运行的 **Artifacts** 区域下载：
   - `insitu-debug-apk`（可直接 `adb install` 或传到手机安装）；
   - `insitu-release-apk`（选择 `release` 或 `both` 时提供）。
4. 可选：填写 `artifact_note`（如 `v0.1.0-m0`）会在 Artifact 名称后追加标识，便于区分版本。

> 任何一道门禁失败都会阻断流程并禁止合并 PR。发布 APK 前请务必通过 **G6 16KB 页对齐门禁**。

### 本地运行 7 道 CI 门禁

```bash
# G2：权限白名单 + 零遥测/okhttp 依赖边界
python3 tools/check_manifest_and_deps.py

# G3：全仓明文密钥扫描
python3 tools/check_secrets.py

# G4：12 类 UX 严禁词扫描（strings.xml + .kt）
python3 tools/check_ux_copy.py

# G5：rules/v1/*.json 规则包校验（大小 / 严格 JSON / 零密钥字段 / 相对路径 / RE2）
python3 tools/validate_rules.py

# G1：Konsist 架构边界
cd android
./gradlew :architecture-test:test

# G7：单元测试 + Debug 构建 + Android 踩坑静态检查（含 Debug APK .so 校验）
./gradlew :core-domain:test testDebugUnitTest assembleDebug
cd ..
python3 tools/check_android_pitfalls.py \
  --apk android/app/build/outputs/apk/debug/app-debug.apk
cd android

# G6：Release APK 16KB 页对齐（V1/V2/V3）
./gradlew :app:assembleRelease
cd ..
python3 tools/check_16kb_alignment.py \
  --apk android/app/build/outputs/apk/release/app-release-unsigned.apk \
  --ocr-optional
python3 tools/check_android_pitfalls.py \
  --apk android/app/build/outputs/apk/release/app-release-unsigned.apk
```

Windows 下若 `python3` 不可用，请将命令中的 `python3` 替换为 `python`（需真实 Python 3 安装）。

### 生成 10,000 文件基准语料

```bash
python3 tools/gen_benchmark_corpus.py \
  --out ./bench_corpus \
  --count 10000 \
  --seed 20261224 \
  --target-size-mb 2048 \
  --include-attack-samples
```

脚本仅使用 Python 3 标准库，确定性生成 7 大类语料（文档与多编码文本、合成图片/模拟发票/身份证校验位、合成 APK 与伪装 APK、压缩包与合法 Bencode 种子、模组资源、音视频头、跨目录重复组/近似文本/烂尾残片/模拟卸载残留目录），并在输出根目录生成 `manifest_ground_truth.json`。生成后可通过 `adb push ./bench_corpus /sdcard/Download/InSituBench/` 推入测试机（`bench_corpus/` 已加入 `.gitignore`）。

---

## 权限说明摘要

完整披露见 [PRIVACY.md](PRIVACY.md)。应用**仅**声明以下 8 项权限（合并后另含 WorkManager 自动引入的 `RECEIVE_BOOT_COMPLETED`）：

| 权限 | 用途（全部仅本地） |
|---|---|
| `MANAGE_EXTERNAL_STORAGE` | L1 常规通道读取共享存储中的用户文件并建立本地索引；需用户在系统设置中手动开启，未授权时降级为 L0 分享收件箱 / L2 SAF |
| `QUERY_ALL_PACKAGES` | 仅本机读取已安装应用的包名与版本号，用于 APK 版本状态比对与卸载残留检测；**绝不上传、不导出** |
| `INTERNET` / `ACCESS_NETWORK_STATE` | 仅用于用户自行配置的 BYOK 模型端点（公网或局域网 Ollama）；未配置时冷启动 0 外发连接 |
| `POST_NOTIFICATIONS` | 回收箱到期提醒与长任务进度（Android 13+ 按需申请，拒绝后不弹窗） |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` | 仅用户显式点击「立即全量索引」时运行数据同步前台服务 |
| `WAKE_LOCK` | 保障用户显式触发的索引/OCR 任务在屏幕熄灭后短时完成 |
| `RECEIVE_BOOT_COMPLETED` | 由 `androidx.work` 自动合并，用于重启后恢复 WorkManager 周期任务；应用不声明任何自建开机广播接收器 |

**明确不申请**：短信、通讯录、定位、麦克风、相机、无障碍、精确闹钟、`REQUEST_INSTALL_PACKAGES`（P0）、悬浮窗、使用情况统计、`READ_MEDIA_IMAGES/VIDEO/AUDIO`。

---

## 卸载后共享目录残留风险说明

在 Android 11+ 上，卸载应用只会清除该应用的私有数据目录；**该应用此前保存在共享存储中的文件（例如 `Download/WeiXin`、`Pictures/WeiXin`、`Android/data/<包名>/` 等）不会被系统自动删除**。这是 Android 共享存储机制的正常行为，并非原位造成的数据残留。

- 本应用自身的数据位于应用私有目录，卸载即清除；但由本应用创建的 **`Documents/InSitu/收件箱` 与 `.insitu_recycle` 回收箱中的用户文件属于共享存储文件**，卸载后可能保留在设备上，请在卸载前通过治理页的「清除收件箱文件」「清空回收箱」或手动删除处理。
- 对于其他已卸载应用留下的共享目录，原位提供只读的卸载残留检测（P1 深度特征库，需本机比对已安装列表），仅给出带置信度与用户资产告警的候选列表，清理必须经过 Pending Action 预览确认并移入回收箱；`Android/data` 目录在 P0 不可读，P1 可选 Shizuku 只读通道，绝不虚标能力。

---

## 贡献与社区

欢迎提交规则包、文档修正与代码改进，请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md) 与 [SECURITY.md](SECURITY.md)。所有贡献默认以 GPL-3.0-or-later 授权。

- 规则包贡献：`rules/v1/*.json` 须通过 `python3 tools/validate_rules.py`（单文件 ≤ 1MB、严格 JSON、零密钥字段、零绝对路径、唯一 ID、RE2/J 兼容正则）。
- 提交 PR 前请在本地跑通 7 道门禁；CI 会再次强制校验。
- 安全问题请按 [SECURITY.md](SECURITY.md) 私下报告，不要在公开 Issue 中披露可利用细节或真实密钥。

---

## 开源协议

本项目以 **GNU General Public License v3.0 or later（GPL-3.0-or-later）** 发布，与 F-Droid 分发兼容。完整条款见 [LICENSE](LICENSE)。第三方依赖许可证清单在应用「关于 · 开源许可」页与仓库文档中公开；所引入第三方库的许可证均与 GPL-3.0 兼容。

---

## 文档索引

| 文档 | 内容 |
|---|---|
| [`docs/00_项目重启简报与现状审计.md`](docs/00_项目重启简报与现状审计.md) | 原桌面原型审计与 Android 转型约束 |
| [`docs/01_需求分析说明书_PRD.md`](docs/01_需求分析说明书_PRD.md) | PRD v1.2：用户画像、功能需求 FR、非功能需求 NFR、验收标准 |
| [`docs/02_产品概念设计方案.md`](docs/02_产品概念设计方案.md) | 概念设计方案 v1.1：产品心智、信息架构、关键流程 |
| [`docs/03_系统详细设计与接口契约.md`](docs/03_系统详细设计与接口契约.md) | 多模块架构、依赖边界、SQLite/FTS5 DDL、接口契约、规则 Schema、平台适配、16KB、CI 与基准语料规格 |
| [`docs/04_UI交互规格与设计系统.md`](docs/04_UI交互规格与设计系统.md) | Material 3 设计令牌、组件规格、4 大主 Tab 交互、首次引导、UX Writing 规范、无障碍与国际化 |
| [`rules/README.md`](rules/README.md) | 规则包社区贡献指南与 Schema 说明 |
| [`PRIVACY.md`](PRIVACY.md) | 数据流、权限透明披露与三层隐私防火墙说明 |
| [`SECURITY.md`](SECURITY.md) | 漏洞披露流程与安全模型（Zip-Slip / Keystore / 隐私隔离） |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | 贡献流程、7 道门禁本地运行方式与编码规范 |
