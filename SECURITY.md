# 安全策略 · Security Policy

> **原位 · InSitu**（`me.insitu.files`）— 本地优先的文件管理工具，安全模型以「最小权限、零外发默认、写操作可撤销、失败默认拒绝」为核心。

---

## 1. 支持版本

| 版本 | 状态 | 安全更新 |
|---|---|---|
| `main` 分支（M0 开发基线） | 开发中 | 是（修复随最新提交/预发布构建提供） |
| 已发布 GitHub Releases / F-Droid 版本 | 以 Release 说明为准 | 是（仅最新稳定版） |
| 旧版本或自行修改的分支 | 不保证 | 否 |

---

## 2. 漏洞报告流程

**请不要在公开 Issue、Discussion 或 PR 中披露可利用细节、真实 API Key 或个人敏感文件。**

1. 优先使用 GitHub 仓库的 **Private Vulnerability Reporting / Security Advisory**（Security → Report a vulnerability）私下提交。
2. 若该功能暂不可用，请通过仓库维护者公开资料中的私密联系方式报告，并在标题注明 `[SECURITY]`。
3. 报告请尽量包含：
   - 受影响版本/提交哈希、设备 Android 版本与 ROM；
   - 漏洞类型与影响面（例如隐私防火墙绕过、Zip-Slip、路径越界、密钥泄露、网络白名单绕过）；
   - 最小复现步骤或概念验证（请使用合成测试数据，**不要附真实身份证号、真实密钥或他人文件**）；
   - 你希望的修复时限或公开计划（如有）。
4. 维护者响应目标：
   - **72 小时内**确认收到并给出初步分级；
   - **7 天内**给出修复计划或缓解建议；
   - 修复发布后与报告者协商公开披露时间，默认在修复发布后 **90 天**或双方约定时间公开致谢（如你希望匿名请说明）。
5. 请在修复发布前避免公开细节，也避免对生产设备或他人设备进行未授权测试。

### 安全研究安全港（Safe Harbor）

我们欢迎善意安全研究：只要你不访问他人数据、不破坏服务、不进行大规模扫描或 DoS、不公开未修复细节，并给维护者合理修复时间，我们将视其为合规研究，不因此追究责任。本应用没有官方云端服务，请仅在你自己的设备与本地测试环境中测试。

---

## 3. 安全模型与红线

### 3.1 网络隔离与零遥测

- **唯一联网出口**：仅 `:core-ai` 模块允许依赖 OkHttp 并发起网络请求；`:core-domain` 为纯 Kotlin JVM，禁止 `android.*`、`androidx.*`、`okhttp3.*`；其他模块禁止 `okhttp3`、`io.ktor`、`org.apache.httpcomponents` 与 `HttpURLConnection` / `URLConnection`。
- **CI 强制**：门禁 G1（Konsist 架构测试）与 G2（`tools/check_manifest_and_deps.py` 扫描 `libs.versions.toml` 与所有 `build.gradle.kts`）静态阻断越界依赖；黑名单覆盖 Firebase Analytics/Crashlytics/Messaging、Play Services Ads/Analytics/Measurement、Sentry、Bugly、Umeng、JPush、ByteDance AppLog、Apache POI。
- **零遥测**：不集成统计、广告、崩溃上报、推送 SDK；无 WebView、无远程配置、无静默更新。
- **请求目标**：仅限用户配置的 BYOK Provider 端点与用户显式触发的开源模型包下载地址；未配置 Provider 时 0 外发连接。

### 3.2 密钥与敏感数据保护

- API Key 通过 Android Keystore 托管密钥 + Tink AES-256-GCM 加密存储于 DataStore；明文不落盘、不进日志、不进备份、不导出。
- 应用内禁止硬编码任何真实 API Key；CI 门禁 G3（`tools/check_secrets.py`）扫描全仓疑似 `sk-`、`ghp_`、`AKIA`、`AIza`、Slack、JWT、Bearer、私钥块与硬编码赋值，跳过明确占位符（`YOUR_API_KEY`、`${API_KEY}`、`sk-xxxx...` 等）。
- `android:allowBackup="false"` + `data_extraction_rules.xml` 排除密钥与隐私数据备份/迁移。
- 外发审计日志不记录 API Key、Authorization 头、完整提示词正文与敏感原文。
- 规则包与配置导入拒绝包含 `api_key`、`secret`、`password`、`token` 等密钥字段名的 JSON（G5 递归扫描）。

### 3.3 隐私防火墙与脱敏（Fail-Closed）

- 三层规则（目录 / 命名与类型 / 内容正则）任意命中即敏感，默认 `LOCAL_ONLY`；内置敏感模板 `builtin=true`、`locked_public=true`、`allow_public_change=false`，UI 与配置层双重禁止改为公网。
- 规则求值异常、正则异常或超时 → 默认拦截外发并记录错误（fail-closed），不崩溃、不降级为放行。
- 内容正则在 RE2/J 上线性执行，规则导入阶段（G5 `tools/validate_rules.py`）静态拒绝前瞻/后顾、反向引用、占有量词、原子组、条件组、递归组与 `\Z` 等不兼容语法，防止 ReDoS。
- 外发文本脱敏：身份证号（GB 11643 校验位）、银行卡号（Luhn）、手机号、邮箱等替换为 `[ID_1]` / `[CARD_1]` / `[PHONE_1]` / `[EMAIL_1]`；映射仅存在内存，不落盘、不写日志。
- Token 预算默认日 100,000 / 月 2,000,000 硬熔断，达到上限即暂停外发；本地功能继续可用。

### 3.4 安全文件执行与 Zip-Slip / Zip-Bomb 防护

- **唯一物理写入口**：仅 `:core-storage` 内的 `SafeFileExecutor`、L0 收件箱写入器、回收箱与分享副本暂存器允许调用文件写/删/移 API（Konsist 与字节码规则双重约束）。
- **两阶段确认**：删除、移动、重命名、批量清理、残留清理、解压写入必须生成 `PendingAction` 并经可视化预览卡片确认；执行器层再次硬拒绝 `protected=true`（模组/敏感/收藏/系统目录）或过期/被篡改的 Pending Action。
- **可撤销兜底**：软删除移入应用内安全回收箱，默认保留 7 天；操作审计日志记录执行结果与幂等键。
- **Zip-Slip 校验**：拒绝 `../`、绝对路径、Windows 反斜杠越界、规范化后越出目标目录的条目，以及符号链接/硬链接条目。
- **Zip-Bomb 校验**：压缩比与展开总大小双阈值拦截，超限中止解压且不写入任何文件。
- **跨卷移动原子性**：同卷 rename；跨卷采用「临时名复制 → fsync → SHA-256 校验 → 改名 → 删源」，失败时保留源文件并清理 `.insitu_tmp_*`。
- **基准攻击语料**：`tools/gen_benchmark_corpus.py --include-attack-samples` 生成 Zip-Slip（`../`、嵌套、绝对路径、反斜杠）、符号链接与高压缩比 Zip-Bomb 样本用于回归测试。

### 3.5 供应链与可复现构建

- 固定依赖版本（Gradle 8.10.2、AGP 8.7.3、Kotlin 2.0.21 等），禁止动态版本与 SNAPSHOT（G2 检查 `libs.versions.toml` 与 `build.gradle.kts`）。
- 不依赖私有仓库；适配 F-Droid 可复现构建要求；发布 APK 附 SHA-256。
- 第三方原生库（`sqlite-bundled`、PaddleOCR 推理引擎等）须满足 Android 15 16KB 页对齐，由门禁 G6（`tools/check_16kb_alignment.py`）校验 `zipalign -c -P 16`、APK 内 `.so` 未压缩且数据偏移 16KB 对齐、每个 `.so` ELF `PT_LOAD` 段 `p_align == 0x4000`；不满足即阻断发版。
- 开源协议 GPL-3.0-or-later；第三方许可证与重编脚本保留在 `third_party/` 并在应用「开源许可」页展示。

### 3.6 发布签名与 Keystore

- 发布签名 keystore 与密码**绝不提交到仓库**（`.gitignore` 排除 `*.keystore`、`*.jks`、`*.p12`、`keystore.properties`、`.env`）。
- GitHub Actions 手动发布构建可通过仓库 Secrets（`INSITU_KEYSTORE_BASE64`、`INSITU_KEYSTORE_PASSWORD`、`INSITU_KEY_ALIAS`、`INSITU_KEY_PASSWORD`）注入签名材料，仅在该次运行临时解码使用，不写入 Artifact。
- 丢失签名密钥将无法对已发布版本升级；请由维护者离线备份并限制访问。

---

## 4. 已知边界与不在范围

- 第三方 BYOK 模型服务端、局域网端点或用户自建代理的安全由其运营者负责；原位保证的是「本机侧不越权外发、不泄露密钥」。
- Root 后的设备、被恶意软件控制的操作系统、物理接触攻击（未加密的已解锁设备）不在防护范围内。
- P0 不申请 `REQUEST_INSTALL_PACKAGES`，应用内不直接触发 APK 安装；安装行为由系统包安装器完成。
- 应用不做 AV/恶意软件查杀；对压缩包与文件仅做结构安全校验（越界/炸弹/链接），不对内容做杀毒承诺。
- `Android/data` 在 P0 不可读属于 Android 系统限制，不是可绕过缺陷；P1 Shizuku 通道需用户显式授权且保持只读。

---

## 5. 安全相关 CI 门禁一览

| 门禁 | 脚本 / 任务 | 防护目标 |
|---|---|---|
| G1 | `./gradlew :architecture-test:test` | 模块依赖与网络/写 API 边界 |
| G2 | `python3 tools/check_manifest_and_deps.py` | 权限白名单、禁止 SDK、okhttp 仅限 `:core-ai` |
| G3 | `python3 tools/check_secrets.py` | 全仓明文密钥与 Token 泄露 |
| G4 | `python3 tools/check_ux_copy.py` | 防误导/恐吓文案（间接防止诱导用户误删） |
| G5 | `python3 tools/validate_rules.py` | 规则包密钥字段、绝对路径、RE2 安全与内置锁 |
| G6 | `python3 tools/check_16kb_alignment.py` | Release APK 16KB 页对齐（V1/V2/V3） |
| G7 | `./gradlew :core-domain:test testDebugUnitTest assembleDebug` | 核心安全逻辑单测与构建 |

感谢你帮助原位变得更安全。
