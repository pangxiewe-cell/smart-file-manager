# 原位 · InSitu — Android 研发插件/技能/工作流全景调研与完整自测及代码审查体系方案

| 项目 | 内容 |
|---|---|
| 文档编号 | INSITU-QA-005 |
| 版本 | v1.0 |
| 日期 | 2026-12-26 |
| 适用项目 | 原位 · InSitu（`me.insitu.files`，Kotlin + Jetpack Compose + Room 2.7 + BundledSQLiteDriver，Android 11–15+） |
| 调研规模 | **60 项**经联网核实的主流 Android / Kotlin / Compose / 安全 / 文件识别 / AI 多模型协同插件、技能、技巧与工作流 |
| 核心目标 | 根治「单模型自审失明、假 Mock 自嗨、低级 Bug 流向真机、返工成本过高」四大痛点，建立**出包前自动拦截 95%+ 缺陷**的硬门禁体系 |

---

## 第 1 章：60 项 Android 研发插件、技能、技巧与工作流全景图谱

> **落地优先级口径**：
> - **P0（立刻落地）**：零成本/极低接入成本，直接根治 M1 已踩过的真实返工坑，本轮 `TASK-07G` 起强制启用；
> - **P1（M2 接入）**：随 M2（`:core-ai` / 发布 v0.1）进入 CI 与本地开发流；
> - **P2（规模化/发版优化）**：面向开源社区版性能压测与 F-Droid 正式发布。

### 1.1 静态分析、格式化与架构防呆插件（10 项）

| 编号 | 插件 / 工具 | 类型 | 核心能力与解决的问题 | 在「原位」的落地优先级与用法 |
|---|---|---|---|---|
| 01 | **Detekt** | Gradle 插件 | Kotlin 深度静态分析，检测代码异味、圈复杂度、空 catch 块、未使用参数与潜在空指针 | **P0**（配 `detekt.yml`，开启 `SwallowedException` 禁止静默吞错） |
| 02 | **Compose Rules (`nlopez/compose-rules`)** | Detekt/Ktlint 插件 | 专查 Compose 性能与状态反模式（可变参数、缺 `remember`、错误 `Modifier` 链、不稳定集合） | **P0**（作为 `detektPlugins` 注入，拦住首屏卡顿与卡片膨胀反模式） |
| 03 | **Android Lint + 自定义 Lint Detector** | AGP 内置插件 | 检测 `Intent.setDataAndType` 误用、Manifest 权限、API 级别越界、资源未使用、无障碍缺失 | **P0**（CI 跑 `lintDebug`，把高危项升级为 `error`） |
| 04 | **Konsist** | 测试期架构校验 | 用 Kotlin 写架构单元测试，锁定模块依赖边界、包规范与禁用 API | **P0（已落地 G1）**，扩展检查 `valueOf(` 吃小写 wire 字段与 `else -> Unit` |
| 05 | **Ktlint (`jlleitschuh/ktlint-gradle`)** | Gradle 插件 | 基于 Kotlin 编译器 PSI/AST 的零配置风格检查与自动格式化 | **P1**（统一多免费模型编码风格，减少 Diff 噪音） |
| 06 | **Spotless (`com.diffplug.spotless`)** | Gradle 插件 | 跨 Kotlin / XML / Gradle KTS / Markdown 统一格式与许可证头校验 | **P1**（配合 GPL-3.0 开源合规自动检查） |
| 07 | **Square Dependency-Guard** | Gradle 插件 | 锁定 `releaseRuntimeClasspath` 依赖快照，防免费模型意外引入遥测/大体积传递依赖 | **P1**（与现有 G2 脚本互补，防传递依赖偷渡） |
| 08 | **Binary Compatibility Validator** | JetBrains Gradle 插件 | 导出 `:core-domain` 公共 API 签名快照，防止无意破坏跨模块契约 | **P1**（保护 `:core-domain` 领域接口稳定） |
| 09 | **Gradle Doctor (`dropbox/gradle-doctor`)** | Gradle 插件 | 诊断不当并行配置、JDK 不一致、慢任务与缓存失效 | **P1**（配合 ≤75% 限流策略保护本机热稳定性） |
| 10 | **Ruler / APK Size & DexCount 插件** | Gradle 插件 | 按模块与依赖拆解每次构建的 APK 体积与方法数增减 | **P1**（监控 53MB APK 瘦身与 M2 引入 `okhttp3` 增量） |

### 1.2 自动化测试框架与高阶测试方法论（12 项）

| 编号 | 框架 / 技法 | 类型 | 核心能力与解决的问题 | 在「原位」的落地优先级与用法 |
|---|---|---|---|---|
| 11 | **JUnit 5 (`@ParameterizedTest`)** | 单测框架 | 支持 CSV/MethodSource 参数化表格测试，极适合批量跑分类/脱敏/路径规则 | **P0（已落地）**，用 `@ParameterizedTest` 跑 40+ 条安卓文件分类黄金用例 |
| 12 | **Robolectric** | JVM Android 模拟 | 在纯 JVM 毫秒级模拟 Android `Context`/`Intent`/`FileProvider`/`Uri`，不需模拟器 | **P0**（测 `SafeShareUriFactory.buildViewIntent` 断言 `intent.data != null`、`FileProvider` 映射合法） |
| 13 | **Compose UI Testing（Semantics Tree）** | UI 行为测试 | 按语义树（文本 / `contentDescription` / `testTag`）断言点击响应、状态切换与无障碍 | **P1**（测 `FileItemCard` 点击触发预览、`⋮` 菜单弹出、清理默认未勾选） |
| 14 | **Compose Preview Screenshot Testing** | AGP 宿主截图测试 | 直接在 JVM 渲染 `@Preview` 与基线图做像素对比，秒查卡片过大、按钮溢出、200% 字体截断 | **P1**（锁定极简 3 行卡片视觉回归，不靠肉眼猜布局） |
| 15 | **Paparazzi** | JVM 截图框架 | 基于 Layoutlib 无模拟器高速生成 UI 黄金截图 | **P2**（设计系统 `:core-ui` 组件库多主题/深色模式回归） |
| 16 | **Roborazzi** | Robolectric 截图框架 | 支持模拟点击/展开后再截图对比（如多副本展开、底部操作弹窗） | **P2**（验证交互态视觉） |
| 17 | **Maestro** | E2E 自动化 | YAML 声明式真机/模拟器黑盒用户旅程测试，抗 UI 微调不脆弱 | **P1**（覆盖启动 → 授权 → 扫描 → 预览 → 回收箱恢复 5 步真机 E2E） |
| 18 | **Turbine（Cash App）** | Flow 测试库 | 专测 Kotlin `Flow`/`StateFlow` 逐帧状态发射与完成态，防扫描卡在 `S4_LOADING` | **P0**（验证 `M1AppCoordinator` 扫描状态机必定回到非加载态） |
| 19 | **MockK** | Kotlin Mock 库 | 原生支持协程 `coEvery`/`coVerify`、`object` 单例与 `final` 类 | **P1**（隔离外部系统调用测试边界异常） |
| 20 | **Kotest Property-Based Testing (PBT)** | 属性测试 | 自动生成数百种怪异文件名、越界路径、畸形 ZIP/Bencode 并自动 Shrink 最小复现样本 | **P1**（压力测试 `ZipSecurityValidator`、路径清洗、Bencode、脱敏正则） |
| 21 | **Pitest（Mutation Testing）** | 变异测试 | 自动翻转条件/边界操作符检验单测是否真能抓 Bug（消灭“高覆盖率假绿测试”） | **P2**（定期跑 `:core-domain` 安全与分类核心算法） |
| 22 | **Kover (`kotlinx-kover`)** | 覆盖率插件 | Kotlin 官方行/分支覆盖率统计与阈值门禁 | **P1**（核心域与分类引擎分支覆盖率 ≥ 85%） |

### 1.3 性能、内存与运行时防护技巧（8 项）

| 编号 | 工具 / 技巧 | 类型 | 核心能力与解决的问题 | 在「原位」的落地优先级与用法 |
|---|---|---|---|---|
| 23 | **Compose Compiler Metrics & Reports** | 编译器技巧 | 编译期导出 `_classes.txt`/`_composables.txt`，定位非 Skippable 与 Unstable 参数 | **P1**（优化 7,400+ 文件列表滚动零掉帧） |
| 24 | **`kotlinx.collections.immutable` + `@Immutable`** | Compose 技巧 | 用不可变集合替代 `List`/`Map` 消除大列表无意义全量重组 | **P1**（`ClassifyUiState` / `FileCardData` 标 `@Immutable`） |
| 25 | **`LazyColumn` `key` + `contentType` + `derivedStateOf`** | Compose 技巧 | 稳定复用列表项并延迟读取滚动状态，防逐像素触发整页重组 | **P0**（所有文件列表强制配 `key = { it.fileId }` 与 `contentType`） |
| 26 | **Coil 缩略图异步加载 + 显式尺寸 + 双缓存** | 图像性能技巧 | 本地图片缩略图固定 `40.dp` 尺寸占位、内存+磁盘缓存，滑屏不闪烁不 OOM | **P0/P1**（`FileItemCard` 左侧缩略图升级） |
| 27 | **Baseline Profiles (`androidx.baselineprofile`) + R8** | 编译优化插件 | AOT 预热首屏与列表滑动热路径，冷启动与首次滑动掉帧降低 20%–40% | **P2**（v0.1 正式 Release 打包前生成） |
| 28 | **Macrobenchmark + Gradle Managed Devices** | 性能压测框架 | 自动化量化冷启动耗时、P90 帧耗时、10,000 文件滑动掉帧率 | **P2**（对应 PRD NFR-P15 性能验收） |
| 29 | **Android StrictMode（Debug 模式）** | 运行时防呆技巧 | Debug 包开启 `ThreadPolicy` + `VmPolicy`，主线程磁盘 IO、未关闭流、泄露立刻写诊断日志 | **P0**（接入 `InSituApplication` Debug 分支，把隐患直接暴露进 `InSituDiagLog`） |
| 30 | **LeakCanary + Perfetto** | 内存/性能诊断 | Debug 自动发现 Activity/ViewModel 泄露；Perfetto 追踪扫描 CPU/IO 瓶颈 | **P1**（真机万级文件压测时启用） |

### 1.4 安全审计、隐私合规与发版门禁工具（8 项）

| 编号 | 工具 / 标准 | 类型 | 核心能力与解决的问题 | 在「原位」的落地优先级与用法 |
|---|---|---|---|---|
| 31 | **OWASP MASVS / MSTG** | 移动安全标准 | 移动应用存储、加密、权限、Intent、隐私外发权威检查基线 | **P0**（作为本方案第 4 章安全审查清单依据） |
| 32 | **MobSF (Mobile Security Framework)** | 安全扫描框架 | 容器化一键对 APK 做静态+动态 OWASP MASVS 评分与组件暴露审查 | **P1**（集成进 GitHub Actions Release 流水线） |
| 33 | **Semgrep (`p/android`)** | SAST 扫描 | 静态检测不安全 PendingIntent、SQL 拼接注入、导出组件越权、明文通信 | **P1**（CI 静态安全门禁） |
| 34 | **Gitleaks** | 密钥扫描 | 高速扫描 Git 历史与 PR Diff 中的硬编码 API Key / Token | **P1**（强化现有 G3 `check_secrets.py`） |
| 35 | **TruffleHog** | 熵值密钥扫描 | 基于高熵检测与验证器发现非标准格式密钥泄露 | **P2**（开源仓公开前全历史扫一遍） |
| 36 | **16KB Page Size ELF 校验 + 精确 `.so` 核验** | 二进制发版门禁 | NDK r28 + `PT_LOAD p_align=0x4000` + `STORED` 偏移对齐 + 精确大小写文件名 | **P0（已落地 G6）**，已根治 Windows 大小写覆盖 `libsqliteJni.so` 惨案 |
| 37 | **F-Droid Reproducible Builds** | 开源发版工作流 | 固定 JDK/SDK/Gradle 版本、去除非确定性时间戳，确保开源社区可逐字节复现构建 | **P2**（上架 F-Droid 前必做） |
| 38 | **Danger Kotlin / PR 自动化审查流** | CI 审查机器人 | 自动汇总 Lint、Semgrep、APK 体积 Diff、覆盖率并生成结构化 PR 审查意见 | **P1**（GitHub PR 自动质检） |

### 1.5 文件识别算法与 Android 存储 / 数据库工程技巧（8 项）

| 编号 | 算法 / 工程技巧 | 类型 | 核心能力与解决的问题 | 在「原位」的落地优先级与用法 |
|---|---|---|---|---|
| 39 | **Fast-to-Slow 三级级联文件识别管线** | 算法架构 | Tier 1 扩展名+MediaStore（0ms）→ Tier 2 首尾 1KB Magic Bytes（<1ms）→ Tier 3 ZIP 中央目录/Bencode/可选 LLM（按需） | **P0**（全机扫描提速且分类高准确） |
| 40 | **Google Magika（~1MB 端侧深度模型）** | 文件识别算法 | 仅读文件首尾 1KB 字节，对文本/代码/无后缀文件识别 F1≈99%，100% 本地离线 | **P2**（可作为 P1/P2 离线疑难文件识别引擎替代部分人工启发式） |
| 41 | **Apache Tika 复合探测范式** | 算法范式 | 魔数 + 容器内部结构（ZIP/OLE2）+ 文件名扩展名综合仲裁，而非单一维度猜测 | **P0**（吸收其仲裁优先级逻辑，用纯 Kotlin 轻量化实现，不引入笨重 POI/Tika） |
| 42 | **libmagic / TrID 多偏移字节指纹思路** | 算法范式 | 覆盖 ISO BMFF (`ftyp` 偏移 4 识别 MP4/HEIC/M4A/AVIF)、RIFF (`WEBP`/`WAVE`/`AVI`)、EBML (`MKV`) | **P0**（补齐小米 `.heic/.dng/.amr/.aac/.3gp/.wps/.epub` 等全格式覆盖） |
| 43 | **`FileProvider` + `setDataAndType` + `ClipData` 规范** | Android 存储技巧 | 严禁 `file://`；必须 `setDataAndType(uri, mime)`（禁止分步 `data=` + `type=`）；必配 `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` + `<external-path>` 零拷贝直开 | **P0**（立刻根治“无法预览”并让大视频零复制秒开） |
| 44 | **Room 2.7 + `BundledSQLiteDriver` 绝对路径与读写隔离** | 数据库技巧 | 传 `getDatabasePath().absolutePath` + 建父目录 + 只读/写连接 PRAGMA 分离 + 覆写 `onCreate(SQLiteConnection)` | **P0（已踩坑固化）**，纳入永久 G7 脚本防二犯 |
| 45 | **Room In-Memory 真驱动集成测试** | 测试技巧 | 用真实 SQLite/FTS5 跑「写入 Bundle → 聚合查询 → 协调器读出枚举」全链路，告别假 Mock 自嗨 | **P0**（立刻拦截 `VirtualCategory.valueOf("image")` 这类跨层断链） |
| 46 | **黄金样本集（Golden Dataset）回归评估** | 算法质检技巧 | 维护 40–100 条真实安卓样本（含边界与误判陷阱），每次改分类逻辑跑准确率/混淆矩阵断言 100% 通过 | **P0**（锁定 8 类性质分类准确率，不靠肉眼抽检） |

### 1.6 真机调试、AI 编码 Agent 技能与多模型协同工作流（14 项）

| 编号 | 插件 / 技能 / 工作流 | 类型 | 核心能力与解决的问题 | 在「原位」的落地优先级与用法 |
|---|---|---|---|---|
| 47 | **Scrcpy** | 真机联调工具 | PC 零延迟投屏小米真机并键鼠直控，配合日志实时验证 | **P1**（本地有 USB 真机时效率翻倍） |
| 48 | **ADB Idea** | IDE 插件 | 一键清空 App 数据、强制停止、重装、动态开关权限测冷启动与降级态 | **P1**（验证首次安装无权限与授权返回自动续扫） |
| 49 | **Layout Inspector (Compose 3D)** | IDE 诊断工具 | 可视化检查 Compose 节点高度与重组热图，揪出卡片膨胀与冗余绘制 | **P1**（视觉与流畅度验收） |
| 50 | **Android MCP Server / ADB Screencap 闭环** | AI Agent 技能 | AI 通过 MCP 读真机/模拟器 UI 树与截图并执行自然语言自动化点击回归 | **P2**（有本地模拟器/USB 真机时实现全自动 UI 验机） |
| 51 | **Kotlin PSI MCP / 语义符号索引** | AI Agent 技能 | 按编译器符号级检索接口实现与引用，避免正则搜索漏改调用点 | **P1**（跨 11 模块重构时减少编译错误） |
| 52 | **Android CLI Plugin (`android-cli-plugin`)** | Antigravity 官方插件 | 提供官方 Android 开发工具链与平台最佳实践知识 | **P1（市场可一键添加）** |
| 53 | **CodeRabbit / Qodo** | AI 代码审查插件 | 专攻 AI 生成代码的缺陷治理、PR 差异审计与回归风险提示 | **P1（市场可一键添加，配合开源仓库 PR）** |
| 54 | **Durable Context Rules (`CODEBUDDY.md` + `design-tokens.md`)** | Agent 上下文工程 | 把技术栈边界、限流脚本、视觉高度上限、禁用词固化在根规则文件防长会话遗忘 | **P0（已落地，持续升级）** |
| 55 | **Builder / Independent Reviewer 异模型分离流** | 多模型工作流 | **核心铁律**：模型 A 编码，强制由**模型 B（不同模型）**担任专职审查官对照清单审查 Diff，彻底打破单模型自我偏见 | **P0（从下一棒起强制执行！）** |
| 56 | **Spec-First + 量化边界 + 黄金断言派单法** | 指挥技巧 | 派单绝不写模糊需求，必须写死：精确文件范围、卡片高度/按钮上限、40 条分类用例断言、零空回调约束 | **P0（立刻生效）** |
| 57 | **Deterministic Self-Test Loop** | Agent 自测闭环 | 要求免费模型按「编码 → 限流单测 → 读 XML/编译错 → 自修 → 复验」闭环，严禁未验测交卷 | **P0（已落地，强化跨层测试）** |
| 58 | **In-App 诊断日志 + StrictMode + 脱敏一键上报** | 真机可观测工作流 | 真机问题 10 秒内以结构化报告直达研发，零盲猜（本轮已实证 10 秒锁定 Room 死锁！） | **P0（已落地，继续扩展 StrictMode 与分类分布统计）** |
| 59 | **非重叠模块并行 + 互斥限流串行验测** | 算力调度工作流 | 多免费模型写不重叠目录零冲突，构建全部经 `safe_local_build.ps1` 单实例 ≤75% 核限流 | **P0（已落地）** |
| 60 | **踩坑沉淀自动化门禁（自定义 `G7 check_android_pitfalls.py`）** | 防呆工程文化 | **每踩一个真实线上/真机坑，就加一条静态正则或单测规则**，让同类 Bug 永久不可能第二次进入 APK | **P0（本轮立刻建设！）** |

---

## 第 2 章：原位 · InSitu 专属「7 层自动化自测金字塔」

为根治“单测全绿但真机打不开/分类全错/预览失效”，从 `TASK-07G` 起，所有发版必须自底向上打通全部 7 层（前 6 层全部在出 APK 前自动化跑完，**零人工成本**）：

| 层级 | 名称 | 执行方式 / 工具 | 核心拦截目标 | 放行硬指标 |
|---|---|---|---|---|
| **L0** | **静态架构与防呆门禁（G1–G7）** | Konsist + 6 个 Python 门禁 + **新增 G7 `check_android_pitfalls.py`** + Detekt（后续） | 跨层依赖越界、Manifest 越权、硬编码密钥、恐吓文案、规则包损坏、16KB/`.so` 大小写、**`Intent.data+type` 误用、`Enum.valueOf` 吃 wire、`else -> Unit` 死按钮、Room 相对路径** | **7/7 全部 PASS，0 告警漏放** |
| **L1** | **核心算法黄金数据集测试** | JUnit 5 `@ParameterizedTest`（40+ 真实安卓样本） | 8 大文件性质分类、小米 `.heic/.amr/.wps`、真模组 ZIP vs 普通含 `manifest.json` 压缩包、伪装扩展名、Bencode、Zip-Slip、隐私脱敏 | **黄金集 100% 命中，0 误判** |
| **L2** | **真实 SQLite/Room 跨层契约测试** | Room + `InSituPragmaDriver` + 真实 SQLite 建库（含 FTS5/触发器） | `files` → `virtual_classifications` → `files_fts` → **`M1AppCoordinator` 枚举反序列化与聚合计数**端到端一致 | **写入 8 类样本，读出计数与分类 100% 匹配，0 回滚、0 死锁** |
| **L3** | **Android Framework 组件模拟测试** | Robolectric + Turbine | `SafeShareUriFactory.buildViewIntent` 断言 `data != null` 且 `type == expected`、`FileProvider` 路径合法、扫描 `StateFlow` 必归位不卡 `S4_LOADING`、`onFileClick` 对全部 8 类均有动作 | **0 死按钮、0 空 Intent、0 永久转圈** |
| **L4** | **UI 布局与双语无障碍检查** | Compose UI Test / 静态行高与按钮计数审查 + 双语键 Diff | 列表卡片高度 ≤ 88dp、卡片外按钮 ≤ 1 个 `⋮`、清理候选默认全不勾选、zh-CN/en-US 键差为 0、无嵌套无限滚动 | **视觉预算达标、双语 diff=0** |
| **L5** | **APK 二进制终审** | `check_16kb_alignment.py` + APK `.so`/Manifest/Assets 拆包脚本 | 精确 `lib/arm64-v8a/libsqliteJni.so`、16KB 对齐、`assets/rules/v1` 完整、无多余权限 | **拆包核验 100% 通过** |
| **L6** | **真机 3 分钟冒烟（含诊断自检）** | 小米真机安装 + 治理页「运行自检」+ 5 项核心旅程 | `dbFtsReady=true`、`l0Writable=true`、全机扫描覆盖根下多目录、分类肉眼抽查准确、图片/文本/ZIP/APK/视频点击秒开、卡片清爽 | **0 Error、核心旅程一次通过** |

---

## 第 3 章：多模型协同「编码—异模型审查—门禁放行」标准工作流（SOP）

严格执行 **「总指挥定标 → 免费模型 A 编码 → 免费异模型 B 独立审查 → 自动化 G1–G7 + L1–L5 验测 → 总指挥签发 APK」** 闭环，**任何免费模型绝不允许自己验收自己**：

```mermaid
flowchart TD
    S0["总指挥: 锁定任务单 + 量化边界 + 黄金测试用例"] --> S1["Builder 免费模型 A: 按单编码 + 补跨层单测"]
    S1 --> S2["限流验测: safe_local_build.ps1 编译与 L1-L4 单测"]
    S2 -->|"编译或单测失败"| S1
    S2 -->|"全部绿灯"| S3["Independent Reviewer 异模型 B: 对照 25 条致命坑清单审查 Diff"]
    S3 -->|"发现 P0/P1 缺陷打回"| S1
    S3 -->|"审查签字 PASS"| S4["自动化总门禁: G1-G7 全跑 + APK 拆包验 .so 与 16KB"]
    S4 -->|"任一门禁红灯"| S1
    S4 -->|"全绿"| S5["总指挥汇总验收单 -> 交付新版 APK 给老板真机复测"]
```

### 角色权责硬约定
1. **总指挥（我）**：
   - 不亲自逐行改大段代码；只负责：架构定标、编写含**量化验收指标与黄金样本**的任务单、调度 `0.00x` 免费模型（优先 `deepseek` / `kimi` / `hy4.1` 轮换）、审阅 Reviewer 报告与门禁日志、签发 APK。
2. **Builder（免费模型 A，如 `deepseek-v4.1-flash` / `kimi-k3.2-flash`）**：
   - 严格限定可写目录；必须同时交付生产代码 + 真实跨层回归单测；必须经 `safe_local_build.ps1`（≤75% 核）跑绿。
3. **Independent Reviewer（**必须换另一个免费模型 B**，如 `hy4.1-flash` 审 `deepseek`/`kimi` 的改动）**：
   - **只读不写代码**，以挑刺为 KPI！逐条核对第 4 章《25 条红黑清单》，输出「P0 阻断项 / P1 建议项 / 放行结论」；只要有 1 条 P0 阻断项即打回 Builder 修复，绝不带病出包！
4. **自动化门禁（G1–G7）**：
   - 客观无情，不听任何模型的口头保证，脚本退出码非 0 一律阻断交付。

---

## 第 4 章：Android & 文件管理器专项《Code Review 25 条致命坑红黑清单》

每次异模型 Reviewer 审查 Diff 时，必须逐条核验以下 **25 条必审项**（全部来自真实踩坑与业界权威基线）：

### A. 数据库与 Room 2.7 / BundledSQLiteDriver（5 条）
1. `Room.databaseBuilder` 使用自定义 `SQLiteDriver` 时，**必须**传入 `context.getDatabasePath(name).absolutePath` 并提前 `parentFile.mkdirs()`（严禁传相对名 `"insitu.db"`）。
2. `RoomDatabase.Callback` 必须覆盖 `onCreate(connection: SQLiteConnection)` / `onOpen(connection: SQLiteConnection)`，不可只覆盖旧版 `SupportSQLiteDatabase`。
3. `SQLiteDriver.open()` 内严禁对只读 Reader 连接执行写级 PRAGMA（如 `PRAGMA journal_mode=WAL`），每条会话 PRAGMA 必须独立 `runCatching` 防 Room `Pool` 槽位永久泄漏。
4. 任何写入/查询枚举字段（如 `primary_category`、`state`）必须通过**大小写不敏感的 `fromWire()`** 互转，严禁直接 `Enum.valueOf(dbValue)`。
5. 数据库操作严禁在主线程同步执行；Hilt 注入数据库或协调器给 Activity 时使用 `Provider<T>` 或 ViewModel 后台装配。

### B. Android 存储、扫描与 FileProvider / Intent（6 条）
6. `Intent(ACTION_VIEW)` 必须使用 **`setDataAndType(uri, mime)`**，严禁先后分别赋值 `data = uri` 与 `type = mime`。
7. 严禁暴露 `file://` URI；所有对外打开/分享必须经 `FileProvider.getUriForFile` + `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` + `ActivityNotFoundException` 兜底。
8. L0 零权限收件箱必须落盘于应用专属目录（`getExternalFilesDir("inbox")` / `filesDir/inbox`），且同步登记在 `file_paths.xml`，确保 0 权限可读可写可分享。
9. L1 全机扫描必须覆盖 `/storage/emulated/0` 整盘可读空间（非硬编码寥寥数个子目录），仅排除系统硬墙（`Android/data`、`Android/obb`）与明确缓存/垃圾目录，且用 `try/finally` 保证扫描态必定复位。
10. 所有物理写/删/移/解压必须唯一收口在 `SafeFileExecutor`（两阶段 `PendingAction` + 空间 1.1× 预检 + Zip-Slip 拦截 + 安全回收箱），绝不在 UI/App 层出现物理写删 API。
11. 大文件打开/预览优先通过 `<external-path>` 生成零拷贝 `FileProvider` URI，不把几百 MB 视频整份复制到 `cacheDir`。

### C. 分类算法与搜索（4 条）
12. 分类必须走「Magic Bytes + 容器特征 + 全格式扩展名表 + 模组签名规则」综合判定，严禁因扩展名遗漏（如 `.heic`/`.amr`/`.wps`/`.epub`）落入「其他」。
13. 规则包 JSON 字段解析必须有真实样本单测验证（防止 `.obj("hex").str("hex")` 这类静默解出 `null` 的错层解析）。
14. 分类列表查询必须支持按分类直查 SQL/分页，严禁只拉全库前 N 条在内存过滤导致万级文件漏显。
15. 写入与 FTS5 同步须在同一事务完成，中文双字/单字/英文子串检索均需通过真实 SQLite 回归测试。

### D. Jetpack Compose UI 与交互体验（5 条）
16. 严禁 `verticalScroll` 内嵌套未限高的 `LazyColumn`/`LazyVerticalGrid`（防止首屏无限高度秒退）。
17. 所有 `LazyColumn` / `LazyVerticalGrid` 必须提供稳定 `key` 与 `contentType`，状态派生用 `derivedStateOf`。
18. 文件列表卡片必须遵守**极简预算**：默认 3 行信息（高度 ~72–84dp），卡片外操作按钮 **≤ 1 个（`⋮`）**，高频点击整行即预览，低频动作全收进 BottomSheet。
19. 所有可见按钮与 `onFileClick` 绝不允许留空 `= Unit` 或 `else -> Unit` 死分支；所有新增文案 100% 中英双语资源化且 0 命中 G4 禁用词。
20. 清理候选默认**全部不勾选**，模组/隐私受保护文件默认锁定，大批量（>500 条或 >5GB）必过强确认红线。

### E. 可观测性、安全与构建红线（5 条）
21. 严禁静默 `runCatching { ... }.getOrNull()` 吞掉 DB/IO/权限/分享失败；所有异常必须写入 `InSituDiagLog` 并在用户主动操作失败时给出可读三段式提示。
22. 后台协程必须挂 `CoroutineExceptionHandler`；Debug 构建开启 `StrictMode` 将主线程 IO 告警写入诊断日志。
23. `InSituDiagLog` 与任何外发日志严禁包含用户正文、明文 API Key、Authorization Token、GPS 坐标。
24. 严禁在非 `:core-ai` 模块引入 `okhttp3` 或新增超出 `allowed-permissions.txt` 白名单的权限。
25. 所有本地 Gradle 执行必须经 `tools/safe_local_build.ps1`（≤75% 核、无守护、单实例），出包必验精确 `lib/arm64-v8a/libsqliteJni.so` 与 16KB 对齐。

---

## 第 5 章：立刻落地的新增门禁 `G7` 与下一步执行蓝图

### 5.1 新增自动化防呆门禁 `G7`（`tools/check_android_pitfalls.py`）
作为本方案的第一个自动化落地件，在 M1-fix5（`TASK-07G`）编码前先建好 `tools/check_android_pitfalls.py`，纳入本地与 CI 必跑门禁，自动扫描 6 类高发致命模式：
1. **Intent 陷阱**：同代码块内对 `Intent` 同时赋值 `.data =` 与 `.type =` 而未用 `setDataAndType(`；
2. **Enum 大小写断链**：在 `app/`、`core-data/`、`feature-*` 中对数据库字段直接调用 `VirtualCategory.valueOf(` 或 `PrimaryCategory.valueOf(`；
3. **死点击分支**：`onFileClick` / `onFileAction` 中出现 `else -> Unit` 或主动作回调直接写 `= Unit`；
4. **Room 相对路径陷阱**：调用 `Room.databaseBuilder(` 且使用了 `setDriver(` 但未引用 `getDatabasePath(`；
5. **静默吞错监控**：在核心入库/扫描/分享路径出现无日志记录的空 `catch (_: Exception)`；
6. **APK 精确原生库核验**：校验 `app-debug.apk` 中存在精确大小写 `lib/arm64-v8a/libsqliteJni.so` 且无 `libsqliteJNI.so`。

### 5.2 按本体系立刻执行 `TASK-07G`（M1 体验彻底收官）
本体系获批后，将严格按第 3 章 SOP 推进 `TASK-07G`：
1. **先建门禁与黄金集**：落地 `G7 check_android_pitfalls.py` + 40 条安卓全格式分类黄金测试集；
2. **双免费模型并行改造（Builder）**：
   - `deepseek-v4.1-flash`（`0.00x`）：全机 `/storage/emulated/0` 扫描 + 修复 `VirtualCategory.fromWire` 大小写断链 + 修复 `BuiltInModSignatureRules` 魔数解析 + 补全安卓全格式分类表 + 修复 `SafeShareUriFactory.setDataAndType` 与零拷贝直开 + 跨层真实 SQLite 集成测试；
   - `kimi-k3.2-flash`（`0.00x`）：重构极简 3 行 `FileItemCard`（高度 ~76dp、单 `⋮` 按钮 + 底部操作 Sheet）+ 内置图片全屏看图弹窗与纯文本阅读器弹窗 + 点击任意文件必响应；
3. **专职异模型审查 + 全门禁验包（Reviewer）**：
   - `hy4.1-flash`（`0.00x`）：对照第 4 章《25 条红黑清单》独立审查全部 Diff → 跑通 **G1–G7 全门禁 + 全部跨层与黄金集单测 + Debug StrictMode** → 确认零缺陷后交付 **M1 最终验收版 APK**！
