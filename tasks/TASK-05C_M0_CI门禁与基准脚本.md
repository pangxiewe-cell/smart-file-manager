# TASK-05C：原位 · InSitu — M0 CI 7 道红线门禁、10,000 文件开源基准语料脚本与开源仓库治理文件

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI（`--model deepseek-v4.1-flash`，`0.00x` 免费）
- **独占写入目录**：仅限 `tools/`、`.github/` 及根目录开源治理文件（`README.md`、`LICENSE`、`PRIVACY.md`、`SECURITY.md`、`CONTRIBUTING.md`、`.gitignore`），严禁修改 `android/`、`rules/`、`docs/`、`CODEBUDDY.md`、`tasks/`
- **上游依据**：`CODEBUDDY.md`、`docs/01_需求分析说明书_PRD.md`（v1.2）、`docs/03_系统详细设计与接口契约.md`（第 1.4 / 6.4 / 7.4 / 7.5 节）、`docs/04_UI交互规格与设计系统.md`（第 5 章 UX Writing 禁词表）

---

## 交付清单

### 1. GitHub Actions 7 道红线 CI 流水线（`.github/workflows/ci.yml`）
- 触发条件：`push` / `pull_request`（`main`）+ `workflow_dispatch`（支持手动一键云端打包 Debug/Release APK 并上传 Artifact 供老板直接下载装手机！）；
- 落地全部 7 道门禁（对齐 `docs/03` 第 7.4 节 G1–G7）：
  - G1：运行 `:architecture-test:test`（Konsist 架构边界）；
  - G2：运行 `python3 tools/check_manifest_and_deps.py`（权限白名单 + 零遥测依赖审计）；
  - G3：密钥与敏感泄露扫描（`tools/check_secrets.py` 或 `gitleaks`）；
  - G4：运行 `python3 tools/check_ux_copy.py`（扫描 `strings.xml` 与 Compose 源码 12 类禁止恐吓词）；
  - G5：运行 `python3 tools/validate_rules.py`（校验 `rules/v1/*.json` 大小、严格 JSON、零密钥字段、零绝对路径、无重复 ID、无 RE2 不兼容语法）；
  - G6：运行 `python3 tools/check_16kb_alignment.py`（校验 Release APK `zipalign -c -P 16` 与 `.so` ELF `0x4000`）；
  - G7：运行 `./gradlew :core-domain:test testDebugUnitTest assembleDebug` 并上传 Debug APK Artifact。

### 2. 纯标准库 Python 3 校验与基准脚本（零第三方 pip 依赖，跨平台可跑）
- `tools/check_manifest_and_deps.py`（校验 `android/app/src/main/AndroidManifest.xml` 不含 9 项禁止权限，校验 `libs.versions.toml` 与所有 `build.gradle.kts` 不含黑名单遥测/闭源 GMS SDK，且除 `:core-ai` 外无 `okhttp` 依赖）
- `tools/check_ux_copy.py`（扫描 `android/` 下 `strings.xml` 与 `.kt` 用户文案，命中 `docs/04` 第 5.2 节严禁恐吓词表即报错退出非 0）
- `tools/check_16kb_alignment.py`（封装 V1/V2/V3 校验：zip 内 `.so` 未压缩检查 + `zipalign -c -P 16` + `llvm-readelf` ELF `LOAD` `Align == 0x4000` 检查）
- `tools/validate_rules.py`（校验 `rules/v1/*.json` 合法性、大小 ≤ 1MB、递归禁密钥字段名、禁绝对路径、唯一 ID、禁 RE2 不兼容前瞻后顾与反向引用）
- `tools/check_secrets.py`（全仓正则扫描硬编码 API Key / 真实 Token，跳过明确占位符）
- `tools/gen_benchmark_corpus.py`（完整实现 `docs/03` 第 7.5 节：支持 `--out`、`--count`、`--seed`、`--target-size-mb`、`--include-attack-samples`，生成 8 类确定性文件：文档/多编码文本/加密与损坏样本、合成图片/模拟发票与身份证校验位文本、合成 APK/伪装扩展名 APK、普通 ZIP/含 `pack.mcmeta` 模组 ZIP/带密码模拟/Zip-Slip 攻击样本包、合法 Bencode `.torrent`、模组文件、音视频头、跨目录精确重复组/95% 近似文本/超过 7 天烂尾下载残片/模拟卸载残留目录，并输出 `manifest_ground_truth.json`）

### 3. 开源仓库治理文件（项目根目录，严格对齐 PRD NFR-O1～O8）
- `README.md`（中文为主含英文核心介绍：产品定位「原位 · InSitu」、核心特性、4 条安全与隐私底线、目录结构、本机 Android Studio 与 GitHub Actions 云端打包指南、开源协议与文档索引）
- `LICENSE`（GNU General Public License v3.0 完整文本）
- `PRIVACY.md`（零官方云端、权限透明披露表含 `MANAGE_EXTERNAL_STORAGE` 与 `QUERY_ALL_PACKAGES` 仅本地用途、三层隐私防火墙说明）
- `SECURITY.md`（漏洞披露流程、Zip-Slip/Keystore/隐私隔离安全模型）
- `CONTRIBUTING.md`（如何贡献规则包 PR、如何跑 7 道门禁、编码规范）
- `.gitignore`（Android/Gradle/IDE/Python/OS/`.env`/签名 keystore/基准语料临时输出）

---

## 验收自检
- [ ] 仅写入 `tools/`、`.github/` 与根目录开源文件；
- [ ] 所有 Python 脚本均使用标准库（不依赖 `pip install`），语法正确（`py_compile` 无错）；
- [ ] 全文件无明文 API Key；
- [ ] 汇报生成文件清单与脚本功能自检结果。
