# TASK-05B：原位 · InSitu — M0 内建 4 套开源 JSON 规则包与 JSON Schema 规范落地

- **派发人**：项目总负责人
- **执行方**：WorkBuddy CLI（`--model hy4.1-flash`，`0.00x` 免费）
- **独占写入目录**：仅限 `rules/` 目录（严禁修改 `android/`、`docs/`、`tools/`、`.github/` 及根目录文件）
- **上游依据**：`CODEBUDDY.md`、`docs/03_系统详细设计与接口契约.md`（第 4 章全套 Schema 定义）

---

## 交付清单（全部位于 `rules/` 下，严格 UTF-8 无 BOM、标准 JSON 无注释无尾逗号）

1. `rules/v1/schemas/download_sources.schema.json`
2. `rules/v1/schemas/app_signature_rules.schema.json`
3. `rules/v1/schemas/privacy_rules.schema.json`
4. `rules/v1/schemas/residual_rules.schema.json`
   - 以上 4 套 Schema 必须与 `docs/03` 第 4 章保持严格一致（JSON Schema Draft 2020-12，`additionalProperties: false`）。
5. `rules/v1/download_sources.json`（首版生产可用规则）：
   - 覆盖微信（`Download/WeiXin`、`Pictures/WeiXin`、`DCIM/WeiXin`）、QQ（`Download/QQ`、`Pictures/QQ`）、系统下载（`Download`）、国内主流网盘（百度 `BaiduNetdisk`、夸克 `Quark/Download`、阿里云盘 `Download/AliYunPan`、迅雷 `ThunderDownload`、123云盘 `Download/123pan`）、BT 保种目录模板（标注 `seeding_no_move` 保护）、本机生成源（截屏 `DCIM/Screenshots` & `Pictures/Screenshots`、相机 `DCIM/Camera`、5 大国产 ROM 录音机目录如 `Recordings` / `MIUI/sound_recorder` / `Music/Recordings` / `Sounds/CallRecord`、Obsidian 共享笔记库模板、本地 AI 输出目录模板）；
   - 未完成下载残片后缀清单（`.crdownload` / `.part` / `.tmp` / `.!bt` / `.!qb` / `.aria2` / `.xltd` 等）+ 烂尾清理默认规则（> 7 天可调）+ 稳定窗口防抖配置（`stability_policy`）。
6. `rules/v1/app_signature_rules.json`（首版生产可用规则）：
   - Magic Bytes 文件头指纹（ZIP/APK/RAR/7Z/PDF/PNG/JPEG/MP4/ELF/GGUF/ONNX/TTF/OTF）；
   - 软件/游戏模组与依赖资源扩展名与目录规则（`.mcpack`/`.mcworld`/`.mcaddon`/`.mcmeta`/`.obb`/`.pak`/`.vpk`/`.gguf`/`.onnx`/`.safetensors`/`.ttf`/`.otf`）；
   - ZIP 内部清单特征签名（`pack.mcmeta`、`fabric.mod.json`、`quilt.mod.json`、`modinfo`、`AndroidManifest.xml`、`resources.arsc`、`manifest.json` 组合判定）；
   - APK / APKS / XAPK 分包识别规则。
7. `rules/v1/privacy_rules.json`（首版生产可用规则）：
   - 三层禁止外发规则（目录模板、文件名关键词模板如身份证/护照/体检/病历/银行流水/工资/合同/简历/成绩单、RE2/J 线性安全内容正则：18 位身份证、银行卡、手机号、邮箱、医疗/财务关键词）；
   - 内置敏感模板显式锁定 `builtin: true`、`allow_public_change: false`、`outbound_scope: "LOCAL_ONLY"`；
   - 脱敏占位符规则（`[ID_n]`、`[CARD_n]`、`[PHONE_n]`、`[EMAIL_n]`）。
8. `rules/v1/residual_rules.json`（P1 卸载残留开源特征库 Schema + 首批社区示例规则）：
   - 区分共享存储 L1 常规通道规则与 `Android/data`（显式限定 `channel_allowed: "L3_SHIZUKU"`）规则；
   - 每条规则均包含 `package_name`、`app_display_name`、`dir_pattern`（相对路径，严禁 `/storage/emulated/` 绝对前缀）、`confidence`、`user_asset_risk`。
9. `rules/README.md`：面向开源社区的规则包 PR 贡献指南、Schema 规范、禁止包含密钥与本机绝对路径的红线说明。

---

## 验收自检
- [ ] 仅写入 `rules/` 目录；
- [ ] 全部 JSON 文件可用 `ConvertFrom-Json` / Python `json.load` 严格解析（0 注释、0 尾逗号）；
- [ ] 所有文件单文件 < 1MB，0 密钥字段名（`apikey`/`secret`/`password`/`token` 等），0 本机绝对路径（`/storage/emulated/`、`C:\` 等）；
- [ ] 所有正则兼容 RE2/J（无前瞻/后顾 `(?=...)`/`(?!...)`/`(?<=...)` 与反向引用 `\1`）。
