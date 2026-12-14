package dev.prism.agent.tools

import dev.prism.agent.skills.BundledSkill
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.skills.selectSkills
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MobileWorkflowsTest {
    @Test fun csvPreservesQuotesMultilineEmptyRowsAndPagination() {
        val rows = JsonArray(listOf(JsonArray(listOf(JsonPrimitive("甲,乙"), JsonPrimitive("a\"b"), JsonNull)),
            JsonArray(listOf(JsonPrimitive("第一行\n第二行")))))
        val encoded = DelimitedText.encode(rows, ',')
        val (first, more) = DelimitedText.rows(encoded, ',', 0, 1)
        assertEquals(listOf(listOf("甲,乙","a\"b","")), first)
        assertTrue(more)
        assertEquals(listOf(listOf("第一行\n第二行")) to false, DelimitedText.rows(encoded, ',', 1, 1))
        assertThrows(ToolProblem::class.java) { DelimitedText.rows("x,\"unfinished", ',', 0, 2) }
    }

    @Test fun fileFolderPathsAndDecimalArithmetic() {
        assertEquals(listOf("课程","原始资料"), folderParts("课程/原始资料"))
        for (path in listOf("/else","a/../b","a\\b","..","a//b")) assertThrows(ToolProblem::class.java) { folderParts(path) }
        assertEquals("0.3", decimalCalculation("sum",listOf("0.1","0.2")))
        assertEquals("25", decimalCalculation("percent",listOf("1","4")))
        assertThrows(ToolProblem::class.java) { decimalCalculation("divide",listOf("1","0")) }
    }

    @Test fun packagedWorkflowsCanBeSelectedExplicitlyOrFromInputs() {
        fun skill(n: String) = BundledSkill.parse("prism-$n", "---\nname: prism-$n\ndescription: Test $n\n---\nUse tools.\n")
        val word=skill("word"); val pdf=skill("pdf"); val files=skill("files")
        assertEquals(listOf(word,pdf),selectSkills("导出 PDF",listOf(word,pdf,files),listOf("原稿.docx")))
        assertEquals(listOf(files),selectSkills("用 \$prism-files 整理照片",listOf(word,files)))
        val phone = skill("phone"); val calendar = skill("calendar")
        assertEquals(listOf(phone, calendar),selectSkills("读群聊，截止前提醒我", listOf(word, phone, calendar)))
        assertTrue(selectSkills("password", listOf(word)).isEmpty())
        assertEquals("/root/.agents/skills/prism-word/SKILL.md",word.guestPath)
        assertThrows(IllegalArgumentException::class.java) { BundledSkill.parse("prism-else",word.markdown) }
    }

    @Test fun creatorRoutesNaturalRequestsWithoutShadowingUserSkills() {
        val id = "prism-skill-creator"
        val creator = BundledSkill.parse(id, "---\nname: $id\ndescription: 创建技能\n---\n创建或更新自定义技能。")
        val skills = listOf(creator)
        for (request in listOf("把刚才的流程保存成技能", "写一个整理笔记的 skill", "Update this skill", "\$skill-creator", "\$prism-skill-creator")) {
            assertEquals(skills, selectSkills(request, skills))
        }
        assertTrue(selectSkills("总结这份材料", skills, listOf("skill-creator.md")).isEmpty())
        val own = BundledSkill.parseCustom(SkillBook.composeMarkdown("skill-creator", "用户自己的流程", "读资料。"))
        assertEquals(listOf(own), selectSkills("\$skill-creator", skills + own))
        assertTrue(selectSkills("\$skill-creator", skills + own.copy(enabled = false)).isEmpty())
        assertTrue(selectSkills("创建技能", listOf(creator.copy(enabled = false))).isEmpty())
    }

    @Test fun skillWritesValidateTheVersionAndPreserveDisabledState() {
        val old = BundledSkill.parseCustom(SkillBook.composeMarkdown("my-notes", "整理笔记", "第一步。")).copy(enabled = false)
        val update = BundledSkill.parseCustom(SkillBook.composeMarkdown(old.name, "整理笔记", "第二步。"))
        assertThrows(IllegalArgumentException::class.java) { update.checkedUpdate(old, null) }
        assertThrows(IllegalArgumentException::class.java) { update.checkedUpdate(old, update.sha256) }
        assertThrows(IllegalArgumentException::class.java) { update.checkedUpdate(null, old.sha256) }
        val saved = update.checkedUpdate(old, old.sha256)
        assertFalse(saved.enabled)
        assertEquals(saved.sha256, BundledSkill.parseCustom(saved.markdown).sha256)
        assertEquals(saved, update.checkedUpdate(saved, old.sha256))
        assertEquals(update, update.checkedUpdate(null, null))
        assertThrows(IllegalArgumentException::class.java) { SkillBook.composeMarkdown("prism-word", "更新", "覆盖系统文件") }
        assertThrows(IllegalArgumentException::class.java) { SkillBook.composeMarkdown("../other", "更新", "越界") }
        assertThrows(IllegalArgumentException::class.java) {
            BundledSkill.parseCustom(SkillBook.composeMarkdown(old.name, "更新", "字".repeat(24_000)))
        }
    }

    @Test fun modelAllowlistMatchesEntireInstalledToolCatalog() {
        val arg=dev.prism.agent.runtime.appServerArguments("http://127.0.0.1:1234/mcp")
            .single { it.startsWith("mcp_servers.prism.enabled_tools=") }.substringAfter('=')
        assertEquals(phoneToolNames,Json.parseToJsonElement(arg).jsonArray.map { it.jsonPrimitive.content }.toSet())
        val expected = setOf("read_skill","save_skill","edit_docx","create_pdf","preview_pdf_page","create_spreadsheet",
            "edit_presentation","list_folders","list_zip_entries","preview_image","find_contacts","get_volume")
        assertTrue(phoneToolNames.containsAll(expected))
    }
}
