---
name: preference-memory
description: 记录、查询与管理用户的长期偏好规则
min_tier: L1_READ_ONLY
tools: save_user_preference, list_user_preferences, delete_user_preference
---

# 用户长期偏好记忆

## 适用场景
用户明确表达长期习惯或规则，例如“以后发票都放到财务分类”“记住我偏好按项目归类”“看看我定过哪些规则”“忘掉刚才那条偏好”。

## 工具用法
- `save_user_preference`：把一条清晰、可执行的偏好规则原样或精炼保存（如 `发票报销类文件优先归入 财务/票据`）；不要把一次性闲聊误存为长期规则。
- `list_user_preferences`：列出当前全部已保存偏好，回答用户关于“我设定过什么”的问题。
- `delete_user_preference`：按偏好 ID 或精确内容移除用户明确不要的偏好；删除前先核对目标条目。

## 与分类协作
- 后续整理或聚类时，优先遵循已保存偏好中指定的分类路径与排除条件。
- 偏好冲突时以用户最新、最明确的一条表达为准，并简要说明采用了哪条规则。
