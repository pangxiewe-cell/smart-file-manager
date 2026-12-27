# TASK-03：原位 · InSitu — 阶段三：系统详细架构与接口契约设计

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI
- **目标交付文件**：`docs/03_系统详细设计与接口契约.md`
- **上游依据**：`CODEBUDDY.md`、`docs/01_需求分析说明书_PRD.md`（v1.2）、`docs/02_产品概念设计方案.md`（v1.1）

---

## 一、设计目标
将概念设计转化为**可直接指导 Kotlin + Jetpack Compose + Room/SQLite 编码落地**的工程级详细设计说明书，消除所有实现歧义，作为 M0 脚手架与 M1/M2 开发的唯一工程蓝图。

---

## 二、必须完整覆盖的 7 大核心章节

### 第 1 章：Android 多模块工程结构与依赖边界（Gradle Multi-Module）
- 设计清晰、强制解耦的 Gradle 模块划分与依赖方向图（Mermaid `flowchart TD`），严守两条架构铁律：
  - `:app`（Android 入口、Application、Manifest、导航宿主、Share Sheet Activity、`FileProvider`）
  - `:feature-classify`（① 分类首页、虚拟文件库、物理浏览器、文件详情、APK 详情、ZIP 目录树、模组归属弹窗）
  - `:feature-chat`（② 对话助手、工作集芯片、Pending Action 卡片、历史会话抽屉）
  - `:feature-clean`（③ 空间清理中心、重复/近似组、烂尾残片、安全回收箱、审计日志、P1 卸载残留预留）
  - `:feature-govern`（④ 治理中心：BYOK 多 Provider、分角色绑定、预算熔断、隐私防火墙、权限与后台自检、规则包导入导出）
  - `:core-domain`（**纯 Kotlin JVM 模块，零 Android Framework 依赖**！承载实体、状态机、三层识别引擎核心、隐私规则与脱敏器、预算账本算法、Zip-Slip 路径校验器、查询解析器、UseCases、接口契约——为未来 KMP 预留）
  - `:core-data`（Room/SQLite WAL + FTS5 实现、DAO、数据库迁移、DataStore + Android Keystore/Tink 密钥库、JSON 规则加载器）
  - `:core-parser`（Magic Bytes 探针、纯 Kotlin OOXML 解析器、PDF 文本提取、APK Manifest 解析、ZIP 流式读取、`.torrent` Bencode 解析、PaddleOCR `OcrEngine` 适配、EXIF/MediaMetadata）
  - `:core-storage`（L0/L1/L2/L3 收录通道适配、WorkManager 调度器、`SafeFileExecutor` **唯一物理写入口**、原生流式 ZIP 解压、MediaStore 刷新）
  - `:core-ai`（**唯一联网出口 `AiGateway`**、OkHttp 隔离实例化、OpenAI 兼容适配器、流式 SSE/Tool Calling 解析、能力自检、错误映射）
  - `:core-ui`（Material 3 主题令牌、通用组件库：文件卡片、保护锁标、Pending Action 确认卡片、状态空页）
- 明确列出 **CI 架构红线静态检查规则**（ArchUnit / Konsist 或 Gradle 依赖校验脚本）：
  1. 仅 `:core-ai` 允许依赖 `okhttp3`；
  2. 仅 `:core-storage` 中的 `SafeFileExecutor` 允许执行物理文件写/删/移 API；
  3. `:core-domain` 禁止出现 `android.*` import；
  4. Manifest 权限白名单快照校验 + 零第三方统计/广告 SDK 依赖审计。

### 第 2 章：SQLite WAL + FTS5 物理表结构 DDL 与中文检索方案
- 给出 **可直接执行的完整 SQLite DDL（Room Entity / SQL）**，覆盖概念设计第 5 章全部核心表（含 `scan_sources`、`files`、`virtual_classifications`、`file_metadata_ext`、`archive_entries`、`content_segments`、`files_fts`、`annotations`、`ai_cache`、`conversations`、`messages`、`working_sets`、`pending_actions`、`pending_action_items`、`recycle_bin`、`action_logs`、`privacy_rules`、`outbound_audit_logs`、`token_usage_ledger`、`app_signature_rules`、`residual_candidates`）。
- **重点详述 FTS5 中文 2 字/多字秒搜落地方案**：
  - 针对 Android 系统内置 SQLite 在不同 ROM 版本上可能缺少 `fts5` 或 `trigram` tokenizer 的现实，给出明确选型（如引入纯 FOSS `sqlite-android` / Requery / AndroidX SQLite Bundled `androidx.sqlite:sqlite-bundled` 统一 SQLite 3.4x 版本），并详细设计 **中文 CJK 二元切分（Bigram）预分词列 + Unicode61** 方案，证明 2 字中文词（如“发票”）与 3 字以上词在 10,000 文件下走 FTS 索引（不退化为 `LIKE`），P95 ≤ 200ms。
- **重点详述「用户外部挪动文件自愈」与「同内容多副本聚合」落地方案**：
  - 外部挪动：增量扫描 + 前台 3 秒补扫基于 `size + xxhash`（辅助 `inode/MediaStore ID`）自动匹配 `moved` 并无损继承虚拟分类/标签/收藏/AI 备注（0 Token）；同时设计**点击打开瞬间的即时按指纹/文件名局部找回（On-Demand Relocate）**，消除尚未补扫时的死链体验；
  - 同内容多副本：物理表 `files` 保留每条真实路径记录，通过 `content_hash` 共享解析正文/OCR/AI 标注缓存（只解析、只计费一次）；检索与虚拟分类查询支持按 `content_hash` 折叠聚合返回 `copy_count` 与 `all_paths`，详情页支持查看全部副本路径并一键送入去重清理 Pending Action。
- 给出 **同事务回写 FTS5 事务模板**（彻底根治原项目 TD-3）与数据库版本迁移策略。

### 第 3 章：核心接口契约（Kotlin Interfaces & DTOs）
给出 6 组核心 Kotlin 接口定义与关键数据契约（可直接作为 `:core-domain` 骨架）：
1. `StorageChannelAdapter`（L0/L1/L2/L3 统一只读抽象）与 `IncrementalScanner`；
2. `FileProbe` / `ContentExtractor` / `OcrEngine` / `ArchiveReader` / `TorrentParser`；
3. `VirtualClassifierEngine`（三层识别管线接口 + `ClassificationResult` + `manual_override` 优先级合并规则）；
4. `AiGateway`（**唯一联网出口契约**：`execute(AiRequest): AiResult`，含 `PrivacyDecision`、`DesensitizeResult`、`BudgetReservation` 预占与结算状态机、`AuditRecord`）；
5. `SafeFileExecutor`（**唯一物理写入口契约**：`createPendingAction` / `confirmAndExecute(actionId, snapshotCheck)` / `undo(actionId)` / `restoreFromRecycleBin(recycleId)`，含 Zip-Slip 校验与跨卷 SHA-256 原子事务流程）；
6. `ChatAgentOrchestrator`（本地 0-Token 查询理解 → 工具分发 → 防幻觉引用后置校验 → 工作集指代绑定）。

### 第 4 章：内建开源规则包 JSON Schema 规范（v1）
为社区可维护的 4 类 JSON 规则包给出完整 Schema 字段定义与首版示例：
1. `download_sources.json`（微信/QQ/浏览器/百度网盘/夸克/阿里云盘/迅雷/BT 默认目录模板 + 本机生成源模板：截屏 `DCIM/Screenshots`、相机 `DCIM/Camera`、5 大国产 ROM 录音机目录如 `Recordings/MIUI/sound_recorder`、开放式 Markdown 笔记库如 Obsidian 共享目录与自定义 AI 输出目录 + 未完成/流式写入中残片后缀清单 `.crdownload/.part/.tmp/.!bt/.!qb/.aria2/.xltd` 及「文件 mtime 稳定窗口防抖」策略，避免扫描本地 AI 正在流式写入的半成品）；
2. `app_signature_rules.json`（软件/游戏模组与依赖资源特征签名：Magic Bytes、扩展名组合、ZIP 内部清单如 `pack.mcmeta`/`fabric.mod.json`/`AndroidManifest.xml`、目录模式）；
3. `privacy_rules.json`（三层禁止外发规则 + 内置敏感正则模板 + 脱敏占位符规则）；
4. `residual_rules.json`（P1 卸载残留 `package_name ↔ dir_pattern` 开源特征库 Schema 预留）。

### 第 5 章：BYOK API 协议适配与容错设计
- OpenAI 兼容请求/响应契约（`/v1/chat/completions`、`/v1/models`、SSE 流式解析、`stream_options.include_usage` 降级）；
- Tool Calling 协议与不支持 Function Calling 模型的 JSON 动作计划降级方案；
- 错误码映射表（401/403/404/429 `Retry-After`/5xx 退避/TLS/超时）与并发限流队列设计；
- Keystore + Tink（AES-256-GCM）+ DataStore 密钥生命周期与安全清零流程。

### 第 6 章：Android 11–15+ 平台适配细则
- `AndroidManifest.xml` 完整权限清单（仅最小必要权限，明确声明 `MANAGE_EXTERNAL_STORAGE`、`QUERY_ALL_PACKAGES`、Share Sheet `intent-filter`、`FileProvider`、`dataSync` 前台服务类型，严禁出现禁止权限）；
- `WorkManager` 周期/一次性任务拓扑图（扫描 → 解析 → OCR → 保守自动标注 → 回收箱到期检查）与电量/温控/Android 15 6 小时上限处理；
- `FileProvider` 安全对外分享与调用外部 App（`ACTION_VIEW` / `ACTION_SEND`）URI 授权规范；
- 16KB Page Size 原生库（PaddleOCR / SQLite Bundled）构建验证清单。

### 第 7 章：M0 工程验收与自动化测试策略
- 单元测试（`:core-domain` 纯 JVM：PrivacyFirewall 0 漏检、BudgetLedger 并发预占、Zip-Slip/Zip Bomb 攻击样本、VirtualClassifier 模组保护、Bencode/OOXML 解析）；
- 集成与故障注入测试（SQLite 强杀恢复、跨卷移动校验失败回滚、Mock HTTP 429/401/脱敏载荷抓包断言）；
- 10,000 文件开源基准语料生成脚本规格（支持本地一键生成用于 M0/M1 真机压测）。

---

## 三、质量红线自检
- [ ] 全篇包名统一为 `me.insitu.files`，产品名统一为「原位 · InSitu」；
- [ ] 所有 Mermaid 均禁止使用 `<br/>` 等 HTML 标签；
- [ ] DDL、Kotlin 接口、JSON Schema 均具体可执行，无“此处略”式敷衍；
- [ ] 完整落盘至 `docs/03_系统详细设计与接口契约.md`。
