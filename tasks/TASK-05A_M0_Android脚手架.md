# TASK-05A：原位 · InSitu — M0 Android 11 模块工程脚手架、`:core-domain` 核心实现与 L1 纯 JVM 单测

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI（`--model kimi-k3.2-flash`，`0.00x` 免费）
- **独占写入目录**：仅限 `android/` 目录（严禁修改 `docs/`、`rules/`、`tools/`、`.github/` 及根目录文件，避免与并行任务冲突）
- **上游依据**：`CODEBUDDY.md`、`docs/03_系统详细设计与接口契约.md`、`docs/04_UI交互规格与设计系统.md`

---

## 交付清单（全部位于 `android/` 下）

### 1. Gradle 工程根配置（固定非动态版本，适配 F-Droid 可复现构建）
- `android/settings.gradle.kts`：`rootProject.name = "InSitu"`，声明全部 11 模块 + `:architecture-test`：
  `:app`、`:feature-classify`、`:feature-chat`、`:feature-clean`、`:feature-govern`、`:core-ui`、`:core-domain`、`:core-data`、`:core-parser`、`:core-storage`、`:core-ai`、`:architecture-test`
- `android/gradle/libs.versions.toml`：严格对齐 `docs/03` 第 1.3 节固定版本号（Kotlin 2.0.21、AGP 8.7.3、Compose BOM、Room + sqlite-bundled、Coroutines、kotlinx-serialization、Hilt、WorkManager、OkHttp 仅限 `:core-ai`、Tink、RE2/J、ZIP4J、PDFBox-Android、Konsist、JUnit 5）
- `android/build.gradle.kts` + `android/gradle.properties`（含 `org.gradle.jvmargs`、Kotlin Compose、非传递 R 类等规范配置）
- `android/gradle/wrapper/gradle-wrapper.properties`（锁定 Gradle `8.10.2`）

### 2. `:core-domain`（纯 Kotlin JVM，零 `android.*` / `androidx.*` / `okhttp3.*` 依赖！）
完整实现可编译、可单测的核心领域代码（包名 `me.insitu.files.core.domain.*`）：
- `InSituPaths.kt`：`Documents/InSitu/收件箱`、`.insitu_recycle`、`.insitu_tmp_<actionId>`
- `model/DomainModels.kt`：`ChannelType`、`VirtualCategory`（8 类）、`FileState`、`FileRecord`、`DuplicateGroup`、`ModEvidence`、`ApkMeta`、`TorrentMeta`、`PendingAction`、`PendingActionItem`、`PendingActionState`、`PrivacyRule`、`OutboundScope`
- `privacy/PrivacyFirewall.kt` & `TextDesensitizer.kt`：三层规则求值 + RE2/J 线性正则防 ReDoS + 18 位身份证校验位 + 16–19 位银行卡 Luhn 校验 + fail-closed 异常默认拦截 + 同请求一致占位符 `[ID_1]`/`[CARD_1]`/`[PHONE_1]`/`[EMAIL_1]` + 内置敏感模板禁止改公网
- `budget/BudgetLedger.kt`：日 100k / 月 2M 硬熔断、80% 首次提醒、并发安全预占与实耗结算、单调周期 ID 防改时钟重复重置
- `security/ZipSecurityValidator.kt`：Zip-Slip（`../`、绝对路径、反斜杠越界、规范化越界）、符号/硬链接拒绝、Zip Bomb 压缩比与展开体积双阈值拦截
- `parser/BencodeParser.kt`：纯 Kotlin `.torrent` Bencode 轻量解析（种子名、内部文件清单、总大小，深度上限 64，**绝不解析/返回 tracker announce 地址**）
- `search/CjkBigramTokenizer.kt`：2 字/多字中文 Bigram 切分 + FTS5 特殊字符安全转义
- `action/PendingActionStateMachine.kt`：完整状态转移校验与幂等键防重
- `chat/WorkingSetResolver.kt` & `CitationValidator.kt`：多轮指代（「第一个/第二个/刚才那个/全部」）解析与防幻觉引用剔除
- `classifier/VirtualClassifierEngine.kt`：Magic Bytes + 规则签名 + `manual_override` 优先级 + 模组自动 `protected = true`
- `contract/CoreContracts.kt`：`AiGateway`、`SafeFileExecutor`、`IndexRepository`、`OcrEngine`、`StorageChannelAdapter`、`OnDemandRelocator`、`StabilityGate` 接口契约
- **全套 L1 纯 JVM JUnit 5 单元测试（`T1–T6`）** 位于 `android/core-domain/src/test/kotlin/me/insitu/files/core/domain/`

### 3. `:architecture-test`（CI 门禁 G1 静态架构红线测试）
- `android/architecture-test/build.gradle.kts` + `ArchitectureRulesTest.kt`（Konsist 测试）：
  1. `:core-domain` 禁止 `android.*` / `androidx.*` / `okhttp3.*`；
  2. 除 `:core-ai` 外全部模块禁止引用 `okhttp3` / `HttpURLConnection` / `URLConnection`；
  3. 除 `:core-storage` 的 `SafeFileExecutor` / `L0InboxWriter` 外禁止直接调用破坏性文件写删 API。

### 4. 其余 9 模块与 `:app` 骨架（编译结构完整）
- `:core-ui`：Material 3 浅/深色品牌令牌与四类锁定语义色（`semanticLocalOnly`、`semanticModProtection`、`semanticAiBudget`、`semanticIrreversible`，精准对齐 `docs/04` 第 1.2 节十六进制值！）+ `InSituTheme.kt`
- `:core-data`、`:core-parser`、`:core-storage`、`:core-ai`、`:feature-classify`、`:feature-chat`、`:feature-clean`、`:feature-govern`：各自合规 `build.gradle.kts`（严守第 1.1 节依赖边界！仅 `:core-ai` 引入 `okhttp`）与核心包入口骨架类
- `:app`：
  - `AndroidManifest.xml`（严格对齐 `docs/03` 第 6 章最小必要权限：含 `MANAGE_EXTERNAL_STORAGE`、`QUERY_ALL_PACKAGES`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE_DATA_SYNC`、Share Sheet `ACTION_SEND`/`ACTION_SEND_MULTIPLE`、`FileProvider`、严禁任何禁止权限！）
  - `res/xml/file_paths.xml`
  - `res/values/strings.xml`（zh-CN，严守 `docs/04` 第 5 章克制文案、0 禁止词）& `res/values-en-rUS/strings.xml`（en-US）
  - `InSituApplication.kt`、`MainActivity.kt`（Material 3 4 Tab 导航骨架：分类 / 对话 / 清理 / 治理）、`ShareInboxActivity.kt` 骨架。

---

## 验收自检
- [ ] 仅写入 `android/` 目录，未改动其他目录；
- [ ] 全代码零明文 API Key、零第三方统计 SDK、`:core-domain` 0 `android.*` import、仅 `:core-ai` 引入 `okhttp`；
- [ ] `AndroidManifest.xml` 无任何禁止权限；`strings.xml` 无任何禁止恐吓词；
- [ ] 汇报生成文件数量与模块结构。
