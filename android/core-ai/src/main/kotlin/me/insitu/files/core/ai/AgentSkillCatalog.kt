package me.insitu.files.core.ai

data class AgentSkillSpec(
    val name: String,
    val description: String,
    val minTier: AssistantAuthorityTier,
    val toolNames: List<String>,
    val bodyMarkdown: String
)

/** 轻量 SKILL.md 解析器：仅解析 YAML frontmatter 常用标量与 tools 列表，不引入外部 YAML 依赖。 */
object AgentSkillParser {

    fun parse(markdown: String): AgentSkillSpec? {
        val normalized = markdown.removePrefix("\uFEFF").replace("\r\n", "\n")
        val lines = normalized.lines()
        val startFence = lines.indexOfFirst { it.isNotBlank() }
        if (startFence < 0 || lines[startFence].trim() != "---") return null
        val endFence = (startFence + 1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: return null

        val scalars = HashMap<String, String>()
        val tools = ArrayList<String>()
        var currentKey: String? = null

        for (rawLine in lines.subList(startFence + 1, endFence)) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            if (line.startsWith("- ") && currentKey == "tools") {
                val item = unquote(line.removePrefix("- ").trim())
                if (item.isNotBlank() && item !in tools) tools.add(item)
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            currentKey = key
            when (key) {
                "tools" -> {
                    val clean = value.removePrefix("[").removeSuffix("]").trim()
                    if (clean.isNotEmpty()) {
                        for (part in clean.split(',', '，')) {
                            val item = unquote(part.trim())
                            if (item.isNotBlank() && item !in tools) tools.add(item)
                        }
                    }
                }
                else -> scalars[key] = unquote(value)
            }
        }

        val name = scalars["name"].orEmpty().trim()
        if (name.isEmpty()) return null
        val description = scalars["description"].orEmpty().trim()
        val minTier = parseTier(scalars["min_tier"] ?: scalars["mintier"])
        val body = lines.subList(endFence + 1, lines.size).joinToString("\n").trim()
        return AgentSkillSpec(
            name = name,
            description = description,
            minTier = minTier,
            toolNames = tools.toList(),
            bodyMarkdown = body
        )
    }

    private fun parseTier(raw: String?): AssistantAuthorityTier {
        val value = raw?.trim()?.uppercase().orEmpty()
        if (value.isEmpty()) return AssistantAuthorityTier.L1_READ_ONLY
        return when (value) {
            "L1" -> AssistantAuthorityTier.L1_READ_ONLY
            "L2" -> AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS
            "L3" -> AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
            else -> runCatching { AssistantAuthorityTier.valueOf(value) }
                .getOrDefault(AssistantAuthorityTier.L1_READ_ONLY)
        }
    }

    private fun unquote(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 2) {
            if ((trimmed.startsWith('"') && trimmed.endsWith('"')) ||
                (trimmed.startsWith('\'') && trimmed.endsWith('\''))
            ) {
                return trimmed.substring(1, trimmed.length - 1).trim()
            }
        }
        return trimmed
    }
}

/** 基于渐进披露（Progressive Disclosure）的技能目录：L1 目录摘要 + 按需激活 SKILL.md 正文。 */
class AgentSkillCatalog(
    private val skills: List<AgentSkillSpec>
) {

    fun buildDiscoveryPrompt(): String {
        if (skills.isEmpty()) return "（当前无可用技能目录）"
        return buildString {
            appendLine("可用技能目录（按需调用 load_skill(name) 加载完整说明）：")
            for (skill in skills) {
                append("- ").append(skill.name).append(": ").append(skill.description).append('\n')
            }
        }.trimEnd()
    }

    fun matchRelevantSkills(userInput: String, maxSkills: Int = 2): List<AgentSkillSpec> {
        if (userInput.isBlank() || maxSkills <= 0 || skills.isEmpty()) return emptyList()
        val lower = userInput.lowercase()
        val scored = ArrayList<Pair<AgentSkillSpec, Double>>()
        for (skill in skills) {
            val score = scoreSkill(skill, lower)
            if (score > 0.0) scored.add(skill to score)
        }
        return scored
            .sortedWith(compareByDescending<Pair<AgentSkillSpec, Double>> { it.second })
            .take(maxSkills)
            .map { it.first }
    }

    fun getSkill(name: String): AgentSkillSpec? {
        val target = name.trim()
        if (target.isEmpty()) return null
        return skills.firstOrNull { it.name == target }
    }

    private fun scoreSkill(skill: AgentSkillSpec, lowerInput: String): Double {
        var score = 0.0
        if (skill.name.isNotBlank() && skill.name.lowercase() in lowerInput) score += 12.0
        val keywords = SKILL_INTENT_KEYWORDS[skill.name].orEmpty()
        for (kw in keywords) {
            if (kw.isNotEmpty() && kw in lowerInput) {
                score += if (kw.length >= 2) 2.0 else 1.0
            }
        }
        if (keywords.isEmpty()) {
            // 自定义扩展技能：用名称中的英文语义词与描述片段做通用匹配
            val nameTokens = skill.name.lowercase().split('-')
                .filter { it.length >= 4 && it !in GENERIC_NAME_TOKENS }
            for (token in nameTokens) {
                if (token in lowerInput) score += 2.0
            }
            if (skill.description.isNotBlank() && skill.description in lowerInput) score += 1.0
        }
        return score
    }

    private val GENERIC_NAME_TOKENS = setOf("file", "and", "with", "from", "skill")

    private val SKILL_INTENT_KEYWORDS: Map<String, List<String>> = mapOf(
        "file-search-and-inspect" to listOf(
            "搜索", "查找", "检索", "找一下", "帮我找", "在哪", "哪些", "详情", "属性",
            "关联", "相关文件", "重复", "残留", "相似", "同名", "search", "find", "duplicate", "residual", "inspect"
        ),
        "custom-category-organizer" to listOf(
            "自定义分类", "分类", "归类", "归入", "整理", "聚类", "收藏", "标签分类",
            "目录视图", "category", "categorize", "organize", "cluster", "favorite"
        ),
        "file-operations" to listOf(
            "移动", "挪到", "移到", "重命名", "改名", "删掉", "移入回收", "回收箱",
            "解压", "解包", "还原", "恢复回收", "move", "rename", "delete", "extract", "unzip", "restore"
        ),
        "storage-and-scan" to listOf(
            "存储", "空间", "容量", "占用", "剩余多少", "扫描", "重新索引", "刷新索引",
            "storage", "space", "capacity", "scan"
        ),
        "preference-memory" to listOf(
            "记住", "偏好", "以后都", "下次都", "我的习惯", "规矩", "忘掉这条", "长期记忆",
            "preference", "remember"
        )
    )
}
