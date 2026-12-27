# 原位 · InSitu — 内建开源规则包（v1）

本目录是「原位 · InSitu」（`me.insitu.files`）的开源规则包与 JSON Schema 规范。所有规则均为**本地只读配置**：用于虚拟分类、来源打标、模组保护、隐私防火墙与（P1）卸载残留候选发现，绝不改变文件物理路径，也不上传任何文件内容或规则命中记录。

## 目录结构

```
rules/
├── README.md                              # 本文件（贡献指南与红线说明）
└── v1/
    ├── download_sources.schema.json       # 下载源 / 本机生成源 / 残片防抖 Schema
    ├── app_signature_rules.schema.json    # 模组与依赖资源特征签名 Schema
    ├── privacy_rules.schema.json          # 三层隐私防火墙与脱敏 Schema
    ├── residual_rules.schema.json         # P1 卸载残留包名目录映射 Schema
    ├── download_sources.json              # 下载源与本机生成源首版生产规则（增强 A/B）
    ├── app_signature_rules.json           # Magic Bytes / 模组 / APK 家族特征首版生产规则
    ├── privacy_rules.json                 # 三层禁止外发与脱敏占位符首版生产规则
    └── residual_rules.json                # P1 卸载残留社区示例规则库
```

## Schema 规范与加载契约

- 全部遵循 **JSON Schema Draft 2020-12**，`$schema` / `$id` 仅作本地标识（加载器使用本地 Schema 注册表，禁止远程 `$ref` 拉取）。
- 所有对象层强制 `additionalProperties: false`；未知字段默认整包拒绝，防止 `regex` 写成 `regx` 这类拼写错误静默失效。
- 4 个 Schema 与 `docs/03_系统详细设计与接口契约.md` 第 4 章对应；每个规则文件顶层固定含 `kind`、`schema_version: "1.0"`、`metadata`。
- 加载顺序（`:core-data`）：单文件 ≤ 1MB 且 UTF-8 无 BOM → 严格 JSON 解析（无注释/尾逗号）→ 密钥字段递归黑名单扫描 → Schema 校验 → 语义与线性安全二次校验 → 差异预览与用户确认 → 单事务整体落库或回滚。
- 语义二次校验要点：
  1. 所有 `REGEX` 用 `com.google.re2j.Pattern.compile` 编译，拒绝空模式与长度 > 2000 字符的模式；
  2. `builtin=true` 且 `allow_public_change=false` 的内置敏感规则，`outbound_scope` 不得为 `PUBLIC`（Schema `lockGuard` 在写库前即阻断）；
  3. `residual_rules` 中 `root="ANDROID_DATA"` 的目录项 `channel_allowed` 必须且只能为 `L3_SHIZUKU`；
  4. 路径模板一律相对路径或 `<USER_DIR>` 占位，禁止本机绝对前缀与盘符；
  5. 包内 `id` / `rule_id` 不得重复；`mappings[].package_name` 不得为 `me.insitu.files`，不得指向 `.insitu_recycle` 或 `Documents/InSitu`。

### 与 docs/03 第 4 章的两处实现说明（透明记录）

1. `privacy_rules.schema.json` 的 `$defs.baseRuleProps.required` 移除了 `"extensions"`：原文档中该公共 `required` 含 `extensions`，但 `dirRule` 自身 `properties` 不含 `extensions` 且开启 `additionalProperties: false`，导致按 Draft 2020-12 语义 `dirRule` 无解（既必须含 `extensions` 又禁止含 `extensions`）。`nameRule` 与 `contentRule` 各自 `required` 仍显式要求 `extensions`，故移除公共项后与文档自身 4.4.2 示例完全一致，且不改变任何具体规则的必填集合。
2. `TASK-05B` 中「`app_display_name` / `dir_pattern` / `user_asset_risk`」为面向人的字段描述；落到 docs/03 第 4 章严格 Schema 时分别对应 `mappings[].app_hint`、`mappings[].dir_patterns[]`（含 `pattern` 与 `confidence`）、以及顶层 `user_asset_extensions` + `mappings[].evidence_note` 的资产风险约束。因 Schema 为 `additionalProperties: false`，禁止另加同名字段。

## 规则包要点

| 规则包 | 条目统计 | 关键保护 |
|---|---|---|
| `download_sources.json` | 17 个来源模板 + 11 个残片后缀 + 烂尾规则 + 6 项稳定窗口 | 国内网盘来源标签（增强 A）、`seeding_no_move` 做种不挪窝、烂尾残片 >7 天可调（增强 B） |
| `app_signature_rules.json` | 31 条特征签名 | Magic Bytes、模组清单、`REQUIRE_MINECRAFT_PACK_FORMAT_OR_SIBLING` 防误判、全部 `exclude_if_apk=true` |
| `privacy_rules.json` | 4 目录 + 4 命名 + 8 内容 + 6 脱敏 | 内置规则 `builtin=true` / `allow_public_change=false` / `outbound_scope=LOCAL_ONLY`，RE2/J 线性正则 |
| `residual_rules.json` | 12 组包名映射 + 21 个用户资产扩展名 | `ANDROID_DATA` 仅 `L3_SHIZUKU`，低置信与含用户资产默认不勾选 |

> `app_signature_rules.json` 中 PDF/PNG/JPEG/MP4/RAR/7Z/ZIP 等通用容器指纹以极低置信（0.05–0.12）登记，仅作为 `FileProbe` 证据库与扩展名纠偏依据；模组保护必须由专属扩展名/Magic（如 GGUF/ELF/字体/VPK）或 ZIP 内部清单组合规则触发，避免普通文档/图片被误保护。ONNX 为 protobuf 容器无固定文件头魔数，按扩展名与模型目录联合识别，不伪造魔数。

## PR 贡献指南

1. **只改 `rules/`**：新增或修订条目请保持 UTF-8 无 BOM、标准 JSON（0 注释、0 尾逗号），单文件 < 1MB。
2. **先跑校验**，再提交 PR：
   ```powershell
   Get-ChildItem -Recurse -Filter *.json rules/v1 | ForEach-Object {
     $null = Get-Content -Raw -Encoding UTF8 $_.FullName | ConvertFrom-Json
   }
   ```
   同时逐包对照 `rules/v1/schemas/*.schema.json` 做 Draft 2020-12 校验（CI 门禁含同一套校验）。
3. **红线（整包拒绝，无例外）**：
   - 严禁任何密钥类字段名：`apikey`、`secret`、`clientsecret`、`password`、`passwd`、`authorization`、`accesstoken`、`refreshtoken`、`privatekey`、`bearer`（键名转小写并去掉 `_`/`-` 后匹配）；
   - 严禁本机绝对路径：`/storage/emulated/`、`/data/` 绝对前缀、`C:\` 等盘符；路径模板一律相对共享存储根或 `<USER_DIR>` 占位；
   - 严禁 RE2/J 不支持的语法：前瞻 `(?=...)` / `(?!...)`、后顾 `(?<=...)` / `(?<!...)`、反向引用 `\1` 等；正则须线性时间、长度 ≤ 2000 字符；
   - 严禁把内置强敏感规则改为 `PUBLIC` 或 `allow_public_change: true`；
   - 严禁为 `ANDROID_DATA` 配置 `L1` 通道（系统硬墙下不可读，只能诚实降级 L0 分享收件箱或 P1 `L3_SHIZUKU`）；
   - 严禁将 `me.insitu.files` 或 `.insitu_recycle` / `Documents/InSitu` 写入卸载残留映射；
   - 严禁破坏 BT 保种目录路径（`seeding_no_move` 只读原则）。
4. **新增来源模板**：填写 `id`、`name`、`category_hint`、`path_templates`、`source_tag`、`channel_preference`、`saf_selectable`、`android_data_private`、`stability_profile`、`notes`；私有缓存目录请单独建条目并标记 `android_data_private: true` 与 `["L0", "L3"]`。
5. **新增模组签名**：必须 `protected_by_default: true`、`exclude_if_apk: true`；仅含通用 `manifest.json` 的规则必须使用 `REQUIRE_MINECRAFT_PACK_FORMAT_OR_SIBLING`；目录特征单独命中时置信度不得高于 0.6。
6. **新增残留映射**：`dir_patterns[].pattern` 为相对路径；共享存储按证据强弱给 `HIGH`/`MEDIUM`/`LOW`，含用户资产目录统一 `LOW` 并在 `evidence_note` 说明资产告警；`ANDROID_DATA` 精确包名目录方可给 `HIGH`，且通道固定 `L3_SHIZUKU`。`com.example.*` 为虚构格式示范包名，请勿当作真实应用特征直接启用。
7. **版本策略**：`schema_version` 保持 `"1.0"` 直至出现不兼容字段变更；破坏性变更另起 `rules/v2/` 目录，不覆写 v1。
