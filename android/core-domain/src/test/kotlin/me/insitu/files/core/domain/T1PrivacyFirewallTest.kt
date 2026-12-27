package me.insitu.files.core.domain

import com.google.re2j.Pattern
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.ai.PrivacyBlockReason
import me.insitu.files.core.domain.ai.TargetScope
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.model.OutboundScope
import me.insitu.files.core.domain.model.PrivacyLayer
import me.insitu.files.core.domain.model.PrivacyPatternType
import me.insitu.files.core.domain.model.PrivacyRule
import me.insitu.files.core.domain.privacy.PrivacyFirewall
import me.insitu.files.core.domain.privacy.TextDesensitizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class T1PrivacyFirewallTest {

    private val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
    private val checkCodes = "10X98765432"

    private fun buildValidId17(prefix17: String): String {
        require(prefix17.length == 17)
        val sum = prefix17.indices.sumOf { prefix17[it].digitToInt() * weights[it] }
        return prefix17 + checkCodes[sum % 11]
    }

    private fun buildLuhn(prefix: String): String {
        for (d in 0..9) {
            val candidate = prefix + d
            if (PrivacyFirewall.isValidLuhn(candidate)) return candidate
        }
        error("no luhn check digit")
    }

    @Test
    fun `three privacy layers each block public outbound independently`() {
        val fw = PrivacyFirewall()
        // 1) DIR layer
        val dirHit = fw.evaluate(
            AiRole.CHAT, listOf(AiMessage("user", "总结一下")),
            listOf(FilePrivacyContext("f1", "/storage/emulated/0/Documents/私人/账单.txt", "账单.txt", "txt", emptyList(), false)),
            TargetScope.PUBLIC, userGlobalLocalOnly = false
        )
        assertEquals("BLOCK_LOCAL_ONLY", dirHit.decisionCode)
        assertTrue("prv.dir.private_docs" in dirHit.matchedRuleIds)
        assertEquals(OutboundScope.LOCAL_ONLY, dirHit.outboundScope)
        val localEval = fw.evaluate(
            AiRole.CHAT, emptyList(),
            listOf(FilePrivacyContext("f1", "/storage/emulated/0/Documents/私人/账单.txt", "账单.txt", "txt", emptyList(), false)),
            TargetScope.LOCAL, userGlobalLocalOnly = false
        )
        assertEquals("ALLOW", localEval.decisionCode)
        assertEquals(TargetScope.LOCAL, localEval.targetScopeAllowed)
        assertEquals(OutboundScope.LOCAL_ONLY, localEval.outboundScope)

        // 2) NAME_TYPE layer (extension + keyword, and keyword)
        val nameHit = fw.evaluate(
            AiRole.VISION, emptyList(),
            listOf(FilePrivacyContext("f2", "/storage/emulated/0/DCIM/身份证正面.jpg", "身份证正面.jpg", "jpg", emptyList(), false)),
            TargetScope.PUBLIC, userGlobalLocalOnly = false
        )
        assertEquals("BLOCK_LOCAL_ONLY", nameHit.decisionCode)
        assertTrue(nameHit.matchedRuleIds.any { it.startsWith("prv.name.") })

        // 3) CONTENT_REGEX layer
        val id = buildValidId17("11010119900307123")
        val contentHit = fw.evaluate(
            AiRole.CHAT, listOf(AiMessage("user", "我的号码是 $id 请记录")), emptyList(),
            TargetScope.PUBLIC, userGlobalLocalOnly = false
        )
        assertEquals("BLOCK_LOCAL_ONLY", contentHit.decisionCode)
        assertTrue("prv.content.id_card_18" in contentHit.matchedRuleIds)

        // 预标记敏感文件强制拦截公网
        val preMarked = fw.evaluate(
            AiRole.CHAT, listOf(AiMessage("user", "普通内容")),
            listOf(FilePrivacyContext("f3", "/sdcard/a.txt", "a.txt", "txt", emptyList(), preMarkedSensitive = true)),
            TargetScope.PUBLIC, userGlobalLocalOnly = false
        )
        assertEquals(PrivacyBlockReason.SENSITIVE_FOR_PUBLIC, preMarked.blockReason)
    }

    @Test
    fun `chinese id 18 checksum 100 percent hit and random false positive under 1 percent`() {
        val rng = Random(20261224)
        var validCount = 0
        repeat(2_000) {
            val base = (0 until 17).joinToString("") { (1..9).random(rng).toString() }.let { s ->
                // 保证日期段落在合法正则范围内
                s.substring(0, 6) + "199" + (0..9).random(rng) + "0" + (1..9).random(rng) + "15" + s.substring(14, 17)
            }
            val id = buildValidId17(base)
            if (PrivacyFirewall.isValidChineseId18(id)) validCount++
        }
        assertEquals(2_000, validCount)

        val totalRandom = 100_000
        var falsePositives = 0
        repeat(totalRandom) {
            val rand18 = (0 until 18).joinToString("") { if (it == 0) (1..9).random(rng).toString() else (0..9).random(rng).toString() }
            if (PrivacyFirewall.isValidChineseId18(rand18)) falsePositives++
        }
        val rate = falsePositives.toDouble() / totalRandom
        assertTrue(rate <= 0.01, "False positive rate $rate exceeded 1% ($falsePositives/$totalRandom)")
    }

    @Test
    fun `bank card 16 to 19 digits pass luhn and invalid digits rejected`() {
        for (len in 16..19) {
            val prefix = when (len) {
                16 -> "622848040256481"
                17 -> "6228480402564812"
                18 -> "62284804025648123"
                else -> "622848040256481234"
            }
            val card = buildLuhn(prefix)
            assertEquals(len, card.length)
            assertTrue(PrivacyFirewall.isValidLuhn(card), "Card $card should pass Luhn")
            val bad = card.dropLast(1) + ((card.last().digitToInt() + 1) % 10).toString()
            assertFalse(PrivacyFirewall.isValidLuhn(bad))
        }
        val fw = PrivacyFirewall()
        val goodCard = buildLuhn("621700381002658") // 16 digits
        val eval = fw.evaluate(AiRole.CHAT, listOf(AiMessage("user", "卡号 $goodCard")), emptyList(), TargetScope.PUBLIC, false)
        assertEquals("BLOCK_LOCAL_ONLY", eval.decisionCode)
    }

    @Test
    fun `redos patterns are linear or rejected and backreference rejected`() {
        assertFalse(PrivacyFirewall.isRe2Compatible("(a)\\1"))
        assertFalse(PrivacyFirewall.isRe2Compatible("a(?=b)"))
        assertFalse(PrivacyFirewall.isRe2Compatible("a(?<=b)"))
        val fw = PrivacyFirewall()
        assertFalse(fw.validateRegexForSave("^(a+)+(?=b)"))
        assertThrows(IllegalArgumentException::class.java) {
            fw.addRule(
                PrivacyRule("r.bad", PrivacyLayer.CONTENT_REGEX, "bad", PrivacyPatternType.REGEX, listOf("(?=x)"))
            )
        }
        // RE2/J 对 (a+)+b 最坏输入线性执行：预热后 50,000 字符匹配 < 50ms
        val p = Pattern.compile("(a+)+b")
        val evilText = "a".repeat(50_000)
        p.matcher("aaaaab").find() // warmup JIT
        p.matcher(evilText.take(5_000)).find()
        val t0 = System.nanoTime()
        val found = p.matcher(evilText).find()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertFalse(found)
        assertTrue(elapsedMs < 50.0, "RE2 matching took $elapsedMs ms (expected < 50ms)")
    }

    @Test
    fun `rule evaluator exception fails closed`() {
        val customRule = PrivacyRule(
            "custom.explosive", PrivacyLayer.CONTENT_REGEX, "test", PrivacyPatternType.REGEX,
            listOf("abc"), outboundScope = OutboundScope.PUBLIC, builtin = false
        )
        val fw = PrivacyFirewall(initialRules = listOf(customRule), ruleEvaluatorOverride = { _, _ -> error("injected rule failure") })
        val res = fw.evaluate(AiRole.CHAT, listOf(AiMessage("user", "abc content")), emptyList(), TargetScope.PUBLIC, false)
        assertEquals("FAIL_CLOSED", res.decisionCode)
        assertEquals(TargetScope.LOCAL, res.targetScopeAllowed)
        assertEquals(OutboundScope.LOCAL_ONLY, res.outboundScope)
        assertEquals(PrivacyBlockReason.RULE_ENGINE_ERROR, res.blockReason)
    }

    @Test
    fun `same request consistent placeholders zero original residue and tail truncation`() {
        val des = TextDesensitizer()
        val id = buildValidId17("31010119881212321")
        val card = buildLuhn("622202123456789012") // 19 digits
        val phone1 = "13800138000"
        val phone2 = "13912345678"
        val text1 = "电话 $phone1 再拨 $phone1 身份证 $id 卡 $card 新电话 $phone2 邮箱 a@example.com"
        val text2 = "再次提及 $phone1 与 $id"
        val result = des.desensitize(listOf(AiMessage("user", text1), AiMessage("user", text2)))
        val joined = result.sanitizedMessages.joinToString("\n") { it.text }
        for (secret in listOf(id, card, phone1, phone2, "a@example.com")) {
            assertFalse(joined.contains(secret), "Payload still contains original secret $secret")
        }
        assertTrue(joined.contains("[PHONE_1]"))
        assertTrue(joined.contains("[PHONE_2]"))
        assertTrue(joined.contains("[ID_1]"))
        assertTrue(joined.contains("[CARD_1]"))
        assertTrue(joined.contains("[EMAIL_1]"))
        assertEquals(3, joined.countSubstr("[PHONE_1]"))
        assertEquals(1, result.sanitizedMessages[1].text.countSubstr("[PHONE_1]"))

        // 超出扫描窗口的尾部直接截断丢弃，不原样外发
        val tailSecret = "我的手机号是 $phone1"
        val longText = "x".repeat(20_000) + tailSecret
        val detailed = des.desensitizeDetailed(longText, maxScanChars = 10_000)
        assertFalse(detailed.text.contains(phone1))
        assertEquals(10_000, detailed.text.length)
        assertEquals(longText.length - 10_000, detailed.truncatedChars)
    }

    private fun String.countSubstr(sub: String): Int {
        var count = 0
        var idx = indexOf(sub)
        while (idx >= 0) { count++; idx = indexOf(sub, idx + sub.length) }
        return count
    }

    @Test
    fun `builtin sensitive rules cannot switch to public scope`() {
        val fw = PrivacyFirewall()
        val lockedIds = listOf("prv.dir.private_docs", "prv.name.id_doc_images", "prv.content.id_card_18", "prv.content.bank_card_luhn")
        for (id in lockedIds) {
            assertFalse(fw.isRuleUpdateAllowed(id, OutboundScope.PUBLIC))
            assertThrows(IllegalArgumentException::class.java) { fw.updateOutboundScope(id, OutboundScope.PUBLIC) }
            assertEquals(OutboundScope.LOCAL_ONLY, fw.rules().first { it.ruleId == id }.outboundScope)
        }
    }

    @Test
    fun `100KB privacy evaluation and desensitization complete within 100ms`() = runBlocking {
        val fw = PrivacyFirewall()
        val des = TextDesensitizer()
        val filler = "普通中文文本与 latin text 1234567890 混合填充，用于凑足一百KB扫描体积。".repeat(2_000)
        val phone = "13712345678"
        val payload = (filler + " 联系电话 $phone " + filler).take(102_400)
        // 预热 JVM 类加载
        fw.evaluate(AiRole.LABELING, listOf(AiMessage("user", payload)), emptyList(), TargetScope.PUBLIC, false)
        des.desensitize(payload)
        val t0 = System.nanoTime()
        val ev = fw.evaluate(AiRole.LABELING, listOf(AiMessage("user", payload)), emptyList(), TargetScope.PUBLIC, false)
        val desOut = des.desensitize(payload)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals("BLOCK_LOCAL_ONLY", ev.decisionCode)
        assertFalse(desOut.contains(phone))
        assertTrue(elapsedMs <= 100.0, "100KB scan took $elapsedMs ms")
    }
}
