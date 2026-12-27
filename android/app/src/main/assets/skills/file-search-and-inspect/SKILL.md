---
name: file-search-and-inspect
description: 检索文件、查看详情、找关联与重复残留
min_tier: L1_READ_ONLY
tools: search_files, inspect_file_detail, find_related_files, find_duplicates_and_residuals
---

# 文件检索与详情洞察

## 适用场景
用户想找某类文件、定位文件位置、查看大小/时间/来源/路径、查同主题相关文件，或排查重复文件与卸载残留。

## 工具用法
- `search_files`：优先使用关键词、扩展名、来源标签、目录等条件组合检索；先拿到候选 `file_id` 再深入查看。
- `inspect_file_detail`：针对少量目标文件查询完整元数据与摘要，不要对每个候选逐个调用。
- `find_related_files`：基于文件关系与自定义分类查找同主题、同来源或同名版本文件。
- `find_duplicates_and_residuals`：查找重复副本与软件卸载残留线索；结果仅供核对与建议。

## 输出约束
- 引用文件统一使用 `[file:文件ID]`，严禁编造不存在的 fileId、文件名或路径。
- 对重复项与残留项只给出对比与处理建议；用户明确要求处理时，再交由文件操作技能生成待确认提案。
