# TASK-08：M2 阶段（v0.1 开源完整版）— BYOK AI 网关、隐私防火墙、预算熔断、对话与治理中心

> **架构铁律**：零官方云端、零账号、零订阅、零遥测；`:core-ai` 是全项目**唯一**允许使用 `okhttp3` 的模块；所有外发必过 **3 层隐私防火墙（`PrivacyFirewall` + `TextDesensitizer`）→ 预算硬熔断（`BudgetLedger`，日 100k / 月 2M）→ 首次 3 次外发预演（D5）→ 外发审计日志**；所有 AI 写操作提案只能产出 `PendingActionCreateRequest` 经 `PendingActionSheet` 确认，绝不直写磁盘！

---

## 子任务 A：`TASK-08A`（`deepseek-v4.1-flash` 0.00x，仅限修改 `android/core-ai/`，严禁运行 gradle）

请先完整阅读 `android/core-domain/src/main/kotlin/me/insitu/files/core/domain/` 下真实接口与模型（尤其是 `ai/AiTypes.kt`、`budget/BudgetLedger.kt`、`chat/*`、`privacy/*`、`contract/CoreContracts.kt`、`classifier/VirtualClassifierEngine.kt`）以及 `android/core-ai/build.gradle.kts` 和 `android/gradle/libs.versions.toml`。

### 交付清单（仅写入 `android/core-ai/`）
1. **`android/core-ai/build.gradle.kts`**：
   - 补全 JUnit 5 + `libs.okhttp.mockwebserver` 单测依赖与 `useJUnitPlatform()`（所有别名均已存在于 `libs.versions.toml`，严禁修改 `libs.versions.toml`）。
2. **`ProviderPresets.kt` & `AiRuntimeConfig.kt`**：
   - 7 大 OpenAI 兼容预设模板（DeepSeek、火山方舟、硅基流动、OpenRouter、Gemini OpenAI 兼容、Ollama 本地端点、自定义），**严禁含任何真实 API Key**；
   - 定义 `AiProviderConfig`（id、displayName、baseUrl、model、purposeRole、isLocalPrivate、timeoutSeconds）、`AiAutoTier`（`CONSERVATIVE_AUTO` / `ACTIVE` / `MANUAL_ONLY`）、`OutboundPreviewMode`（`FIRST_THREE` / `ALWAYS` / `OFF`）、`OutboundAuditEntry` 与持久化回调接口 `AiStateStore`。
3. **`AiGatewayImpl.kt`（全项目唯一 `OkHttpClient` 联网出口）**：
   - 实现 `:core-domain` 中真实 AI 网关契约，支持 OpenAI `/v1/chat/completions`（标准 JSON、SSE 流式增量、Tool Calling）与连通性极小自检（`max_tokens=5`，不发任何文件）；
   - **发送前强制四重门禁**（缺一不可）：
     1. 主开关 `paused` 检查（暂停态 0 字节外发）；
     2. **`PrivacyFirewall` + `TextDesensitizer`**：`LOCAL_ONLY` 敏感文件硬拦截（0 字节外发，记 `BLOCKED` 审计）；允许外发文本强制脱敏（`[ID_1]`/`[PHONE_1]`/`[CARD_1]`/`[EMAIL_1]`）；
     3. **`BudgetLedger` 硬熔断**：日 100k / 月 2M 上限预留（`reserve`），超限硬拒绝（0 字节外发，记 `BUDGET_BLOCKED` 审计），成功 `commit`、失败/取消 `release`；
     4. **D5 首次 3 次外发预演（及 ALWAYS 模式）**：构造与实际 HTTP Body **逐字节一致**的 `OutboundPreviewPayload`（目标 Provider、模型、主机域名无查询参数密钥、脱敏后载荷、原文仅本地对照、预估 Token 与估算费用、预演序号 `1/3`），交由调用方确认；取消则 0 字节外发并记 `CANCELLED` 审计！
   - **错误分类（零无限重试）**：401/403/404 永久失败立即停队列不重试；429/5xx 有界指数退避最多 2 次；离线/超时即时降级本地，绝不把原始 API Key 或 `Authorization` 头写入任何日志或异常文本！
4. **`InSituChatOrchestrator.kt`（本地优先对话引擎）**：
   - **0-Token 本地快路径优先**：时间/类型/来源/关键词检索直接走 `IndexRepository`（FTS5 + 过滤），无需联网即可返回带「本地命中 · 0 Token」与真实可点击引用的回答；
   - **工作集指代解析**：复用 `:core-domain` `WorkingSetResolver`，保留最近 3 轮有序文件芯片，本地解析「第一个/第二个/刚才那个/全部」并回显；
   - **防幻觉引用校验**：单轮 Tool Calling 上限 5 轮；所有 `[file:ID]` 引用经 `:core-domain` `CitationValidator` 严格核验必须存在于本轮工具结果或工作集，剔除非法引用并附透明提示；
   - **写操作安全红线**：移动/重命名/移入回收箱/去重等意图绝不直接执行，只产出 `PendingActionCreateRequest` 交 UI 走 `PendingActionSheet`！
5. **`LlmAssistedClassifier.kt`（可选 BYOK LLM 辅助分类）**：
   - 仅在 `CONSERVATIVE_AUTO` / `ACTIVE` 且非暂停、未超预算时，针对**非敏感**（`!sensitiveFlag`）且落入 `OTHER` / 低置信度 / 未命中固定清单的 ZIP 内部目录树调用 `AiGatewayImpl`，结果经 `VirtualClassifierEngine.mergeAiHint` 合并，绝不覆盖 `manual_override`，并标明 AI 建议。
6. **纯 JVM `MockWebServer` 单元测试（至少 12 条高价值断言）**：
   - `AiGatewayMockWebServerTest.kt`：覆盖正常 JSON 响应、SSE 流式、Tool Calling、401 不重试、429 有界重试、`LOCAL_ONLY` 硬拦截（断言 `mockServer.requestCount == 0`）、PII 脱敏核验实际 HTTP Body 不含原身份证/手机号、预算 100% 硬熔断（`requestCount == 0`）、D5 外发预演取消（`requestCount == 0`）、连通性自检 ≤5 Token；
   - `ChatOrchestratorUnitTest.kt`：覆盖 0-Token 本地检索命中、工作集指代「第二个」解析、非法 `[file:ID]` 引用剔除、写意图仅产出 PendingAction 提案、`LlmAssistedClassifier` 遵守 `manual_override` 与 `sensitiveFlag` 拦截。

---

## 子任务 B：`TASK-08B`（`kimi-k3.2-flash` 0.00x，仅限修改 `android/core-ui/` 新增 M2 组件、`android/feature-chat/`、`android/feature-govern/`，严禁修改 `FileItemCard.kt`、严禁运行 gradle）

请先阅读 `docs/04_UI交互规格与设计系统.md`（第 2.7、2.8、3.2、3.4、4 章）、`tools/check_ux_copy.py`、`android/core-ui/`、`android/feature-chat/`、`android/feature-govern/` 现有源码。

### 交付清单
1. **`:core-ui` 新增 4 个 M2 组件（严禁改动 M1 既有 `FileItemCard.kt`！）**：
   - `WorkingSetBar.kt`：横向可滚动工作集芯片栏（最多 3 轮、单条移除、清空、本地指代回显提示条）；
   - `GroundedAnswerCard.kt`：展示「本地命中 · 0 Token」或本轮 Token/估算费用角标、可点击 `[file:ID]` 引用文件卡片（含真实路径）、剔除无效引用提示、敏感文件「仅本地处理」拦截锁卡、内联「预览确认操作（PendingAction）」按钮；
   - `OutboundPreviewDialog.kt`：隐私外发预演与脱敏对比卡（Provider/模型/主机域名、首次预演进度 `1 / 3`、脱敏后完整实际发送载荷 vs「原文对照（仅本地）」切换、`[ID_1]`/`[PHONE_1]` 占位符图例、预估 Token/估算费用、逐字节一致承诺、取消 / 确认发送按钮，并暴露 `onSecureWindowRequired: (Boolean) -> Unit` 钩子触发宿主 `FLAG_SECURE`）；
   - `OnboardingAndRomGuideSheet.kt`：3 步零压迫引导（认识原位 → 分级授权 → 可选 BYOK，全部可跳过）+ Android 13+ 侧载受限设置 3 步图文指引 + 5 大国产 ROM 白名单卡片（HyperOS/MIUI、ColorOS、OriginOS、HarmonyOS 2–4、MagicOS）。
2. **`:feature-chat`（Tab ② 对话 — 完整 M2 页面）**：
   - `ChatUiState.kt`、`ChatTabScreen.kt`（保持向后兼容默认参数 `ChatTabScreen(modifier = Modifier = Modifier, state: ChatUiState = ChatUiState(), actions: ChatActions = ChatActions())`）；
   - 顶部栏（历史会话切换 + 本轮 Token 角标 +「仅本地检索」开关）、`WorkingSetBar`、带 `key`/`contentType` 的消息 `LazyColumn`（用户气泡 / `GroundedAnswerCard` / 内联 `PendingActionSheet` 触发 / S1 空态 3 条示例问句 / S2–S6 全态）、底部键盘避让输入框与发送/取消按钮；
   - 若 `feature-chat/build.gradle.kts` 缺 `material-icons-core` 则按 `libs.versions.toml` 现有别名补齐。
3. **`:feature-govern`（Tab ④ 治理 — 完整 M2 页面，必须完整保留 M1 的「运行健康自检」与「运行诊断日志中心」！）**：
   - 扩展 `GovernUiState.kt` 与 `GovernTabScreen.kt`（所有新字段给安全默认值，100% 兼容 M1 既有参数！）：
     - 新增 **「AI 与预算（BYOK）」** 卡片：已配 Provider 摘要与「配置 BYOK」按钮（打开安全 Key 弹窗：选预设 / Base URL / 模型 / 掩码 Key 输入 + 一键连通性测试 + 跳过继续纯本地，触发 `FLAG_SECURE` 回调）、今日 100k / 本月 2M 预算进度条（80% `aiBudget` 警告 / 100% `irreversible` 熔断）、档位切换（保守自动 / 积极 / 仅手动）、一键「暂停 AI 外发」开关；
     - 新增 **「隐私防火墙与外发审计」** 卡片：3 层禁止外发规则摘要、外发预演模式切换（首次 3 次 / 每次 / 关闭）、最近外发审计记录列表（已拦截 / 已熔断 / 已取消 / 成功，不含原值与 Key）；
     - 新增 **「权限指引与 5 大 ROM 引导」** 卡片入口（打开 `OnboardingAndRomGuideSheet`）；
     - **完整保留**现有「运行健康与自检」与「运行诊断日志与报错中心」在单 `LazyColumn` 中（零 `verticalScroll` 嵌套风险！）。
4. **双语与红线**：全部新文案 100% 中英双语资源化（`res/values/strings.xml` + `values-en-rUS/strings.xml`），0 命中 `tools/check_ux_copy.py` 禁用词，0 Konsist 物理写删/网络 API，0 硬编码密钥！

---

## 子任务 C：`TASK-08C`（`app/` M2 实景接线 + 顺手修 2 处 M1 `StrictMode` IO + 10核限流构建 + 异模型 `hy4.1-flash` 差量终审）

1. **`android/app/` 接线 + 2 处 M1 尾项**：
   - 顺手修掉 M1 `StrictMode` 抓出的 2 处主线程磁盘 IO：`FileItemCard.kt` 将 `isLocalImageReadable` 移入 `withContext(Dispatchers.IO)`、`M1AppCoordinator.kt` 将 `onShareLogFile` 查文件移入 `withContext(Dispatchers.IO)`；
   - `InSituCoreModule.kt` 注入 `AiGatewayImpl`、`InSituChatOrchestrator`、`LlmAssistedClassifier`（持久化对接 Room `token_usage_ledger`、`budget_reservations`、`outbound_audit_logs`、`conversations`、`messages`、`working_sets`、`privacy_rules` 及 `KeyStoreVault` 加密保存 API Key）；
   - 新建 `M2AiCoordinator.kt` 并在 `MainActivity.kt` 真实接线 `ChatTabScreen`、`GovernTabScreen`（含 `WindowManager.LayoutParams.FLAG_SECURE` 动态加锁保护 Key 配置页与 `OutboundPreviewDialog`！），聊天中生成的写操作提案直接复用 `SafeFileExecutor` + `PendingActionSheet`！
2. **先跑 1 轮本地 10 核限流构建 + 全量单测（含 `core-ai` `MockWebServer`）+ G1–G7 门禁**；
3. **全绿后派异模型 `hy4.1-flash`（0.00x）做差量 Code Review**：重点审「隐私硬拦截 0 字节外发」「预算 100% 硬熔断」「`FLAG_SECURE` 防截屏」「Key 零明文日志」「对话写操作必经 `PendingActionSheet`」「本地 0-Token 对话无 Key 可用」，零 P0 放行并交付 **M2 v0.1 Debug APK**！
