package me.insitu.files.core.data

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.insitu.files.core.data.db.entities.PrivacyRuleEntity
import me.insitu.files.core.data.rules.RulePack
import me.insitu.files.core.data.rules.RulePackDiff
import me.insitu.files.core.data.rules.RulePackIssue
import me.insitu.files.core.data.rules.RulePackKind
import me.insitu.files.core.data.rules.RulePackLoader
import me.insitu.files.core.data.rules.RulePackValidationResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 纯 JVM 单测：验证 RulePackLoader 对仓库 rules/v1 下 JSON 规则包的合法校验，
 * 以及恶意/畸形样本的拦截（密钥字段、非严格 JSON、超限、非法编码、非 RE2 正则、
 * 内置隐私规则公网化、ANDROID_DATA 非 L3、绝对路径、重复 ID、Schema 违规）。
 * 不依赖 Android 运行时与 Room 实例。
 */
class RulePackLoaderTest {

    private val loader = RulePackLoader(clockMs = { 1_700_000_000_000L })
    private val strictJson = Json { isLenient = false }

    // ---------------------------------------------------------------------
    // 测试夹具定位（从工作目录向上查找仓库根 rules/v1，不依赖固定 Gradle 工作目录）
    // ---------------------------------------------------------------------

    private fun locateRulesDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "rules/v1")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        error("未找到 rules/v1 目录，user.dir=${System.getProperty("user.dir")}")
    }

    private val rulesDir: File by lazy { locateRulesDir() }
    private val schemaDir: File by lazy { File(rulesDir, "schemas") }

    private fun schemaOf(kindWire: String): String =
        File(schemaDir, "$kindWire.schema.json").readText(Charsets.UTF_8)

    private fun readText(name: String): String =
        File(rulesDir, name).readText(Charsets.UTF_8)

    private fun readRoot(name: String): JsonObject =
        strictJson.parseToJsonElement(readText(name)).jsonObject

    private fun privacyRoot(): JsonObject = readRoot("privacy_rules.json")
    private fun appSigRoot(): JsonObject = readRoot("app_signature_rules.json")
    private fun downloadRoot(): JsonObject = readRoot("download_sources.json")
    private fun residualRoot(): JsonObject = readRoot("residual_rules.json")

    private fun validatePrivacy(root: JsonObject): RulePackValidationResult =
        loader.validate(root.toString().toByteArray(Charsets.UTF_8), schemaOf("privacy_rules"))

    private fun validateAppSig(root: JsonObject): RulePackValidationResult =
        loader.validate(root.toString().toByteArray(Charsets.UTF_8), schemaOf("app_signature_rules"))

    private fun validateDownload(root: JsonObject): RulePackValidationResult =
        loader.validate(root.toString().toByteArray(Charsets.UTF_8), schemaOf("download_sources"))

    private fun validateResidual(root: JsonObject): RulePackValidationResult =
        loader.validate(root.toString().toByteArray(Charsets.UTF_8), schemaOf("residual_rules"))

    private fun JsonObject.plusString(key: String, value: String): JsonObject =
        JsonObject(this + (key to JsonPrimitive(value)))

    private fun JsonObject.plusBool(key: String, value: Boolean): JsonObject =
        JsonObject(this + (key to JsonPrimitive(value)))

    private fun JsonObject.replaceArrayItem(
        key: String,
        index: Int,
        transform: (JsonObject) -> JsonObject
    ): JsonObject {
        val array = this[key]!!.jsonArray
        val updated = array.mapIndexed { i, element ->
            if (i == index) transform(element.jsonObject) else element
        }
        return JsonObject(this + (key to JsonArray(updated)))
    }

    private fun assertHasIssue(
        result: RulePackValidationResult,
        code: String,
        pathSuffix: String? = null
    ): List<RulePackIssue> {
        assertTrue(
            result is RulePackValidationResult.Invalid,
            "期望校验失败但实际通过: $result"
        )
        val invalid = result as RulePackValidationResult.Invalid
        val matched = invalid.issues.filter { issue ->
            issue.code == code && (pathSuffix == null || issue.path.endsWith(pathSuffix))
        }
        assertTrue(
            matched.isNotEmpty(),
            "期望问题 code=$code path~$pathSuffix，实际: ${invalid.summary()}"
        )
        return invalid.issues
    }

    private fun assertValid(result: RulePackValidationResult, expectedKind: RulePackKind): RulePack {
        assertTrue(
            result is RulePackValidationResult.Valid,
            "期望校验通过但实际失败: ${(result as? RulePackValidationResult.Invalid)?.summary()}"
        )
        val pack = (result as RulePackValidationResult.Valid).pack
        assertEquals(expectedKind, pack.kind)
        assertEquals("1.0", pack.schemaVersion)
        assertTrue(pack.metadata.name.isNotBlank(), "metadata.name 不应为空")
        assertTrue(pack.ruleIds.isNotEmpty(), "规则包应解析出至少一条规则 id")
        assertTrue(pack.sourceBytes > 0)
        return pack
    }

    // ---------------------------------------------------------------------
    // 1. 仓库真实规则包全部通过
    // ---------------------------------------------------------------------

    @Test
    fun `repository rule packs in rules v1 pass full validation`() {
        val expected = linkedMapOf(
            "privacy_rules.json" to RulePackKind.PRIVACY_RULES,
            "app_signature_rules.json" to RulePackKind.APP_SIGNATURE_RULES,
            "download_sources.json" to RulePackKind.DOWNLOAD_SOURCES,
            "residual_rules.json" to RulePackKind.RESIDUAL_RULES
        )
        for ((fileName, kind) in expected) {
            val file = File(rulesDir, fileName)
            assertTrue(file.isFile, "规则文件不存在: $fileName")

            val fileResult = loader.validateFile(file, schemaDir)
            val pack = assertValid(fileResult, kind)
            assertEquals(file.length().toInt(), pack.sourceBytes)
            assertTrue(pack.ruleIds.size == pack.ruleIds.toSet().size, "$fileName 规则 id 应唯一")

            // 显式传入本地 Schema 文本的 validate() 路径也应一致
            val bytesResult = loader.validate(file.readBytes(), schemaOf(kind.wire), fileName)
            val bytesPack = assertValid(bytesResult, kind)
            assertEquals(pack.ruleIds, bytesPack.ruleIds)
            assertEquals(pack.metadata, bytesPack.metadata)
        }
    }

    // ---------------------------------------------------------------------
    // 2. 禁用密钥字段名（只报路径，不回显值）
    // ---------------------------------------------------------------------

    @Test
    fun `forbidden credential key names are rejected without echoing values`() {
        val root = privacyRoot()

        val topLevel = JsonObject(root + ("apiKey" to JsonPrimitive("DUMMY_VALUE_MUST_NOT_ECHO")))
        val r1 = validatePrivacy(topLevel)
        val issues1 = assertHasIssue(r1, "FORBIDDEN_KEY", "$.apiKey")
        assertTrue(issues1.none { it.message.contains("DUMMY_VALUE_MUST_NOT_ECHO") })
        assertFalse((r1 as RulePackValidationResult.Invalid).summary().contains("DUMMY_VALUE_MUST_NOT_ECHO"))

        val nested = JsonObject(
            root + (
                "auth" to buildJsonObject {
                    put("client_secret", JsonPrimitive("NESTED_DUMMY_VALUE"))
                    put("access_token", JsonPrimitive("NESTED_DUMMY_VALUE"))
                    put("Password", JsonPrimitive("NESTED_DUMMY_VALUE"))
                }
                )
        )
        val r2 = validatePrivacy(nested)
        assertHasIssue(r2, "FORBIDDEN_KEY", "$.auth.client_secret")
        assertHasIssue(r2, "FORBIDDEN_KEY", "$.auth.access_token")
        assertHasIssue(r2, "FORBIDDEN_KEY", "$.auth.Password")
        assertFalse((r2 as RulePackValidationResult.Invalid).summary().contains("NESTED_DUMMY_VALUE"))
    }

    // ---------------------------------------------------------------------
    // 3. 大小 / 编码 / 严格 JSON
    // ---------------------------------------------------------------------

    @Test
    fun `malformed encodings and non strict json are rejected`() {
        val schema = schemaOf("privacy_rules")

        assertHasIssue(loader.validate(ByteArray(0), schema), "EMPTY_PACK")
        assertHasIssue(
            loader.validate(ByteArray(RulePackLoader.MAX_PACK_BYTES + 1) { 0x20 }, schema),
            "SIZE_EXCEEDED"
        )
        assertHasIssue(loader.validate(byteArrayOf(0xC3.toByte(), 0x28), schema), "INVALID_UTF8")
        assertHasIssue(
            loader.validate("{\"kind\":\"privacy_rules\",\"metadata\":{\"name\":\"a\u0007b\"}}".toByteArray(), schema),
            "CONTROL_CHAR"
        )
        // 单行注释 / 尾逗号在严格 JSON（isLenient=false）下必须拒绝
        assertHasIssue(
            loader.validate("{\"kind\":\"privacy_rules\", // comment\n}".toByteArray(), schema),
            "INVALID_JSON"
        )
        assertHasIssue(
            loader.validate("{\"kind\":\"privacy_rules\",}".toByteArray(), schema),
            "INVALID_JSON"
        )
        assertHasIssue(
            loader.validate("[1, 2, 3]".toByteArray(), schema),
            "NOT_OBJECT"
        )
        assertHasIssue(
            loader.validate(
                JsonObject(privacyRoot() + ("kind" to JsonPrimitive("mystery_rules"))).toString().toByteArray(),
                schema
            ),
            "UNKNOWN_KIND",
            "$.kind"
        )
    }

    // ---------------------------------------------------------------------
    // 4. Schema 必填 / 额外字段
    // ---------------------------------------------------------------------

    @Test
    fun `schema required fields and additional properties are enforced`() {
        val root = privacyRoot()

        val missingFirewall = JsonObject(root - "firewall_policy")
        assertHasIssue(validatePrivacy(missingFirewall), "SCHEMA_VIOLATION")

        val extraTopLevel = JsonObject(root + ("unexpected_field" to JsonPrimitive("x")))
        assertHasIssue(validatePrivacy(extraTopLevel), "SCHEMA_VIOLATION")

        val metadata = root["metadata"]!!.jsonObject
        val missingLicense = JsonObject(root + ("metadata" to JsonObject(metadata - "license")))
        assertHasIssue(validatePrivacy(missingLicense), "SCHEMA_VIOLATION")
    }

    // ---------------------------------------------------------------------
    // 5. 内置隐私规则禁止公网外发
    // ---------------------------------------------------------------------

    @Test
    fun `builtin privacy rule cannot be forced to public outbound scope`() {
        val modified = privacyRoot().replaceArrayItem("layer_dir_rules", 0) { rule ->
            rule
                .plusBool("builtin", true)
                .plusBool("allow_public_change", true)
                .plusBool("locked_public", false)
                .plusString("outbound_scope", "PUBLIC")
        }
        assertHasIssue(
            validatePrivacy(modified),
            "BUILTIN_PUBLIC_FORBIDDEN",
            ".layer_dir_rules[0].outbound_scope"
        )
    }

    // ---------------------------------------------------------------------
    // 6. RE2/J 线性正则编译校验
    // ---------------------------------------------------------------------

    @Test
    fun `non RE2 compatible regex patterns are rejected`() {
        // (?=abc) 为前瞻断言、[ 未闭合：Java 正则可能通过但 RE2/J 均不支持/非法
        val modified = privacyRoot().replaceArrayItem("layer_content_rules", 0) { rule ->
            JsonObject(
                rule + (
                    "patterns" to JsonArray(
                        listOf(JsonPrimitive("(?=abc)"), JsonPrimitive("["))
                    )
                    )
            )
        }
        val result = validatePrivacy(modified)
        assertHasIssue(result, "INVALID_RE2_REGEX", ".layer_content_rules[0].patterns[0]")
        assertHasIssue(result, "INVALID_RE2_REGEX", ".layer_content_rules[0].patterns[1]")
    }

    // ---------------------------------------------------------------------
    // 7. 绝对路径 / 盘符 / /storage/emulated/ 禁用
    // ---------------------------------------------------------------------

    @Test
    fun `absolute path templates are rejected across rule kinds`() {
        // 隐私目录规则：以 / 开头与以反斜杠开头
        val privacyModified = privacyRoot().replaceArrayItem("layer_dir_rules", 0) { rule ->
            JsonObject(
                rule + (
                    "patterns" to JsonArray(
                        listOf(
                            JsonPrimitive("/storage/emulated/0/Documents/private/**"),
                            JsonPrimitive("\\Windows\\System32\\x")
                        )
                    )
                    )
            )
        }
        val privacyResult = validatePrivacy(privacyModified)
        assertHasIssue(privacyResult, "ABSOLUTE_PATH_FORBIDDEN", ".layer_dir_rules[0].patterns[0]")
        assertHasIssue(privacyResult, "ABSOLUTE_PATH_FORBIDDEN", ".layer_dir_rules[0].patterns[1]")

        // 下载源模板：盘符 C:/...
        val downloadModified = downloadRoot().replaceArrayItem("sources", 0) { source ->
            JsonObject(
                source + (
                    "path_templates" to JsonArray(listOf(JsonPrimitive("C:/Users/demo/Download")))
                    )
            )
        }
        assertHasIssue(
            validateDownload(downloadModified),
            "ABSOLUTE_PATH_FORBIDDEN",
            ".sources[0].path_templates[0]"
        )

        // 应用签名规则：dir_globs 中的 /storage/emulated/
        val appModified = appSigRoot().replaceArrayItem("rules", 0) { rule ->
            val match = rule["match"]!!.jsonObject
            val patchedMatch = JsonObject(
                match + ("dir_globs" to JsonArray(listOf(JsonPrimitive("/storage/emulated/0/Android/data"))))
            )
            JsonObject(rule + ("match" to patchedMatch))
        }
        assertHasIssue(
            validateAppSig(appModified),
            "ABSOLUTE_PATH_FORBIDDEN",
            ".rules[0].match.dir_globs[0]"
        )
    }

    // ---------------------------------------------------------------------
    // 8. Android/data 残留目录仅允许 L3_SHIZUKU
    // ---------------------------------------------------------------------

    @Test
    fun `android data residual mapping only allows shizuku channel`() {
        val root = residualRoot()
        val mappings = root["mappings"]!!.jsonArray
        var patchedCount = 0
        val patchedMappings = mappings.mapIndexed { index, element ->
            if (index != 0) {
                element
            } else {
                val mapping = element.jsonObject
                val patchedPatterns = mapping["dir_patterns"]!!.jsonArray.map { patternEl ->
                    val pattern = patternEl.jsonObject
                    val rootValue = pattern["root"]?.jsonPrimitive?.content
                    if (rootValue == "ANDROID_DATA") {
                        patchedCount++
                        JsonObject(pattern + ("channel_allowed" to JsonPrimitive("L1")))
                    } else {
                        patternEl
                    }
                }
                JsonObject(mapping + ("dir_patterns" to JsonArray(patchedPatterns)))
            }
        }
        assertTrue(patchedCount > 0, "样本 residual_rules.json 首条映射应包含 ANDROID_DATA 目录项")
        val modified = JsonObject(root + ("mappings" to JsonArray(patchedMappings)))
        assertHasIssue(
            validateResidual(modified),
            "ANDROID_DATA_CHANNEL_FORBIDDEN",
            ".channel_allowed"
        )
    }

    // ---------------------------------------------------------------------
    // 9. rule_id 包内唯一
    // ---------------------------------------------------------------------

    @Test
    fun `duplicate rule ids inside one pack are rejected`() {
        val root = privacyRoot()
        val original = root["layer_dir_rules"]!!.jsonArray
        val duplicated = JsonArray(original + original[0])
        val modified = JsonObject(root + ("layer_dir_rules" to duplicated))
        assertHasIssue(
            validatePrivacy(modified),
            "DUPLICATE_ID",
            ".layer_dir_rules[${original.size}].rule_id"
        )
    }

    // ---------------------------------------------------------------------
    // 10. 差异预览与指纹
    // ---------------------------------------------------------------------

    @Test
    fun `computeDiff counts added updated unchanged and removed`() {
        val existing = mapOf("a" to "1", "b" to "2", "c" to "3")
        val incoming = mapOf("a" to "1", "b" to "2-changed", "d" to "4")
        val diff = loader.computeDiff(existing, incoming)
        assertEquals(RulePackDiff(added = 1, updated = 1, unchanged = 1, removedIfReplace = 1), diff)

        val fromEmpty = loader.computeDiff(emptyMap(), mapOf("x" to "1", "y" to "2"))
        assertEquals(RulePackDiff(added = 2, updated = 0, unchanged = 0, removedIfReplace = 0), fromEmpty)

        val toEmpty = loader.computeDiff(mapOf("x" to "1"), emptyMap())
        assertEquals(RulePackDiff(added = 0, updated = 0, unchanged = 0, removedIfReplace = 1), toEmpty)
    }

    @Test
    fun `incomingFingerprints align with validated rule ids and self diff is all unchanged`() {
        val privacyPack = assertValid(
            loader.validateFile(File(rulesDir, "privacy_rules.json"), schemaDir),
            RulePackKind.PRIVACY_RULES
        )
        val privacyFps = loader.incomingFingerprints(privacyPack)
        assertEquals(privacyPack.ruleIds.toSet(), privacyFps.keys)
        assertEquals(privacyPack.ruleIds.size, privacyFps.size)
        assertEquals(
            RulePackDiff(0, 0, privacyPack.ruleIds.size, 0),
            loader.computeDiff(privacyFps, privacyFps)
        )

        val appPack = assertValid(
            loader.validateFile(File(rulesDir, "app_signature_rules.json"), schemaDir),
            RulePackKind.APP_SIGNATURE_RULES
        )
        assertEquals(appPack.ruleIds.toSet(), loader.incomingFingerprints(appPack).keys)

        val residualPack = assertValid(
            loader.validateFile(File(rulesDir, "residual_rules.json"), schemaDir),
            RulePackKind.RESIDUAL_RULES
        )
        assertEquals(residualPack.ruleIds.toSet(), loader.incomingFingerprints(residualPack).keys)

        val downloadPack = assertValid(
            loader.validateFile(File(rulesDir, "download_sources.json"), schemaDir),
            RulePackKind.DOWNLOAD_SOURCES
        )
        val downloadFps = loader.incomingFingerprints(downloadPack)
        // 每个下载源映射为 source.<id>，另附加一条策略模板记录 source.policy.v1
        assertEquals(downloadPack.ruleIds.size + 1, downloadFps.size)
        for (sourceId in downloadPack.ruleIds) {
            assertTrue(downloadFps.containsKey("source.$sourceId"), "缺少下载源指纹 source.$sourceId")
        }
        assertTrue(downloadFps.containsKey("source.policy.v1"))
    }

    @Test
    fun `privacy fingerprint changes only when rule content changes`() {
        val base = PrivacyRuleEntity(
            ruleId = "prv.test.rule",
            layer = "DIR",
            name = "测试规则",
            patternType = "GLOB",
            patternsJson = "[\"Documents/Private/**\"]",
            extensionsJson = "[]",
            builtinDetector = null,
            outboundScope = "LOCAL_ONLY",
            builtin = true,
            lockedPublic = true,
            enabled = true,
            priority = 100,
            maxScanChars = 500_000,
            createdAtMs = 1L,
            updatedAtMs = 2L
        )
        val sameContentDifferentTimestamps = base.copy(createdAtMs = 999L, updatedAtMs = 1000L)
        val changedScope = base.copy(outboundScope = "PRIVATE_ENDPOINT")
        val changedPattern = base.copy(patternsJson = "[\"Documents/Other/**\"]")

        assertEquals(RulePackLoader.privacyFingerprint(base), RulePackLoader.privacyFingerprint(sameContentDifferentTimestamps))
        assertNotEquals(RulePackLoader.privacyFingerprint(base), RulePackLoader.privacyFingerprint(changedScope))
        assertNotEquals(RulePackLoader.privacyFingerprint(base), RulePackLoader.privacyFingerprint(changedPattern))
    }
}
