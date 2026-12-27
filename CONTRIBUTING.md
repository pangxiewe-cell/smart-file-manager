# 贡献指南 · Contributing to 原位 · InSitu

感谢你愿意让原位变得更好。无论是**规则包 PR**、文档修正、Bug 报告还是核心代码，都请先花两分钟阅读本指南。

> 提交贡献即表示你同意以 **GPL-3.0-or-later** 授权你的贡献，并确认内容为你原创或来自兼容许可证的源。

---

## 1. 行为准则与沟通

- 尊重、具体、对事不对人；不发布真实密钥、他人隐私文件、身份证号/银行卡号等敏感数据。
- 报告 Bug 请附：版本/提交、Android 版本与 ROM、复现步骤、期望与实际结果、相关日志（请先脱敏）。
- 功能建议请先对照 `docs/01_需求分析说明书_PRD.md` 的红线与非目标（NG），避免与 Local-First、非破坏性虚拟分类、零遥测、BYOK 等底线冲突。
- 标注 `good first issue` 的条目适合首次贡献。

---

## 2. 如何贡献规则包 PR（最欢迎）

内置规则包位于 `rules/v1/`，社区可扩展的内容包括：

- `download_sources.json`：下载源模板、来源标签、残片后缀与稳定防抖参数；
- `app_signature_rules.json`：软件/游戏模组与依赖资源的 Magic Bytes、扩展名、ZIP 内部清单特征；
- `privacy_rules.json`：三层隐私防火墙目录/命名/内容规则与脱敏占位符；
- `residual_rules.json`：卸载残留「目录 ↔ 包名」映射（P1 预留 Schema）。

### 规则包硬性要求（CI 门禁 G5 自动检查）

1. **编码与大小**：UTF-8 **无 BOM**；单文件 ≤ **1 MB**；严格 JSON（无注释、无尾逗号、无重复键）。
2. **顶层字段**：必须包含正确的 `kind`、`schema_version: "1.0"`、`metadata`（`name` / `author` / `description` / `license` / `exported_at`）以及与 `rules/v1/schemas/*.schema.json` 一致的字段结构（`additionalProperties: false`）。
3. **零密钥字段**：递归禁止键名 `api_key`、`secret`、`client_secret`、`password`、`passwd`、`authorization`、`access_token`、`refresh_token`、`private_key`、`bearer`（忽略大小写与 `_`/`-`）。
4. **零绝对路径**：禁止 `/storage/emulated/`、`/sdcard/`、`C:\` 等盘符、`/data/` 绝对前缀与 `file://`；仅使用相对路径模板或 `<USER_DIR>` 占位。
5. **唯一 ID**：同一规则包内 `id` / `rule_id` 不得重复，推荐使用命名空间前缀（如 `prv.dir.*`、`mod.zip.*`、`res.example.*`）。
6. **RE2/J 兼容正则**：禁止前瞻 `(?=)` / `(?! )`、后顾 `(?<=)` / `(?<! )`、反向引用 `\1`、占有量词、原子组、条件组、递归组与 `\Z`；单个正则长度 ≤ 2000 且非空。
7. **内置敏感规则不可公网化**：`privacy_rules` 中 `builtin=true` 的规则必须 `allow_public_change=false`、`locked_public=true`，且 `outbound_scope` 不得为 `PUBLIC`。
8. **Android/data 通道诚实**：`residual_rules` 中 `root="ANDROID_DATA"` 或 `pattern` 指向 `Android/data` 的项必须 `channel_allowed="L3_SHIZUKU"`，不得标为 L1。
9. **语义诚实**：不虚标能力、不加入规避系统限制或破解 DRM 的规则；规则描述、作者与许可证清晰；`metadata.exported_at` 使用 ISO-8601 时间。

### 规则包 PR 流程

```bash
# 1. 修改或新增 rules/v1/*.json（如涉及字段变更，同步更新 rules/v1/schemas/*.schema.json 与 docs/03 第 4 章说明）
# 2. 本地校验
python3 tools/validate_rules.py

# 3. 确认没有引入明文密钥
python3 tools/check_secrets.py

# 4. 提交 PR，标题示例：rules(privacy): 新增体检/医保关键词模板
```

PR 描述请写明：规则来源/依据、覆盖场景、误报/漏报评估、是否影响已有 ID、是否需要迁移说明。新增字段属于破坏性变更时，必须同步更新 Schema 并提供迁移说明（NFR-O6）。

---

## 3. 本地运行 7 道门禁

提交 PR 前请在本地跑通全部门禁（CI 会再次强制检查，任意一道失败禁止合并）：

```bash
# G2：Manifest 权限白名单 + 零遥测 / okhttp 边界
python3 tools/check_manifest_and_deps.py

# G3：全仓明文密钥扫描
python3 tools/check_secrets.py

# G4：UX Writing 12 类严禁词（strings.xml + .kt）
python3 tools/check_ux_copy.py

# G5：规则包校验
python3 tools/validate_rules.py

# G1：Konsist 架构边界
cd android
./gradlew :architecture-test:test

# G7：核心单测 + Debug 构建
./gradlew :core-domain:test testDebugUnitTest assembleDebug

# G6：Release APK 16KB 页对齐（V1/V2/V3）
./gradlew :app:assembleRelease
cd ..
python3 tools/check_16kb_alignment.py \
  --apk android/app/build/outputs/apk/release/app-release-unsigned.apk \
  --ocr-optional
```

> 脚本全部仅使用 Python 3 标准库，无需 `pip install`。Windows 上请使用真实 Python 3（若 `python3` 不在 PATH，可改用 `python` 或 Git Bash / WSL）。

### 可选：本地生成基准语料

```bash
python3 tools/gen_benchmark_corpus.py \
  --out ./bench_corpus --count 1000 --seed 20261224 \
  --target-size-mb 64 --include-attack-samples
```

`bench_corpus/` 已在 `.gitignore` 中忽略，请勿提交生成的语料文件。

---

## 4. 编码规范

### 4.1 模块与依赖边界（硬性）

- `:core-domain` 必须是纯 Kotlin JVM：**零** `android.*`、`androidx.*`、`okhttp3.*` 依赖。
- 仅 `:core-ai` 允许依赖 OkHttp 与发起网络请求；其他模块禁止 `okhttp3`、`io.ktor`、`org.apache.httpcomponents`、`HttpURLConnection` / `URLConnection`。
- 物理写/删/移 API 仅允许出现在 `:core-storage` 的 `SafeFileExecutor`、`L0InboxWriter`、回收箱与 `storage/share/` 暂存器；其他模块通过接口契约调用。
- 禁止引入统计/广告/崩溃上报/闭源 GMS SDK 与 Apache POI；依赖版本必须固定，不使用 `+` / `latest.release` / `SNAPSHOT`。

### 4.2 Kotlin / Compose

- 包名统一 `me.insitu.files.*`；优先 Kotlin 惯用法、不可变数据类、显式类型边界；协程遵循结构化并发。
- 用户可见文案全部放入 `res/values*/strings.xml`（zh-CN 与 en-US 同步），不在代码中硬编码中文文案；Compose 预览与组件保持可组合、可测试。
- 新增权限、网络调用、写文件路径前先对照 `docs/03_系统详细设计与接口契约.md`；任何红线变更需先改文档与架构测试，而不是绕过门禁。
- 安全相关逻辑（隐私防火墙、Zip 校验、Bencode、状态机、预算账本）必须有纯 JVM 单测（JUnit 5，位于 `:core-domain` 或对应模块 `src/test`），覆盖正常、边界与攻击样本。
- 不提交真实 API Key、keystore、签名密码、`.env` 或个人文件；测试凭据使用占位符。

### 4.3 UX Writing（用户文案）

遵循 `docs/04_UI交互规格与设计系统.md` 第 5 章：

- 删除一律称「移入回收箱」，回收箱内二次确认才称「彻底删除（不可恢复）」；分类称「归类 / 建立索引」，不说「已挪到…」。
- 不制造焦虑：不使用「垃圾」「高危」「一键加速」「安全风险」等恐吓/诱导词；只陈述规则与事实（如「超过 7 天未修改的未完成下载临时文件」）。
- AI 输出标注「建议 / 请核对」，数字与费用标注「估算」，AI 永远不宣称已执行物理操作。
- 能力边界诚实：读不到 `Android/data`、无 Key、Shizuku 不可用、P0 仅识别 RAR/7Z 等均直接说明。
- 运行 `python3 tools/check_ux_copy.py` 确认 0 命中。

### 4.4 Python 工具脚本

- `tools/*.py` 仅使用 Python 3 标准库，跨平台（Windows / Linux / macOS），默认从脚本位置推导仓库根目录并支持 `--root` 覆盖。
- 新增检查逻辑时同步补充自测夹具与文档；不要削弱已有门禁（例如用 `--skip-*` 绕过 CI 检查）。

### 4.5 提交信息与 PR

- 提交信息建议采用 Conventional Commits 前缀：`feat:`、`fix:`、`docs:`、`rules:`、`ci:`、`test:`、`refactor:`、`chore:`。
- 一个 PR 聚焦一件事；说明动机、取舍（Trade-offs）、测试方式与影响的文档。
- 不要强行推送覆盖他人分支；不要修改与本 PR 无关的模块；不要绕过 hooks 或门禁。
- 涉及 UI 变更请附截图或录屏（注意脱敏）；涉及规则包请附 `validate_rules.py` 输出。

---

## 5. 新增解析器 / Provider 预设（进阶贡献）

- **新增文件解析器**：在 `:core-parser` 实现只读解析器，遵循 `docs/03` 第 3.3 节契约；输入使用统一随机读源，禁止持有 Android `Bitmap` 越界；解析失败返回明确错误而不崩溃；补充纯 JVM 单测与基准语料样本。
- **新增 BYOK Provider 预设**：仅通过 `:core-ai` 的 `AiGateway` 配置项扩展（OpenAI 兼容协议、模型名、价格表、Token 估算），不新增网络出口、不内置任何共享 Key、不收集遥测；价格表与提示词模板以 JSON 规则包形式提供并遵循第 2 节校验。
- **新增清理规则**：默认必须进入 Pending Action 预览与回收箱；不得默认勾选用户资产或模组资源；不得静默删除。

---

## 6. 开发环境

- JDK 17、Android SDK 35、Gradle Wrapper 8.10.2（使用 `./gradlew`，不要用本机任意 Gradle 版本）。
- 推荐 Android Studio 打开 `android/` 子目录；命令行构建见 [README.md](README.md)。
- 可选：Android 15 16KB page size 模拟器用于验证 `check_16kb_alignment.py` 与真机冒烟。

再次感谢你的贡献！
