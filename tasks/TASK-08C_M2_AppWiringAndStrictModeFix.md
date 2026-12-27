# TASK-08C1：M2 `:app` 全链路接线 + M1 遗留 StrictMode 主线程 IO 修复

- **目标范围**：仅修改 `android/app/` 目录下的文件（严禁修改 `:core-ui` / `:feature-chat` / `:feature-govern` / `:core-ai` / `:core-domain` / `:core-data`，除非发现必须的只读适配；不要运行 Gradle）。
- **核心架构红线**：
  1. `:app` **严禁**直接引入 `okhttp3`、`retrofit`、`ktor` 或任何 HTTP 客户端（G2 门禁强校验）。所有网络请求必须仅经 `:core-ai` 的 `AiGatewayImpl` 统一出口。
  2. **严禁**新增任何 AndroidManifest 权限（保持 G2 仅 8 个声明权限 + 1 个 merge 权限）。
  3. **严禁**在任何日志、Toast、异常消息、诊断报告中打印原始 API Key、`Authorization` Header 或提示词正文（G3 / G7 强校验）。
  4. **严禁**把物理文件写删交给 AI 直接执行——聊天中模型返回的 `PendingActionCreateRequest` 必须全部走 `SafeFileExecutor` + `PendingActionSheet` 二次确认。
  5. 新增字符串必须同时维护 `android/app/src/main/res/values/strings.xml` 与 `values-en/strings.xml`，并严格遵守 G4 禁用词门禁（禁用词表见 `tools/check_ux_copy.py`）。

---

## 一、修复 M1 遗留 StrictMode 主线程 IO（`M1AppCoordinator.kt`）

- 位置：`android/app/src/main/kotlin/me/insitu/files/ui/M1AppCoordinator.kt` 约 2194 行 `onShareLogFile()`。
- 问题：`val logFile = File(context.filesDir, "logs/insitu_diag.log"); if (logFile.isFile) ...` 以及 `InSituDiagLog.exportReport(...)` 均直接在 `scope.launch`（默认或主线程）做磁盘读，真机 StrictMode 触发 `DiskReadViolation`。
- 修复：将 `exportReport`、`logFile.isFile`、`FileProvider.getUriForFile` 全部包进 `withContext(Dispatchers.IO)`，仅在切回 `Dispatchers.Main` 后执行 `context.startActivity(chooser)` 与 `showToast(...)`。

---

## 二、持久化适配与 Hilt DI 装配（`android/app/src/main/kotlin/me/insitu/files/di/`）

请阅读以下现有文件确认精确签名后再编写代码：
- `android/app/src/main/kotlin/me/insitu/files/di/InSituCoreModule.kt`
- `android/core-data/src/main/kotlin/me/insitu/files/core/data/db/InSituDatabase.kt` 及相关 DAO（`OutboundAuditDao`、`BudgetLedgerDao`、`PrivacyRuleDao`、`ConversationDao`、`MessageDao`、`WorkingSetDao`、`FileDao`、`FtsDao`）
- `android/core-data/src/main/kotlin/me/insitu/files/core/data/crypto/KeyStoreVault.kt`
- `android/core-ai/src/main/kotlin/me/insitu/files/core/ai/AiRuntimeConfig.kt`
- `android/core-ai/src/main/kotlin/me/insitu/files/core/ai/AiGatewayImpl.kt`
- `android/core-ai/src/main/kotlin/me/insitu/files/core/ai/InSituChatOrchestrator.kt`
- `android/core-ai/src/main/kotlin/me/insitu/files/core/ai/LlmAssistedClassifier.kt`
- `android/core-ai/src/main/kotlin/me/insitu/files/core/ai/ProviderPresets.kt`

实现并装配：
1. **`RoomAiStateStore`**（实现 `AiStateStore`）：
   - 配置持久化（`loadConfig` / `saveConfig`）：存放在应用私有 `filesDir/insitu_ai_config.json` 或 DataStore/SharedPreferences（**严禁在主线程读写**，全部 `withContext(Dispatchers.IO)`；仅存 Provider 元数据、档位、D5 预演模式、预算限额、全局本地模式、暂停状态，**绝不存 API Key 明文**）。
   - API Key 存取（`readApiKey` / `saveApiKey`）：通过现有 `KeyStoreVault`（AES-256-GCM AndroidKeyStore）加解密读写（key alias 例如 `"byok_api_key_$providerId"`），读出后返回 `CharArray`，用完清零。
   - 外发审计（`appendAudit` / `recentAudits`）：对接 `db.outboundAuditDao()` 真实落库与查询。
   - 首次 3 次计数（`confirmedOutboundCount` / `setConfirmedOutboundCount`）：持久化到配置中，确保 App 重启后仍记住 D5 首次 3 次进度。
2. **`RoomChatLocalSearchPort`**（实现 `ChatLocalSearchPort`）：
   - 真实调用 `IndexRepository` / `InSituDatabase`（FTS5 `search`、`fileDao`、`classificationDao`、`archiveEntryDao`、`metadataExtDao` 等），使无 Key / 离线 / 仅本地模式下的 0-Token 本地问答能够秒搜出真实文件并附带可点击证据！
3. **DI 提供项（`InSituCoreModule.kt`）**：
   - 替换/完善 `BudgetLedger` 与 `PrivacyFirewall`：确认它们是否已在 `InSituCoreModule.kt` 提供；如已有真实或占位实现，确保它们与 Room `BudgetLedgerDao` / `PrivacyRuleDao` 对齐，且满足日 100k / 月 2M 硬熔断和三层隐私防火墙。
   - 提供 `AiStateStore`（`RoomAiStateStore`）、`AiGatewayImpl`（同时绑定到 `AiGateway` 接口，若有）、`ChatLocalSearchPort`、`InSituChatOrchestrator`、`LlmAssistedClassifier`。

---

## 三、M2 交互协调器与 `MainActivity` 接线

请阅读以下 UI 契约文件确认精确签名：
- `android/feature-chat/src/main/kotlin/me/insitu/files/feature/chat/ChatUiState.kt`
- `android/feature-chat/src/main/kotlin/me/insitu/files/feature/chat/ChatTabScreen.kt`
- `android/feature-govern/src/main/kotlin/me/insitu/files/feature/govern/GovernUiState.kt`
- `android/feature-govern/src/main/kotlin/me/insitu/files/feature/govern/GovernTabScreen.kt`
- `android/core-ui/src/main/kotlin/me/insitu/files/core/ui/component/OutboundPreviewDialog.kt`
- `android/core-ui/src/main/kotlin/me/insitu/files/core/ui/component/OnboardingAndRomGuideSheet.kt`
- `android/app/src/main/kotlin/me/insitu/files/MainActivity.kt`

实现 `android/app/src/main/kotlin/me/insitu/files/ui/M2AiCoordinator.kt`（或合理集成至 `M1AppCoordinator` + 独立委托类，避免单个文件过于臃肿）：
1. **对话 Tab（`ChatUiState` + `ChatActions`）**：
   - 支持无 Key / 离线 0-Token 本地 FTS5 问答（直接返回本地命中文件卡片与 `[file:ID]` 引用）。
   - 配置 BYOK 后支持流式对话、3 轮工作集继承（`WorkingSetBar` 清空/固定）、`GroundedAnswerCard` 证据卡片点击跳转本地预览/打开、工具调用生成 `PendingActionSheet` 并复用 `SafeFileExecutor` 二次确认执行（含撤销）。
   - 若请求触发 D5 外发预演（`OutboundPreviewRequired`），展示 `OutboundPreviewDialog`（含逐字节载荷、脱敏统计、预估 Token）；点取消时**0 字节外发**并记录取消审计；点确认发送时原样提交该 `previewToken`。
   - 快捷 Chip（点击即发对应本地/AI 意图）、一键前往治理配置 BYOK。
2. **治理 Tab（合并 M1 健康/诊断日志 + M2 BYOK/预算/防火墙/ROM 引导）**：
   - **完整保留** M1 已验证的「运行自检与诊断日志中心」所有字段与回调（复制报告/分享日志/清空日志/过滤错误等）。
   - 接入 M2 字段与回调：
     - 7 家 Provider 预设切换 + 自定义 BaseURL + Model + 温度/超时 + KeyStore 加密保存 API Key + 连通性测试（≤5 Token 极简请求）+ 立即暂停全部外发开关；
     - AI 自动标注档位（保守自动 / 积极 / 仅手动）+ D5 外发预演模式（首次 3 次 / 每次 / 关闭）+ 全局本地模式开关；
     - 实时日/月预算进度条（从 `BudgetLedger` / Room 读取）；
     - 外发审计记录列表与隐私规则列表（支持一键将目录/扩展名加入 `LOCAL_ONLY`）。
     - 权限状态与 5 大国产 ROM（小米/华为/OPPO/vivo/三星）自启/受限设置引导入口（调用 `OnboardingAndRomGuideSheet`）。
3. **防截屏安全窗口（`FLAG_SECURE`）**：
   - `MainActivity` 收集 `secureWindowRequired: StateFlow<Boolean>`（由 BYOK Key 输入弹窗与 `OutboundPreviewDialog` 的 `onSecureWindowRequired` 回调驱动）。
   - 当为 `true` 时动态调用 `window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)`，关闭后调用 `window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)`。
4. **首次启动 3 步欢迎引导（可跳过）**：
   - 仅在首次安装未完成引导时展示 `OnboardingAndRomGuideSheet`（持久化标记 `onboarding_completed`，不阻塞 M1 扫描与分享入口，用户随时可「跳过」或从治理页重新打开）。

---

## 四、交付要求
- 仅改动 `android/app/` 内必要文件。
- **禁止**在本次任务中运行 Gradle（由指挥官统一在限功脚本里跑全量编译与单测）。
- 完成后简明汇报新增/修改的文件清单、接线要点以及任何需要留意的边界情况。
