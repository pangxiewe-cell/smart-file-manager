package me.insitu.files.core.data.rules

import androidx.room.Transactor
import androidx.room.useWriterConnection
import com.google.re2j.Pattern as Re2Pattern
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.ActionLogEntity
import me.insitu.files.core.data.db.entities.AppSignatureRuleEntity
import me.insitu.files.core.data.db.entities.PrivacyRuleEntity
import me.insitu.files.core.data.repo.JsonArrays

enum class RulePackKind(val wire: String, val schemaResource: String) {
    PRIVACY_RULES("privacy_rules", "rules/v1/schemas/privacy_rules.schema.json"),
    APP_SIGNATURE_RULES("app_signature_rules", "rules/v1/schemas/app_signature_rules.schema.json"),
    DOWNLOAD_SOURCES("download_sources", "rules/v1/schemas/download_sources.schema.json"),
    RESIDUAL_RULES("residual_rules", "rules/v1/schemas/residual_rules.schema.json");

    companion object {
        fun fromWire(value: String): RulePackKind? = entries.firstOrNull { it.wire == value }
    }
}

data class RulePackMetadata(
    val name: String,
    val author: String,
    val description: String,
    val license: String,
    val exportedAt: String
)

/** 已通过全部校验的规则包（root 保留原始 JsonObject 供导入映射与差异预览）。 */
data class RulePack(
    val kind: RulePackKind,
    val schemaVersion: String,
    val metadata: RulePackMetadata,
    val root: JsonObject,
    val ruleIds: List<String>,
    val sourceBytes: Int
)

data class RulePackIssue(
    val code: String,
    val path: String,
    val message: String
)

sealed interface RulePackValidationResult {
    data class Valid(val pack: RulePack) : RulePackValidationResult
    data class Invalid(val issues: List<RulePackIssue>) : RulePackValidationResult {
        fun summary(): String = issues.joinToString("; ") { "${it.code}@${it.path}: ${it.message}" }
    }
}

enum class RulePackImportPolicy { MERGE, REPLACE_KIND }

data class RulePackDiff(
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    val removedIfReplace: Int
)

data class RulePackImportOutcome(
    val kind: RulePackKind,
    val policy: RulePackImportPolicy,
    val diff: RulePackDiff,
    val appliedCount: Int,
    val removedCount: Int
)

/**
 * rules/v1 下的 JSON 规则包加载、七步校验与单事务原子导入（docs/03 §4.1）。
 *
 * 校验流水线：
 * 1. ≤ 1MB + 严格 UTF-8 + 拒绝非法控制字符；
 * 2. kotlinx.serialization 严格 JSON（isLenient = false）；
 * 3. 递归禁用密钥字段名（只报 JSON 路径，不打印值）；
 * 4. 基于 kotlinx.serialization.json.Json 的严格 Schema 子集结构校验（本地 Schema，无远程 $ref、无第三方 Schema 引擎）；
 * 5. 语义二次校验：RE2/J 线性正则、内置隐私规则禁公网、ANDROID_DATA 仅 L3_SHIZUKU、禁绝对路径、id 不重复；
 * 6. 差异预览（added/updated/unchanged/removedIfReplace）与 MERGE / REPLACE_KIND 策略；
 * 7. Room 单事务整体落库（app_signature_rules / privacy_rules / action_logs 审计），异常自动回滚。
 */
class RulePackLoader(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    fun validate(
        bytes: ByteArray,
        schemaJson: String? = null,
        sourceName: String = "rule_pack.json"
    ): RulePackValidationResult {
        return validateInternal(bytes, sourceName) { kind ->
            schemaJson ?: loadBundledSchema(kind)
        }
    }

    fun validateFile(
        file: File,
        schemaDir: File? = null,
        sourceName: String = file.name
    ): RulePackValidationResult {
        if (!file.isFile) {
            return RulePackValidationResult.Invalid(
                listOf(RulePackIssue("FILE_NOT_FOUND", "$", "规则文件不存在: $sourceName"))
            )
        }
        val bytes = try {
            file.readBytes()
        } catch (_: Exception) {
            return RulePackValidationResult.Invalid(
                listOf(RulePackIssue("READ_ERROR", "$", "读取规则文件失败: $sourceName"))
            )
        }
        return validateInternal(bytes, sourceName) { kind ->
            if (schemaDir == null) {
                loadBundledSchema(kind)
            } else {
                val schemaFile = File(schemaDir, "${kind.wire}.schema.json")
                if (schemaFile.isFile) schemaFile.readBytes().toString(Charsets.UTF_8) else null
            }
        }
    }

    private fun validateInternal(
        bytes: ByteArray,
        sourceName: String,
        schemaResolver: (RulePackKind) -> String?
    ): RulePackValidationResult {
        val issues = mutableListOf<RulePackIssue>()

        // 1. 大小与编码
        val text = decodeStrictUtf8(bytes, issues)
            ?: return RulePackValidationResult.Invalid(issues)

        // 2. 严格 JSON 解析
        val rootElement = parseStrictJson(text, issues)
            ?: return RulePackValidationResult.Invalid(issues)

        // 3. 密钥字段递归扫描（与结构校验并行收集，尽早拦截）
        scanForbiddenKeys(rootElement, "$", issues)

        val root = rootElement as? JsonObject
        if (root == null) {
            issues += RulePackIssue("NOT_OBJECT", "$", "规则包顶层必须是 JSON 对象")
            return RulePackValidationResult.Invalid(issues)
        }

        val kindWire = root.str("kind")
        val kind = kindWire?.let { RulePackKind.fromWire(it) }
        if (kind == null) {
            issues += RulePackIssue("UNKNOWN_KIND", "$.kind", "未知规则包类型: ${kindWire ?: "<missing>"}")
            return RulePackValidationResult.Invalid(issues)
        }

        // 4. JSON Schema 校验
        val schema = schemaResolver(kind)
        if (schema == null) {
            issues += RulePackIssue("SCHEMA_NOT_FOUND", "$", "缺少规则包 Schema: ${kind.schemaResource}")
        } else {
            issues += validateAgainstSchema(schema, root, kind)
        }

        // 5. 语义二次校验（即使 Schema 有错也尽量收集，便于一次修完）
        issues += semanticValidate(kind, root)

        if (issues.isNotEmpty()) {
            return RulePackValidationResult.Invalid(issues)
        }

        val metadata = readMetadata(root)
        return RulePackValidationResult.Valid(
            RulePack(
                kind = kind,
                schemaVersion = "1.0",
                metadata = metadata,
                root = root,
                ruleIds = extractRuleIds(kind, root),
                sourceBytes = bytes.size
            )
        )
    }

    // ---------------------------------------------------------------------
    // 1. 大小 / 严格 UTF-8 / 控制字符
    // ---------------------------------------------------------------------

    private fun decodeStrictUtf8(bytes: ByteArray, issues: MutableList<RulePackIssue>): String? {
        if (bytes.isEmpty()) {
            issues += RulePackIssue("EMPTY_PACK", "$", "规则包为空")
            return null
        }
        if (bytes.size > MAX_PACK_BYTES) {
            issues += RulePackIssue("SIZE_EXCEEDED", "$", "规则包 ${bytes.size} 字节超过上限 $MAX_PACK_BYTES 字节")
            return null
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            issues += RulePackIssue("INVALID_UTF8", "$", "规则包不是合法 UTF-8 编码")
            return null
        }
        val text = if (decoded.startsWith("\uFEFF")) decoded.substring(1) else decoded
        for ((index, ch) in text.withIndex()) {
            val code = ch.code
            val illegalControl = (code in 0x00..0x1F && ch != '\n' && ch != '\r' && ch != '\t') || code == 0x7F
            if (illegalControl) {
                val hex = code.toString(16).uppercase().padStart(4, '0')
                issues += RulePackIssue("CONTROL_CHAR", "$", "规则包包含非法控制字符 U+$hex（字符偏移 $index）")
                return null
            }
        }
        return text
    }

    // ---------------------------------------------------------------------
    // 2. 严格 JSON
    // ---------------------------------------------------------------------

    private fun parseStrictJson(text: String, issues: MutableList<RulePackIssue>): JsonElement? {
        return try {
            strictJson.parseToJsonElement(text)
        } catch (e: SerializationException) {
            val detail = e.message?.lineSequence()?.firstOrNull().orEmpty()
            issues += RulePackIssue("INVALID_JSON", "$", "严格 JSON 解析失败: $detail")
            null
        } catch (e: IllegalArgumentException) {
            issues += RulePackIssue("INVALID_JSON", "$", "严格 JSON 解析失败: ${e.message.orEmpty()}")
            null
        }
    }

    // ---------------------------------------------------------------------
    // 3. 禁用密钥字段名递归扫描
    // ---------------------------------------------------------------------

    private fun scanForbiddenKeys(element: JsonElement, path: String, issues: MutableList<RulePackIssue>) {
        when (element) {
            is JsonObject -> {
                for ((key, value) in element) {
                    val childPath = if (path == "$") "$.$key" else "$path.$key"
                    if (normalizeKey(key) in FORBIDDEN_KEY_TOKENS) {
                        issues += RulePackIssue(
                            "FORBIDDEN_KEY",
                            childPath,
                            "规则包禁止包含疑似密钥/凭据字段名: $key（仅报告路径，不输出字段值）"
                        )
                    }
                    scanForbiddenKeys(value, childPath, issues)
                }
            }
            is JsonArray -> {
                element.forEachIndexed { index, item ->
                    scanForbiddenKeys(item, "$path[$index]", issues)
                }
            }
            else -> Unit
        }
    }

    private fun normalizeKey(key: String): String {
        val builder = StringBuilder(key.length)
        for (ch in key.lowercase()) {
            if (ch != '_' && ch != '-') builder.append(ch)
        }
        return builder.toString()
    }

    // ---------------------------------------------------------------------
    // 4. 严格结构校验（kotlinx.serialization.json.Json 解释本地 Schema 子集）
    // ---------------------------------------------------------------------

    /**
     * 零第三方依赖的本地 Schema 子集校验，覆盖仓库 rules/v1/schemas 用到的全部约束：
     * type / const / enum / required / properties / additionalProperties / min-maxProperties /
     * items / min-maxItems / uniqueItems / min-maxLength / pattern(RE2/J) / minimum-maximum /
     * allOf / anyOf / oneOf / not / 本地 `#/$defs/...` $ref。
     * 不拉取远程引用，不回显字段值（只报路径与规则语义）。
     */
    private fun validateAgainstSchema(
        schemaText: String,
        root: JsonObject,
        kind: RulePackKind
    ): List<RulePackIssue> {
        if (schemaText.length > MAX_SCHEMA_CHARS) {
            return listOf(RulePackIssue("SCHEMA_ENGINE_ERROR", "$", "Schema 文本超过上限 $MAX_SCHEMA_CHARS 字符"))
        }
        return try {
            val schema = strictJson.parseToJsonElement(schemaText) as? JsonObject
                ?: return listOf(RulePackIssue("SCHEMA_ENGINE_ERROR", "$", "Schema 顶层必须是 JSON 对象"))
            val issues = mutableListOf<RulePackIssue>()

            fun childPath(parent: String, key: String): String =
                if (parent == "$") "$.$key" else "$parent.$key"

            fun violation(
                path: String,
                detail: String,
                target: MutableList<RulePackIssue>? = null
            ) {
                (target ?: issues) += RulePackIssue("SCHEMA_VIOLATION", path, "${kind.wire}: $detail")
            }

            fun engineError(
                path: String,
                detail: String,
                target: MutableList<RulePackIssue>? = null
            ) {
                (target ?: issues) += RulePackIssue("SCHEMA_ENGINE_ERROR", path, detail)
            }

            fun resolveRef(ref: String): JsonObject? {
                if (!ref.startsWith("#/")) return null
                var current: JsonElement = schema
                for (rawToken in ref.removePrefix("#/").split('/')) {
                    val token = rawToken.replace("~1", "/").replace("~0", "~")
                    current = (current as? JsonObject)?.get(token) ?: return null
                }
                return current as? JsonObject
            }

            fun matchesType(element: JsonElement, type: String): Boolean = when (type) {
                "object" -> element is JsonObject
                "array" -> element is JsonArray
                "string" -> element is JsonPrimitive && element.isString
                "boolean" -> element is JsonPrimitive && element.booleanOrNull != null
                "integer" -> element is JsonPrimitive && !element.isString &&
                    (element.intOrNull != null || element.longOrNull != null)
                "number" -> element is JsonPrimitive && !element.isString && element.doubleOrNull != null
                "null" -> element is JsonNull
                else -> true
            }

            fun validateNode(
                node: JsonObject,
                instance: JsonElement,
                path: String,
                depth: Int,
                target: MutableList<RulePackIssue>? = null
            ) {
                if (depth > MAX_SCHEMA_DEPTH) {
                    violation(path, "结构嵌套超过深度上限 $MAX_SCHEMA_DEPTH", target)
                    return
                }
                val ref = (node["\$ref"] as? JsonPrimitive)?.content
                if (ref != null) {
                    val resolved = resolveRef(ref)
                    if (resolved == null) {
                        engineError(path, "无法解析本地 Schema 引用", target)
                    } else {
                        validateNode(resolved, instance, path, depth + 1, target)
                    }
                }

                node["type"]?.let { typeElement ->
                    val allowed = when (typeElement) {
                        is JsonArray -> typeElement.mapNotNull { (it as? JsonPrimitive)?.content }
                        is JsonPrimitive -> listOf(typeElement.content)
                        else -> emptyList()
                    }
                    if (allowed.isNotEmpty() && allowed.none { matchesType(instance, it) }) {
                        violation(path, "类型不匹配，期望 ${allowed.joinToString("|")}", target)
                    }
                }

                node["const"]?.let { expected ->
                    if (instance != expected) violation(path, "值必须等于 Schema 常量", target)
                }
                (node["enum"] as? JsonArray)?.let { allowed ->
                    if (instance !in allowed) violation(path, "值不在 Schema 允许的枚举内", target)
                }

                (node["allOf"] as? JsonArray)?.forEach { branch ->
                    (branch as? JsonObject)?.let { validateNode(it, instance, path, depth + 1, target) }
                }
                (node["anyOf"] as? JsonArray)?.let { branches ->
                    val passCount = branches.count { branch ->
                        val branchIssues = mutableListOf<RulePackIssue>()
                        (branch as? JsonObject)?.let {
                            validateNode(it, instance, path, depth + 1, branchIssues)
                        }
                        branchIssues.isEmpty()
                    }
                    if (passCount == 0) violation(path, "不满足 Schema anyOf 任一分支", target)
                }
                (node["oneOf"] as? JsonArray)?.let { branches ->
                    val passCount = branches.count { branch ->
                        val branchIssues = mutableListOf<RulePackIssue>()
                        (branch as? JsonObject)?.let {
                            validateNode(it, instance, path, depth + 1, branchIssues)
                        }
                        branchIssues.isEmpty()
                    }
                    if (passCount != 1) violation(path, "必须且仅满足 Schema oneOf 的一个分支", target)
                }
                (node["not"] as? JsonObject)?.let { negated ->
                    val negatedIssues = mutableListOf<RulePackIssue>()
                    validateNode(negated, instance, path, depth + 1, negatedIssues)
                    if (negatedIssues.isEmpty()) violation(path, "不得满足 Schema not 约束", target)
                }

                when (instance) {
                    is JsonObject -> {
                        (node["required"] as? JsonArray)?.forEach { required ->
                            val key = (required as? JsonPrimitive)?.content ?: return@forEach
                            if (!instance.containsKey(key)) {
                                violation(childPath(path, key), "缺少必填字段", target)
                            }
                        }
                        val properties = (node["properties"] as? JsonObject) ?: JsonObject(emptyMap())
                        for ((key, propertySchema) in properties) {
                            val value = instance[key] ?: continue
                            (propertySchema as? JsonObject)?.let {
                                validateNode(it, value, childPath(path, key), depth + 1, target)
                            }
                        }
                        if ((node["additionalProperties"] as? JsonPrimitive)?.booleanOrNull == false) {
                            for (key in instance.keys) {
                                if (key !in properties) {
                                    violation(childPath(path, key), "不允许额外字段", target)
                                }
                            }
                        }
                        (node["minProperties"] as? JsonPrimitive)?.intOrNull?.let { min ->
                            if (instance.size < min) violation(path, "对象属性数少于下限 $min", target)
                        }
                        (node["maxProperties"] as? JsonPrimitive)?.intOrNull?.let { max ->
                            if (instance.size > max) violation(path, "对象属性数超过上限 $max", target)
                        }
                    }
                    is JsonArray -> {
                        (node["items"] as? JsonObject)?.let { itemSchema ->
                            instance.forEachIndexed { index, item ->
                                validateNode(itemSchema, item, "$path[$index]", depth + 1, target)
                            }
                        }
                        (node["minItems"] as? JsonPrimitive)?.intOrNull?.let { min ->
                            if (instance.size < min) violation(path, "数组元素数少于下限 $min", target)
                        }
                        (node["maxItems"] as? JsonPrimitive)?.intOrNull?.let { max ->
                            if (instance.size > max) violation(path, "数组元素数超过上限 $max", target)
                        }
                        if ((node["uniqueItems"] as? JsonPrimitive)?.booleanOrNull == true) {
                            val seen = HashSet<JsonElement>(instance.size)
                            if (instance.any { !seen.add(it) }) {
                                violation(path, "数组元素必须唯一", target)
                            }
                        }
                    }
                    is JsonPrimitive -> {
                        if (instance.isString) {
                            val value = instance.content
                            (node["minLength"] as? JsonPrimitive)?.intOrNull?.let { min ->
                                if (value.length < min) violation(path, "字符串长度少于下限 $min", target)
                            }
                            (node["maxLength"] as? JsonPrimitive)?.intOrNull?.let { max ->
                                if (value.length > max) violation(path, "字符串长度超过上限 $max", target)
                            }
                            (node["pattern"] as? JsonPrimitive)?.content?.let { pattern ->
                                val matched = try {
                                    Re2Pattern.compile(pattern).matcher(value).find()
                                } catch (_: Exception) {
                                    engineError("$", "Schema RE2 正则非法", target)
                                    return@let
                                }
                                if (!matched) violation(path, "字符串不匹配 Schema 正则约束", target)
                            }
                        } else {
                            val numeric = instance.doubleOrNull
                            if (numeric != null) {
                                (node["minimum"] as? JsonPrimitive)?.doubleOrNull?.let { min ->
                                    if (numeric < min) violation(path, "数值小于下限 $min", target)
                                }
                                (node["maximum"] as? JsonPrimitive)?.doubleOrNull?.let { max ->
                                    if (numeric > max) violation(path, "数值大于上限 $max", target)
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            }

            validateNode(schema, root, "$", 0)
            issues.sortedWith(compareBy<RulePackIssue>({ it.path }, { it.message }))
        } catch (e: Exception) {
            listOf(
                RulePackIssue(
                    "SCHEMA_ENGINE_ERROR",
                    "$",
                    "Schema 校验引擎异常: ${e.javaClass.simpleName}"
                )
            )
        }
    }

    private fun loadBundledSchema(kind: RulePackKind): String? {
        val loader = RulePackLoader::class.java.classLoader
        val stream = loader?.getResourceAsStream(kind.schemaResource)
            ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(kind.schemaResource)
            ?: return null
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    // ---------------------------------------------------------------------
    // 5. 语义二次校验
    // ---------------------------------------------------------------------

    private fun semanticValidate(kind: RulePackKind, root: JsonObject): List<RulePackIssue> {
        val issues = mutableListOf<RulePackIssue>()
        val seenIds = mutableSetOf<String>()

        fun checkId(id: String?, path: String) {
            if (id.isNullOrBlank()) {
                issues += RulePackIssue("EMPTY_ID", path, "规则 id 不能为空")
                return
            }
            if (!seenIds.add(id)) {
                issues += RulePackIssue("DUPLICATE_ID", path, "规则 id 在包内重复: $id")
            }
        }

        when (kind) {
            RulePackKind.PRIVACY_RULES -> {
                for (layerName in PRIVACY_LAYERS) {
                    root.objArray(layerName).forEachIndexed { index, rule ->
                        val rulePath = "$.${layerName}[$index]"
                        checkId(rule.str("rule_id"), "$rulePath.rule_id")

                        val builtin = rule.bool("builtin") ?: false
                        val scope = rule.str("outbound_scope") ?: "LOCAL_ONLY"
                        if (builtin && scope == "PUBLIC") {
                            issues += RulePackIssue(
                                "BUILTIN_PUBLIC_FORBIDDEN",
                                "$rulePath.outbound_scope",
                                "内置隐私规则禁止公网外发：builtin=true 时 outbound_scope 不得为 PUBLIC"
                            )
                        }

                        when (layerName) {
                            "layer_dir_rules" -> {
                                rule.strArray("patterns").forEachIndexed { patternIndex, pattern ->
                                    checkPathTemplate(pattern, "$rulePath.patterns[$patternIndex]", issues)
                                }
                            }
                            "layer_name_type_rules" -> {
                                rule.strArray("patterns").forEachIndexed { patternIndex, pattern ->
                                    if (pattern.isBlank()) {
                                        issues += RulePackIssue(
                                            "EMPTY_PATTERN",
                                            "$rulePath.patterns[$patternIndex]",
                                            "关键词模式不能为空"
                                        )
                                    }
                                }
                            }
                            "layer_content_rules" -> {
                                val patternType = rule.str("pattern_type").orEmpty()
                                rule.strArray("patterns").forEachIndexed { patternIndex, pattern ->
                                    if (patternType == "REGEX" || patternType == "BUILTIN_ALGORITHM") {
                                        checkRegex(pattern, "$rulePath.patterns[$patternIndex]", issues)
                                    } else if (pattern.isBlank()) {
                                        issues += RulePackIssue(
                                            "EMPTY_PATTERN",
                                            "$rulePath.patterns[$patternIndex]",
                                            "匹配模式不能为空"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            RulePackKind.APP_SIGNATURE_RULES -> {
                val ruleKind = root.str("rule_kind") ?: "MOD_RESOURCE"
                if (ruleKind != "MOD_RESOURCE") {
                    issues += RulePackIssue(
                        "INVALID_RULE_KIND",
                        "$.rule_kind",
                        "app_signature_rules 仅允许 rule_kind=MOD_RESOURCE"
                    )
                }
                root.objArray("rules").forEachIndexed { index, rule ->
                    val rulePath = "$.rules[$index]"
                    checkId(rule.str("rule_id"), "$rulePath.rule_id")
                    rule.obj("match")?.strArray("dir_globs")?.forEachIndexed { globIndex, glob ->
                        checkPathTemplate(glob, "$rulePath.match.dir_globs[$globIndex]", issues)
                    }
                }
            }

            RulePackKind.DOWNLOAD_SOURCES -> {
                root.objArray("sources").forEachIndexed { index, source ->
                    val sourcePath = "$.sources[$index]"
                    checkId(source.str("id"), "$sourcePath.id")
                    source.strArray("path_templates").forEachIndexed { templateIndex, template ->
                        checkPathTemplate(template, "$sourcePath.path_templates[$templateIndex]", issues)
                    }
                }
            }

            RulePackKind.RESIDUAL_RULES -> {
                root.objArray("mappings").forEachIndexed { index, mapping ->
                    val mappingPath = "$.mappings[$index]"
                    checkId(mapping.str("rule_id"), "$mappingPath.rule_id")
                    mapping.objArray("dir_patterns").forEachIndexed { patternIndex, dirPattern ->
                        val patternPath = "$mappingPath.dir_patterns[$patternIndex]"
                        checkPathTemplate(dirPattern.str("pattern").orEmpty(), "$patternPath.pattern", issues)
                        if (dirPattern.str("root") == "ANDROID_DATA" &&
                            dirPattern.str("channel_allowed") != "L3_SHIZUKU"
                        ) {
                            issues += RulePackIssue(
                                "ANDROID_DATA_CHANNEL_FORBIDDEN",
                                "$patternPath.channel_allowed",
                                "Android/data 残留目录项仅允许 L3_SHIZUKU 只读通道"
                            )
                        }
                    }
                }
            }
        }
        return issues
    }

    private fun checkRegex(pattern: String, path: String, issues: MutableList<RulePackIssue>) {
        if (pattern.isEmpty()) {
            issues += RulePackIssue("EMPTY_REGEX", path, "正则模式不能为空")
            return
        }
        if (pattern.length > MAX_REGEX_LENGTH) {
            issues += RulePackIssue(
                "REGEX_TOO_LONG",
                path,
                "正则模式长度 ${pattern.length} 超过上限 $MAX_REGEX_LENGTH"
            )
            return
        }
        try {
            Re2Pattern.compile(pattern)
        } catch (e: Exception) {
            issues += RulePackIssue(
                "INVALID_RE2_REGEX",
                path,
                "RE2/J 线性正则编译失败: ${e.javaClass.simpleName}"
            )
        }
    }

    private fun checkPathTemplate(value: String, path: String, issues: MutableList<RulePackIssue>) {
        if (value.isBlank()) {
            issues += RulePackIssue("EMPTY_PATH_TEMPLATE", path, "路径模板不能为空")
            return
        }
        val normalized = value.replace('\\', '/')
        val absolute = normalized.startsWith("/") ||
            value.startsWith("\\") ||
            DRIVE_PREFIX.containsMatchIn(value) ||
            normalized.contains("/storage/emulated/")
        if (absolute) {
            issues += RulePackIssue(
                "ABSOLUTE_PATH_FORBIDDEN",
                path,
                "路径模板禁止本机绝对路径、盘符或 /storage/emulated/ 前缀，只允许相对路径或 <USER_DIR> 占位"
            )
        }
    }

    private fun readMetadata(root: JsonObject): RulePackMetadata {
        val metadata = root.obj("metadata")
        return RulePackMetadata(
            name = metadata?.str("name").orEmpty(),
            author = metadata?.str("author").orEmpty(),
            description = metadata?.str("description").orEmpty(),
            license = metadata?.str("license").orEmpty(),
            exportedAt = metadata?.str("exported_at").orEmpty()
        )
    }

    private fun extractRuleIds(kind: RulePackKind, root: JsonObject): List<String> = when (kind) {
        RulePackKind.PRIVACY_RULES -> PRIVACY_LAYERS.flatMap { layer ->
            root.objArray(layer).mapNotNull { it.str("rule_id") }
        }
        RulePackKind.APP_SIGNATURE_RULES -> root.objArray("rules").mapNotNull { it.str("rule_id") }
        RulePackKind.DOWNLOAD_SOURCES -> root.objArray("sources").mapNotNull { it.str("id") }
        RulePackKind.RESIDUAL_RULES -> root.objArray("mappings").mapNotNull { it.str("rule_id") }
    }

    // ---------------------------------------------------------------------
    // 6. 差异预览（纯函数，可在导入前向用户展示）
    // ---------------------------------------------------------------------

    fun computeDiff(
        existingFingerprints: Map<String, String>,
        incomingFingerprints: Map<String, String>
    ): RulePackDiff {
        var added = 0
        var updated = 0
        var unchanged = 0
        var removed = 0
        for ((id, incoming) in incomingFingerprints) {
            val existing = existingFingerprints[id]
            when {
                existing == null -> added++
                existing == incoming -> unchanged++
                else -> updated++
            }
        }
        for (id in existingFingerprints.keys) {
            if (!incomingFingerprints.containsKey(id)) removed++
        }
        return RulePackDiff(
            added = added,
            updated = updated,
            unchanged = unchanged,
            removedIfReplace = removed
        )
    }

    /** 按规则包类型生成 incoming 指纹表（供差异预览与导入共用）。 */
    fun incomingFingerprints(pack: RulePack): Map<String, String> = when (pack.kind) {
        RulePackKind.PRIVACY_RULES -> privacyEntities(pack, emptyMap(), 0L)
            .associate { it.ruleId to privacyFingerprint(it) }
        RulePackKind.APP_SIGNATURE_RULES -> appSignatureEntities(pack)
            .associate { it.ruleId to it.signatureJson }
        RulePackKind.RESIDUAL_RULES -> residualEntities(pack)
            .associate { it.ruleId to it.signatureJson }
        RulePackKind.DOWNLOAD_SOURCES -> downloadSourceEntities(pack)
            .associate { it.ruleId to it.signatureJson }
    }

    // ---------------------------------------------------------------------
    // 7. 单事务原子导入
    // ---------------------------------------------------------------------

    suspend fun importPack(
        db: InSituDatabase,
        pack: RulePack,
        policy: RulePackImportPolicy = RulePackImportPolicy.MERGE,
        nowMs: Long = clockMs()
    ): RulePackImportOutcome {
        return db.useWriterConnection { transactor ->
            transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
                when (pack.kind) {
                    RulePackKind.PRIVACY_RULES -> importPrivacyRules(db, pack, policy, nowMs)
                    RulePackKind.APP_SIGNATURE_RULES -> importAppSignatureRules(db, pack, policy, nowMs)
                    RulePackKind.RESIDUAL_RULES -> importResidualRules(db, pack, policy, nowMs)
                    RulePackKind.DOWNLOAD_SOURCES -> importDownloadSources(db, pack, policy, nowMs)
                }
            }
        }
    }

    private suspend fun importPrivacyRules(
        db: InSituDatabase,
        pack: RulePack,
        policy: RulePackImportPolicy,
        nowMs: Long
    ): RulePackImportOutcome {
        val existingList = db.privacyRuleDao().listAll()
        val existingById = existingList.associateBy { it.ruleId }
        val incoming = privacyEntities(pack, existingById, nowMs)
        val incomingIds = incoming.map { it.ruleId }.toSet()

        val existingFingerprints = existingList.associate { it.ruleId to privacyFingerprint(it) }
        val incomingFingerprints = incoming.associate { it.ruleId to privacyFingerprint(it) }
        val diff = computeDiff(existingFingerprints, incomingFingerprints)

        if (incoming.isNotEmpty()) {
            db.privacyRuleDao().upsertAll(incoming)
        }

        var removed = 0
        if (policy == RulePackImportPolicy.REPLACE_KIND) {
            val staleIds = existingList
                .filter { !it.builtin && !it.lockedPublic && it.ruleId !in incomingIds }
                .map { it.ruleId }
            if (staleIds.isNotEmpty()) {
                removed = db.privacyRuleDao().deleteByIds(staleIds)
            }
        }

        db.actionLogDao().insert(auditLog(pack, "PRIVACY_RULES", incoming.size, removed, policy, nowMs))
        return RulePackImportOutcome(pack.kind, policy, diff, incoming.size, removed)
    }

    private suspend fun importAppSignatureRules(
        db: InSituDatabase,
        pack: RulePack,
        policy: RulePackImportPolicy,
        nowMs: Long
    ): RulePackImportOutcome {
        val ruleKind = pack.root.str("rule_kind") ?: "MOD_RESOURCE"
        return importSignatureKind(db, pack, policy, nowMs, ruleKind, appSignatureEntities(pack))
    }

    private suspend fun importResidualRules(
        db: InSituDatabase,
        pack: RulePack,
        policy: RulePackImportPolicy,
        nowMs: Long
    ): RulePackImportOutcome {
        return importSignatureKind(db, pack, policy, nowMs, RULE_KIND_RESIDUAL_DIR, residualEntities(pack))
    }

    private suspend fun importDownloadSources(
        db: InSituDatabase,
        pack: RulePack,
        policy: RulePackImportPolicy,
        nowMs: Long
    ): RulePackImportOutcome {
        return importSignatureKind(db, pack, policy, nowMs, RULE_KIND_SOURCE_TEMPLATE, downloadSourceEntities(pack))
    }

    private suspend fun importSignatureKind(
        db: InSituDatabase,
        pack: RulePack,
        policy: RulePackImportPolicy,
        nowMs: Long,
        ruleKind: String,
        incoming: List<AppSignatureRuleEntity>
    ): RulePackImportOutcome {
        val existingList = db.appSignatureRuleDao().listAll().filter { it.ruleKind == ruleKind }
        val existingIds = existingList.map { it.ruleId }.toSet()
        val incomingIds = incoming.map { it.ruleId }.toSet()

        val existingFingerprints = existingList.associate { it.ruleId to it.signatureJson }
        val incomingFingerprints = incoming.associate { it.ruleId to it.signatureJson }
        val diff = computeDiff(existingFingerprints, incomingFingerprints)

        if (incoming.isNotEmpty()) {
            db.appSignatureRuleDao().upsertAll(incoming)
        }

        var removed = 0
        if (policy == RulePackImportPolicy.REPLACE_KIND) {
            val staleIds = existingIds.filter { it !in incomingIds }
            if (staleIds.isNotEmpty()) {
                removed = db.appSignatureRuleDao().deleteByKindNotIn(ruleKind, incomingIds.toList())
            }
        }

        db.actionLogDao().insert(auditLog(pack, ruleKind, incoming.size, removed, policy, nowMs))
        return RulePackImportOutcome(pack.kind, policy, diff, incoming.size, removed)
    }

    private fun privacyEntities(
        pack: RulePack,
        existingById: Map<String, PrivacyRuleEntity>,
        nowMs: Long
    ): List<PrivacyRuleEntity> {
        val out = ArrayList<PrivacyRuleEntity>()
        val layerSpecs = listOf(
            "layer_dir_rules" to "DIR",
            "layer_name_type_rules" to "NAME_TYPE",
            "layer_content_rules" to "CONTENT_REGEX"
        )
        for ((layerKey, layerWire) in layerSpecs) {
            pack.root.objArray(layerKey).forEach { rule ->
                val ruleId = rule.str("rule_id") ?: return@forEach
                val existing = existingById[ruleId]
                val builtin = rule.bool("builtin") ?: false
                val lockedPublic = rule.bool("locked_public") ?: false
                val allowPublicChange = rule.bool("allow_public_change") ?: true
                var outboundScope = rule.str("outbound_scope") ?: "LOCAL_ONLY"
                var effectiveBuiltin = builtin
                var effectiveLockedPublic = lockedPublic || !allowPublicChange

                // 替换策略仍强制保留 locked_public=true 内置规则不被公网化
                if (existing != null && existing.builtin && existing.lockedPublic) {
                    effectiveBuiltin = true
                    effectiveLockedPublic = true
                    if (outboundScope == "PUBLIC") {
                        outboundScope = existing.outboundScope
                    }
                }
                if (effectiveBuiltin && outboundScope == "PUBLIC") {
                    outboundScope = "LOCAL_ONLY"
                }

                out.add(
                    PrivacyRuleEntity(
                        ruleId = ruleId,
                        layer = layerWire,
                        name = rule.str("name") ?: ruleId,
                        patternType = rule.str("pattern_type") ?: "GLOB",
                        patternsJson = JsonArrays.encode(rule.strArray("patterns")),
                        extensionsJson = JsonArrays.encode(rule.strArray("extensions")),
                        builtinDetector = rule.str("builtin_detector"),
                        outboundScope = outboundScope,
                        builtin = effectiveBuiltin,
                        lockedPublic = effectiveLockedPublic,
                        enabled = rule.bool("enabled") ?: true,
                        priority = rule.int("priority") ?: 100,
                        maxScanChars = rule.int("max_scan_chars") ?: 500_000,
                        createdAtMs = existing?.createdAtMs ?: nowMs,
                        updatedAtMs = nowMs
                    )
                )
            }
        }
        return out
    }

    private fun appSignatureEntities(pack: RulePack): List<AppSignatureRuleEntity> {
        val ruleKind = pack.root.str("rule_kind") ?: "MOD_RESOURCE"
        val packVersion = pack.metadata.name.ifBlank { "v1" }
        return pack.root.objArray("rules").mapNotNull { rule ->
            val ruleId = rule.str("rule_id") ?: return@mapNotNull null
            AppSignatureRuleEntity(
                ruleId = ruleId,
                ruleKind = ruleKind,
                packageName = rule.str("package_name"),
                dirPattern = null,
                signatureJson = rule.toString(),
                priority = rule.int("priority") ?: 100,
                enabled = rule.bool("enabled") ?: true,
                packVersion = packVersion
            )
        }
    }

    private fun residualEntities(pack: RulePack): List<AppSignatureRuleEntity> {
        val packVersion = pack.metadata.name.ifBlank { "v1" }
        return pack.root.objArray("mappings").mapNotNull { mapping ->
            val ruleId = mapping.str("rule_id") ?: return@mapNotNull null
            val dirPattern = mapping.objArray("dir_patterns").firstOrNull()?.str("pattern")
            AppSignatureRuleEntity(
                ruleId = ruleId,
                ruleKind = RULE_KIND_RESIDUAL_DIR,
                packageName = mapping.str("package_name"),
                dirPattern = dirPattern,
                signatureJson = mapping.toString(),
                priority = 100,
                enabled = true,
                packVersion = packVersion
            )
        }
    }

    private fun downloadSourceEntities(pack: RulePack): List<AppSignatureRuleEntity> {
        val packVersion = pack.metadata.name.ifBlank { "v1" }
        val out = ArrayList<AppSignatureRuleEntity>()
        pack.root.objArray("sources").forEachIndexed { index, source ->
            val sourceId = source.str("id") ?: return@forEachIndexed
            out.add(
                AppSignatureRuleEntity(
                    ruleId = "source.$sourceId",
                    ruleKind = RULE_KIND_SOURCE_TEMPLATE,
                    packageName = null,
                    dirPattern = source.strArray("path_templates").firstOrNull(),
                    signatureJson = source.toString(),
                    priority = index + 1,
                    enabled = true,
                    packVersion = packVersion
                )
            )
        }
        // 残片后缀、烂尾规则与稳定窗口策略打包为一条策略型模板记录，避免信息丢失
        val policyJson = buildJsonObject {
            put("partial_download_suffixes", pack.root["partial_download_suffixes"] ?: JsonArray(emptyList()))
            put("stalled_fragment_rule", pack.root["stalled_fragment_rule"] ?: JsonObject(emptyMap()))
            put("stability_policy", pack.root["stability_policy"] ?: JsonObject(emptyMap()))
        }
        out.add(
            AppSignatureRuleEntity(
                ruleId = "source.policy.v1",
                ruleKind = RULE_KIND_SOURCE_TEMPLATE,
                packageName = null,
                dirPattern = null,
                signatureJson = policyJson.toString(),
                priority = 10_000,
                enabled = true,
                packVersion = packVersion
            )
        )
        return out
    }

    private fun auditLog(
        pack: RulePack,
        targetKind: String,
        applied: Int,
        removed: Int,
        policy: RulePackImportPolicy,
        nowMs: Long
    ): ActionLogEntity {
        return ActionLogEntity(
            logId = "rule_import:${pack.kind.wire}:$nowMs",
            actionId = null,
            itemId = null,
            undoOfActionId = null,
            actionType = "RULE_PACK_IMPORT",
            triggerSource = "RULE_PACK_LOADER",
            eventKind = "RULE_IMPORT",
            fileId = null,
            sourcePath = pack.metadata.name.ifBlank { pack.kind.wire },
            targetPath = "$targetKind:$policy:$applied/$removed",
            result = "SUCCESS",
            errorReason = null,
            bytesAffected = pack.sourceBytes.toLong(),
            crossVolume = false,
            channel = "LOCAL",
            createdAtMs = nowMs,
            tzOffsetMin = 0
        )
    }

    companion object {
        const val MAX_PACK_BYTES: Int = 1_048_576
        const val MAX_REGEX_LENGTH: Int = 2_000
        private const val MAX_SCHEMA_CHARS: Int = 512_000
        private const val MAX_SCHEMA_DEPTH: Int = 32
        const val RULE_KIND_MOD_RESOURCE: String = "MOD_RESOURCE"
        const val RULE_KIND_APK_PATTERN: String = "APK_PATTERN"
        const val RULE_KIND_SOURCE_TEMPLATE: String = "SOURCE_TEMPLATE"
        const val RULE_KIND_RESIDUAL_DIR: String = "RESIDUAL_DIR"

        val FORBIDDEN_KEY_TOKENS: Set<String> = setOf(
            "apikey",
            "secret",
            "clientsecret",
            "password",
            "passwd",
            "authorization",
            "accesstoken",
            "refreshtoken",
            "privatekey",
            "bearer"
        )

        private val PRIVACY_LAYERS = listOf("layer_dir_rules", "layer_name_type_rules", "layer_content_rules")
        private val DRIVE_PREFIX = Regex("^[A-Za-z]:")
        private val strictJson = Json { isLenient = false }

        fun privacyFingerprint(entity: PrivacyRuleEntity): String {
            return listOf(
                entity.layer,
                entity.name,
                entity.patternType,
                entity.patternsJson,
                entity.extensionsJson,
                entity.builtinDetector.orEmpty(),
                entity.outboundScope,
                entity.builtin.toString(),
                entity.lockedPublic.toString(),
                entity.enabled.toString(),
                entity.priority.toString(),
                entity.maxScanChars.toString()
            ).joinToString("|")
        }
    }
}

// -------------------------------------------------------------------------
// JsonElement 安全访问小工具（仅在 Schema 已校验或语义校验容错阶段使用）
// -------------------------------------------------------------------------

private fun JsonObject.str(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.obj(key: String): JsonObject? =
    this[key] as? JsonObject

private fun JsonObject.objArray(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

private fun JsonObject.strArray(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { element ->
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    }.orEmpty()
