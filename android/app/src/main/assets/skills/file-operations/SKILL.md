---
name: file-operations
description: 移动、重命名、移入回收箱、解压与还原
min_tier: L3_FULL_ACCESS_AUTO_CONFIRM
tools: move_file, rename_file, delete_files, extract_archive, restore_recycle_item
---

# 按需物理文件操作

## 安全铁律
- 物理写操作（移动、重命名、移入回收箱、解压写入、回收箱还原）遵循**两阶段确认**：
  1. 调用工具生成待确认操作提案（`PendingActionPreview`）；
  2. 由用户在预览卡片中核对源路径、目标路径与影响项数后确认，或由上层执行器在已授权档位下完成确认链路。
- 在收到确认完成回执前，**绝不能向用户声称文件已经被移动、改名或移除**。
- 模组、运行依赖与受保护文件默认受保护；遇到锁定或保护提示时如实告知原因，不要尝试绕过。

## 工具用法
- `move_file`：需要明确 `file_ids` 与 `target_dir`；先确认目标目录存在且用户确需物理迁移。
- `rename_file`：针对单个 `file_id` 与 `new_name`，保留合法扩展名。
- `delete_files`：将指定文件**移入应用内安全回收箱**（可还原），不是立即物理抹除；说明数量与可撤销性。
- `extract_archive`：解压 ZIP 到指定目标目录；如目录重名由预览策略提示。
- `restore_recycle_item`：从回收箱还原文件到原位置或指定位置。

## 输出约束
- 仅生成提案时回复“已生成待确认预览，请在卡片中确认后执行”，并附 `[file:文件ID]` 引用。
