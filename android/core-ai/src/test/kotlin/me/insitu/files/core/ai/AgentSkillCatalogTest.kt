package me.insitu.files.core.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class AgentSkillCatalogTest {

    private fun builtinSpecs(): List<AgentSkillSpec> {
        val root = File("../app/src/main/assets/skills")
        assertTrue(root.isDirectory, "expected assets skills dir at ${root.absolutePath}")
        val dirs = listOf(
            "file-search-and-inspect",
            "custom-category-organizer",
            "file-operations",
            "storage-and-scan",
            "preference-memory"
        )
        return dirs.map { dir ->
            val file = File(root, "$dir/SKILL.md")
            assertTrue(file.isFile, "missing ${file.absolutePath}")
            AgentSkillParser.parse(file.readText(Charsets.UTF_8))!!
        }
    }

    @Test
    fun `AgentSkillParser handles frontmatter scalar tools list and body`() {
        val raw = """
            ---
            name: demo-skill
            description: "演示技能描述"
            min_tier: L2_LOGICAL_AUTONOMOUS
            tools: tool_a, tool_b, tool_c
            ---

            # 标题

            第一行说明。
            第二行说明。
        """.trimIndent()
        val spec = AgentSkillParser.parse(raw)!!
        assertEquals("demo-skill", spec.name)
        assertEquals("演示技能描述", spec.description)
        assertEquals(AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS, spec.minTier)
        assertEquals(listOf("tool_a", "tool_b", "tool_c"), spec.toolNames)
        assertTrue(spec.bodyMarkdown.startsWith("# 标题"))
        assertTrue(spec.bodyMarkdown.contains("第二行说明"))
        assertTrue(spec.bodyMarkdown.contains("\n"))

        val yamlList = AgentSkillParser.parse(
            "---\nname: y\ndescription: y desc\nmin_tier: L1\ntools:\n  - a_tool\n  - b_tool\n---\nbody"
        )!!
        assertEquals(AssistantAuthorityTier.L1_READ_ONLY, yamlList.minTier)
        assertEquals(listOf("a_tool", "b_tool"), yamlList.toolNames)
        assertEquals("body", yamlList.bodyMarkdown)

        assertNull(AgentSkillParser.parse("no frontmatter"))
        assertNull(AgentSkillParser.parse("---\ndescription: missing name\n---\nbody"))
    }

    @Test
    fun `builtin SKILL md assets parse with exact tool lists`() {
        val specs = builtinSpecs()
        assertEquals(5, specs.size)
        assertEquals("file-search-and-inspect", specs[0].name)
        assertEquals(
            listOf("search_files", "inspect_file_detail", "find_related_files", "find_duplicates_and_residuals"),
            specs[0].toolNames
        )
        assertEquals(
            listOf(
                "list_custom_categories", "create_or_update_category", "delete_custom_category",
                "assign_files_to_category", "run_smart_clustering", "toggle_favorite"
            ),
            specs[1].toolNames
        )
        assertEquals(
            listOf("move_file", "rename_file", "delete_files", "extract_archive", "restore_recycle_item"),
            specs[2].toolNames
        )
        assertEquals(listOf("get_storage_dashboard", "trigger_scan"), specs[3].toolNames)
        assertEquals(
            listOf("save_user_preference", "list_user_preferences", "delete_user_preference"),
            specs[4].toolNames
        )
        assertTrue(specs.all { it.bodyMarkdown.isNotBlank() && it.description.isNotBlank() })
    }

    @Test
    fun `catalog progressive disclosure discovery and matching`() {
        val specs = builtinSpecs()
        val catalog = AgentSkillCatalog(specs)

        val discovery = catalog.buildDiscoveryPrompt()
        for (s in specs) {
            assertTrue(discovery.contains("- ${s.name}: ${s.description}"), "missing entry for ${s.name}")
        }
        assertTrue(discovery.length < 900, "discovery prompt should stay compact, len=${discovery.length}")

        assertEquals("file-search-and-inspect", catalog.matchRelevantSkills("帮我搜索重复文件", 1).single().name)
        assertEquals("custom-category-organizer", catalog.matchRelevantSkills("把这些文件按主题归类整理", 1).first().name)
        assertEquals("preference-memory", catalog.matchRelevantSkills("记住以后都按项目归档", 1).first().name)
        assertEquals("storage-and-scan", catalog.matchRelevantSkills("看看手机存储空间还有多少", 1).first().name)
        assertTrue(catalog.matchRelevantSkills("随便聊聊天气", 2).isEmpty())
        assertTrue(catalog.matchRelevantSkills("帮我整理并搜索文件", 2).size <= 2)
        assertTrue(catalog.matchRelevantSkills("帮我整理文件", 0).isEmpty())

        assertNotNull(catalog.getSkill("file-operations"))
        assertNull(catalog.getSkill("nonexistent-skill"))
    }
}
