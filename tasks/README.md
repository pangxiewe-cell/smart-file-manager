# 任务工单协作目录（tasks/）

本目录用于项目总负责人向 **WorkBuddy** 派发结构化任务单，并跟踪评审与验收状态。

| 工单编号 | 任务名称 | 交付产物 | 执行模型（0.00x 免费） | 当前状态 |
|---|---|---|---|---|
| `TASK-01B` | 阶段一：PRD v1.2 定稿 | `docs/01_需求分析说明书_PRD.md` | — | **已完成并通过终审** |
| `TASK-02` | 阶段二：产品概念设计方案（v1.1 定稿） | `docs/02_产品概念设计方案.md` | — | **已完成并通过终审** |
| `TASK-03` | 阶段三：系统详细架构与接口契约设计（v1.0 定稿） | `docs/03_系统详细设计与接口契约.md` | `kimi-k3.2-flash` + 主审 | **已完成并通过终审** |
| `TASK-04` | 阶段三：UI 交互规格与设计系统（v1.0 定稿） | `docs/04_UI交互规格与设计系统.md` | `hy4.1-flash` | **已完成并通过终审** |
| `TASK-05A/B/C` | M0 工程底座 + 4 套规则包 + 7 道 CI 门禁 + 基准语料 | `android/` + `rules/` + `tools/` + `.github/` | 三路 `0.00x` | **已完成并通过终审/门禁**（全绿封板） |
| `SAFE-BUILD` | 本机 ≤75% 功耗与散热限流底座 | `android/gradle.properties` + `tools/safe_local_build.ps1` | 主审落地 | **已完成并通过终审/门禁**（12/16 核、BelowNormal、单实例生效中） |
| `TASK-06A` | M1：`:core-data` Room/FTS5/多副本聚合/Tink 密钥库/规则加载器 | `android/core-data/` | `deepseek-v4.1-flash` (0.00x) | **已完成并通过终审/门禁** |
| `TASK-06B` | M1：`:core-parser` 探针/OOXML/PDF/APK/ZIP/Torrent/PaddleOCR 适配接口 | `android/core-parser/` | `hy4.1-flash` (0.00x) | **已完成并通过终审/门禁** |
| `TASK-06C` | M1：`:core-storage` L0–L3 收录/稳定防抖/即时找回/`SafeFileExecutor` | `android/core-storage/` | `kimi-k3.2-flash` (0.00x) | **已完成并通过终审/门禁** |
| `TASK-07B2` | M1：核心层最终接线与全链路联调 | `android/app/` + `android/core-*` | `0.00x` 免费模型 + 主审 | **已完成并通过终审/门禁** |
| `TASK-07D` | M1：真机反馈问题集中修复 | `android/app/` + `android/feature-*` | `0.00x` 免费模型 + 主审 | **已完成并通过终审/门禁** |
| `TASK-07E` | M1：数据库路径修复与诊断日志完善 | `android/core-data/` + `android/app/` | `0.00x` 免费模型 + 主审 | **已完成并通过终审/门禁** |
| `TASK-07G` | M1：最终打磨与 G7 踩坑防呆门禁落地 | `android/` + `tools/check_android_pitfalls.py` | `0.00x` 免费模型 + 主审 | **已完成并通过终审/门禁** |
| `TASK-08` | M2：BYOK AI 网关、隐私防火墙/预算账本接线与对话能力 | `android/core-ai/` + `android/feature-chat/` | `0.00x` 免费模型 + 主审 | **已完成并通过终审/门禁** |
| `TASK-08C` | M2：App 层接线与 StrictMode 严格模式修复 | `android/app/` | `0.00x` 免费模型 + 主审 | **已完成并通过终审/门禁** |
| `BETA1-UI` | v1.0.0-beta1：精简为 3-Tab（空间 / 助手 / 看板）+ 顶栏齿轮设置页，去除冗余操作按钮与刷屏横幅 | `android/app/` + `android/feature-*` | 主审统筹 + `0.00x` 免费模型 | **已完成并通过终审/门禁** |
| `BETA1-SPACE` | v1.0.0-beta1「空间」页：7 大基础性质分类（软件私有目录聚合折叠）+ 自定义分类文件夹（记忆备注 / 实时搜索 / 转发直达）+ 全机 14,000+ 文件高精准归类与两阶段大模型增强 | `android/feature-classify/` + `android/app/` | 主审统筹 + `0.00x` 免费模型 | **已完成并通过终审/门禁** |
| `BETA1-AGENT` | v1.0.0-beta1「助手」页：agentskills.io 5 大工具技能（检索 / 分类管理 / 文件操作 / 存储体检 / 偏好记忆）、普通对话与查询工作双模式、L1/L2/L3 三级权限（删改走回收箱兜底）、Room v3 偏好记忆与 Android Keystore 加密 | `android/feature-chat/` + `android/core-ai/` + `android/core-data/` | 主审统筹 + `0.00x` 免费模型 | **已完成并通过终审/门禁** |
| `BETA1-BOARD` | v1.0.0-beta1「看板」页：StorageStatsManager 100% 透明存储看板（Top 25，零 UsageStatsManager）+ 大文件 / 精确重复 / 卸载残留 / 烂尾残片体检与预览、回收箱、撤销闭环 | `android/feature-clean/` + `android/core-storage/` | 主审统筹 + `0.00x` 免费模型 | **已完成并通过终审/门禁** |
| `BETA1-SEAL` | v1.0.0-beta1 全量优化与封板：273/273 单测（39 测试集）、G1–G7 全门禁、R8 后 Release APK ~11.1 MB、16KB 页对齐全绿 | `android/` + `.github/workflows/ci.yml` + `tools/` | 主审 | **已完成并通过终审/门禁** |

## 下一阶段：M3（v1.0 正式版）规划入口

M3 目标为交付 `v1.0.0` 正式版，正式立项与派单入口如下：

| 规划方向 | 目标范围与验收要点 | 计划工单前缀 | 当前状态 |
|---|---|---|---|
| 端侧离线 PaddleOCR 真实模型权重 | 接入 PaddleOCR 移动端真实推理权重（约 15–30MB，随包或按需下载），打通 `OcrEngine` 接口；验证无 GMS 机型可用性、16KB 页对齐（评估移除 `--ocr-optional`）与内存/发热约束 | `TASK-09-OCR`（待派发） | 规划中（M3） |
| RAR / 7Z 原生解压 | 补齐 RAR / 7Z 格式原生解压，接入前复用 Zip-Slip / Zip Bomb / 符号链接安全校验并做冲突与空间余量预览，写入操作继续走 Pending Action 两阶段确认 | `TASK-09-ARCHIVE`（待派发） | 规划中（M3） |
| Shizuku 可选只读增强 | 提供可选 Shizuku 只读通道触达 `Android/data`（默认关闭，用户显式授权后启用）；未安装/未授权 Shizuku 时维持 L0 分享收件箱 / L1 诚实降级，不虚标能力 | `TASK-09-SHIZUKU`（待派发） | 规划中（M3） |
| v1.0 正式版发布与手册同步 | 将 `docs/06_用户使用说明书.md` 等文档同步至 3-Tab（空间 / 助手 / 看板）+ 顶栏齿轮新形态；更新 `versionName = 1.0.0` 与正式签名发布流程 | `TASK-10-RELEASE`（待派发） | 规划中（M3） |
