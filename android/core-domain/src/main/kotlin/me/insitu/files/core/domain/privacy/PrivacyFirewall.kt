package me.insitu.files.core.domain.privacy

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.ai.PrivacyBlockReason
import me.insitu.files.core.domain.ai.PrivacyEvaluation
import me.insitu.files.core.domain.ai.TargetScope
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.model.OutboundScope
import me.insitu.files.core.domain.model.PrivacyLayer
import me.insitu.files.core.domain.model.PrivacyPatternType
import me.insitu.files.core.domain.model.PrivacyRule
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

open class PrivacyFirewall(
    initialRules: List<PrivacyRule> = defaultBuiltinRules(),
    private val ruleEvaluatorOverride: ((PrivacyRule, String) -> Boolean)? = null
) {
    private val rules = CopyOnWriteArrayList<PrivacyRule>()

    init {
        initialRules.forEach { addRule(it) }
    }

    companion object {
        private const val MAX_PATTERN_CHARS = 512

        val ID_CARD_PATTERN: Pattern =
            Pattern.compile("[1-9][0-9]{5}(?:19|20)[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[0-9]{3}[0-9Xx]")
        val BANK_CARD_PATTERN: Pattern = Pattern.compile("[0-9]{16,19}")
        val PHONE_PATTERN: Pattern = Pattern.compile("1[3-9][0-9]{9}")
        val EMAIL_PATTERN: Pattern = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")

        private val ID_WEIGHTS = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        private const val ID_CHECK_CODES = "10X98765432"

        fun isValidChineseId18(value: String): Boolean {
            if (value.length != 18 || !ID_CARD_PATTERN.matcher(value).matches()) return false
            var sum = 0
            for (i in 0 until 17) {
                val d = value[i].digitToIntOrNull() ?: return false
                sum += d * ID_WEIGHTS[i]
            }
            return value[17].uppercaseChar() == ID_CHECK_CODES[sum % 11]
        }

        fun isValidLuhn(value: String): Boolean {
            if (value.length !in 16..19 || value.any { !it.isDigit() }) return false
            var sum = 0
            var doubleDigit = false
            for (i in value.indices.reversed()) {
                var d = value[i].digitToInt()
                if (doubleDigit) {
                    d *= 2
                    if (d > 9) d -= 9
                }
                sum += d
                doubleDigit = !doubleDigit
            }
            return sum % 10 == 0
        }

        fun isRe2Compatible(pattern: String): Boolean {
            if (pattern.isBlank() || pattern.length > MAX_PATTERN_CHARS || pattern.contains('\u0000')) return false
            return try {
                Pattern.compile(pattern)
                true
            } catch (_: PatternSyntaxException) {
                false
            }
        }

        fun defaultBuiltinRules(): List<PrivacyRule> = listOf(
            PrivacyRule(
                ruleId = "prv.dir.private_docs", layer = PrivacyLayer.DIR, name = "私人资料与证件目录",
                patternType = PrivacyPatternType.GLOB, patterns = listOf("Documents/私人/**", "Pictures/证件/**", "Documents/证件/**"),
                outboundScope = OutboundScope.LOCAL_ONLY, builtin = true, lockedPublic = true, allowPublicChange = false, priority = 10
            ),
            PrivacyRule(
                ruleId = "prv.name.id_doc_images", layer = PrivacyLayer.NAME_TYPE, name = "证件关键词与敏感文档扩展名",
                patternType = PrivacyPatternType.EXTENSION_PLUS_KEYWORD, patterns = listOf("身份证", "护照", "户口本", "驾驶证", "社保卡"),
                extensions = listOf("jpg", "jpeg", "png", "webp", "pdf"), outboundScope = OutboundScope.LOCAL_ONLY,
                builtin = true, lockedPublic = true, allowPublicChange = false, priority = 10
            ),
            PrivacyRule(
                ruleId = "prv.name.sensitive_docs", layer = PrivacyLayer.NAME_TYPE, name = "病历与财务命名关键词",
                patternType = PrivacyPatternType.KEYWORD_ANY, patterns = listOf("病历", "体检", "工资", "银行流水", "成绩单", "合同", "简历"),
                outboundScope = OutboundScope.LOCAL_ONLY, builtin = true, lockedPublic = true, allowPublicChange = false, priority = 15
            ),
            PrivacyRule(
                ruleId = "prv.content.id_card_18", layer = PrivacyLayer.CONTENT_REGEX, name = "中国居民身份证 18 位校验位",
                patternType = PrivacyPatternType.BUILTIN_ALGORITHM, patterns = listOf(ID_CARD_PATTERN.pattern()),
                builtinDetector = "CN_ID_CARD_18", outboundScope = OutboundScope.LOCAL_ONLY,
                builtin = true, lockedPublic = true, allowPublicChange = false, priority = 10
            ),
            PrivacyRule(
                ruleId = "prv.content.bank_card_luhn", layer = PrivacyLayer.CONTENT_REGEX, name = "银行卡 16-19 位 Luhn 校验",
                patternType = PrivacyPatternType.BUILTIN_ALGORITHM, patterns = listOf(BANK_CARD_PATTERN.pattern()),
                builtinDetector = "BANK_CARD_LUHN", outboundScope = OutboundScope.LOCAL_ONLY,
                builtin = true, lockedPublic = true, allowPublicChange = false, priority = 20
            ),
            PrivacyRule(
                ruleId = "prv.content.phone_cn", layer = PrivacyLayer.CONTENT_REGEX, name = "中国大陆手机号",
                patternType = PrivacyPatternType.REGEX, patterns = listOf("1[3-9][0-9]{9}"), builtinDetector = "CN_PHONE_11",
                outboundScope = OutboundScope.LOCAL_ONLY, builtin = true, lockedPublic = false, allowPublicChange = true, priority = 30
            ),
            PrivacyRule(
                ruleId = "prv.content.email", layer = PrivacyLayer.CONTENT_REGEX, name = "电子邮箱",
                patternType = PrivacyPatternType.REGEX, patterns = listOf(EMAIL_PATTERN.pattern()), builtinDetector = "EMAIL",
                outboundScope = OutboundScope.LOCAL_ONLY, builtin = true, lockedPublic = false, allowPublicChange = true, priority = 40
            ),
            PrivacyRule(
                ruleId = "prv.content.medical_keywords", layer = PrivacyLayer.CONTENT_REGEX, name = "医疗敏感关键词",
                patternType = PrivacyPatternType.REGEX, patterns = listOf("病历|诊断证明|体检报告|门诊号|住院号|医保卡号"),
                outboundScope = OutboundScope.LOCAL_ONLY, builtin = true, lockedPublic = true, allowPublicChange = false, priority = 50
            )
        )
    }

    fun rules(): List<PrivacyRule> = rules.toList()

    fun addRule(rule: PrivacyRule) {
        validateRuleForSave(rule, existing = null)
        rules.add(rule)
    }

    fun updateOutboundScope(ruleId: String, targetScope: OutboundScope): PrivacyRule {
        val current = rules.firstOrNull { it.ruleId == ruleId } ?: throw IllegalArgumentException("Unknown privacy rule")
        val updated = current.copy(outboundScope = targetScope)
        validateRuleForSave(updated, existing = current)
        rules.replaceAll { if (it.ruleId == ruleId) updated else it }
        return updated
    }

    fun changeOutboundScope(ruleId: String, targetScope: OutboundScope): PrivacyRule =
        updateOutboundScope(ruleId, targetScope)

    fun isRuleUpdateAllowed(ruleId: String, targetScope: OutboundScope): Boolean =
        runCatching { validateRuleForSave(rules.first { it.ruleId == ruleId }.copy(outboundScope = targetScope), rules.first { it.ruleId == ruleId }); true }.getOrDefault(false)

    fun validateRegexForSave(pattern: String): Boolean = isRe2Compatible(pattern)

    private fun validateRuleForSave(rule: PrivacyRule, existing: PrivacyRule?) {
        require(rule.ruleId.isNotBlank() && rule.patterns.size <= 32)
        if (rule.maxScanChars <= 0) throw IllegalArgumentException("maxScanChars must be positive")
        if (rule.isLockedToNonPublic && rule.outboundScope == OutboundScope.PUBLIC) {
            throw IllegalArgumentException("Built-in or locked sensitive rule cannot use PUBLIC outbound scope")
        }
        if (existing != null && (existing.isLockedToNonPublic || existing.builtin && !existing.allowPublicChange) && rule.outboundScope == OutboundScope.PUBLIC) {
            throw IllegalArgumentException("Locked rule outbound scope cannot be relaxed to PUBLIC")
        }
        if (rule.layer == PrivacyLayer.CONTENT_REGEX && rule.patternType == PrivacyPatternType.REGEX) {
            rule.patterns.forEach { p ->
                if (!isRe2Compatible(p)) throw IllegalArgumentException("Pattern is not RE2-compatible")
            }
        }
    }

    open fun evaluate(
        role: AiRole,
        messages: List<AiMessage>,
        files: List<FilePrivacyContext>,
        endpointScope: TargetScope,
        userGlobalLocalOnly: Boolean
    ): PrivacyEvaluation {
        return try {
            evaluateInternal(messages, files, endpointScope, userGlobalLocalOnly)
        } catch (_: Exception) {
            PrivacyEvaluation(
                decisionCode = "FAIL_CLOSED",
                targetScopeAllowed = TargetScope.LOCAL,
                matchedRuleIds = emptyList(),
                scanTruncated = false,
                blockReason = PrivacyBlockReason.RULE_ENGINE_ERROR,
                reasonMessage = "Privacy rule evaluation failed; outbound blocked.",
                outboundScope = OutboundScope.LOCAL_ONLY
            )
        }
    }

    private fun evaluateInternal(
        messages: List<AiMessage>,
        files: List<FilePrivacyContext>,
        endpointScope: TargetScope,
        userGlobalLocalOnly: Boolean
    ): PrivacyEvaluation {
        if (userGlobalLocalOnly && endpointScope != TargetScope.LOCAL) {
            return PrivacyEvaluation(
                "BLOCK_LOCAL_ONLY", TargetScope.LOCAL, listOf("user.global_local_only"), false,
                PrivacyBlockReason.USER_GLOBAL_LOCAL_ONLY, "User enabled global local-only mode.", OutboundScope.LOCAL_ONLY
            )
        }
        if (endpointScope != TargetScope.LOCAL && files.any { it.preMarkedSensitive }) {
            return PrivacyEvaluation(
                "BLOCK_LOCAL_ONLY", TargetScope.LOCAL, listOf("manual.sensitive_flag"), false,
                PrivacyBlockReason.SENSITIVE_FOR_PUBLIC, "File is marked sensitive and can only be processed locally.", OutboundScope.LOCAL_ONLY
            )
        }

        var scanTruncated = false
        val enabledRules = rules.filter { it.enabled }.sortedBy { it.priority }
        for (rule in enabledRules) {
            var matched = false
            val ruleMatchedIds = mutableListOf<String>()
            when (rule.layer) {
                PrivacyLayer.DIR -> {
                    for (file in files) {
                        val path = file.physicalPath.replace('\\', '/')
                        if (rule.patterns.any { globMatch(it, path) }) {
                            matched = true
                            ruleMatchedIds.add(rule.ruleId)
                            break
                        }
                    }
                }
                PrivacyLayer.NAME_TYPE -> {
                    for (file in files) {
                        val ext = file.extension.trimStart('.').lowercase(Locale.ROOT)
                        val hit = when (rule.patternType) {
                            PrivacyPatternType.KEYWORD_ANY -> rule.patterns.any { p -> file.displayName.contains(p, ignoreCase = true) }
                            PrivacyPatternType.EXTENSION_PLUS_KEYWORD ->
                                rule.extensions.any { e -> e.trimStart('.').equals(ext, ignoreCase = true) } &&
                                    rule.patterns.any { p -> file.displayName.contains(p, ignoreCase = true) }
                            PrivacyPatternType.GLOB -> rule.patterns.any { globMatch(it, file.displayName) }
                            PrivacyPatternType.REGEX -> {
                                val text = file.displayName.take(rule.maxScanChars)
                                if (file.displayName.length > rule.maxScanChars) scanTruncated = true
                                rule.patterns.any { pat -> Pattern.compile(pat).matcher(text).find() }
                            }
                            PrivacyPatternType.BUILTIN_ALGORITHM -> false
                        }
                        if (hit) {
                            matched = true
                            ruleMatchedIds.add(rule.ruleId)
                            break
                        }
                    }
                }
                PrivacyLayer.CONTENT_REGEX -> {
                    val pieces = buildList {
                        messages.forEach { add(it.text) }
                        files.forEach { f -> f.textSample?.let { add(it) } }
                    }
                    val joined = pieces.joinToString("\n")
                    val limit = rule.maxScanChars.coerceAtMost(2_000_000)
                    val sample = if (joined.length > limit) {
                        scanTruncated = true
                        joined.substring(0, limit)
                    } else joined
                    matched = ruleEvaluatorOverride?.invoke(rule, sample) ?: matchesContentRule(rule, sample)
                    if (matched) ruleMatchedIds.add(rule.ruleId)
                }
            }
            if (matched && !rule.outboundScope.allowsEndpoint(endpointScope)) {
                val reason = if (rule.outboundScope == OutboundScope.PRIVATE_ENDPOINT && endpointScope == TargetScope.PUBLIC) {
                    "Rule only permits verified private endpoints."
                } else "Matched local-only privacy rule."
                return PrivacyEvaluation(
                    decisionCode = "BLOCK_LOCAL_ONLY",
                    targetScopeAllowed = TargetScope.LOCAL,
                    matchedRuleIds = ruleMatchedIds.distinct(),
                    scanTruncated = scanTruncated,
                    blockReason = PrivacyBlockReason.HIT_LOCAL_ONLY_RULE,
                    reasonMessage = reason,
                    outboundScope = OutboundScope.LOCAL_ONLY
                )
            }
        }

        return PrivacyEvaluation(
            decisionCode = "ALLOW",
            targetScopeAllowed = endpointScope,
            matchedRuleIds = emptyList(),
            scanTruncated = scanTruncated,
            outboundScope = when (endpointScope) {
                TargetScope.PUBLIC -> OutboundScope.PUBLIC
                TargetScope.PRIVATE -> OutboundScope.PRIVATE_ENDPOINT
                TargetScope.LOCAL -> OutboundScope.LOCAL_ONLY
            }
        )
    }

    internal fun matchesContentRule(rule: PrivacyRule, text: String): Boolean = when (rule.builtinDetector) {
        "CN_ID_CARD_18" -> containsChineseId(text)
        "BANK_CARD_LUHN" -> containsLuhnCard(text)
        "CN_PHONE_11" -> containsPhone(text)
        "EMAIL" -> EMAIL_PATTERN.matcher(text).find()
        else -> rule.patterns.any { p ->
            when (rule.patternType) {
                PrivacyPatternType.REGEX, PrivacyPatternType.BUILTIN_ALGORITHM -> Pattern.compile(p).matcher(text).find()
                else -> text.contains(p, ignoreCase = true)
            }
        }
    }

    private fun containsChineseId(text: String): Boolean {
        val m = ID_CARD_PATTERN.matcher(text)
        while (m.find()) {
            val s = m.start()
            val e = m.end()
            if ((s == 0 || !text[s - 1].isDigit()) && (e >= text.length || !text[e].isDigit()) && isValidChineseId18(m.group())) return true
        }
        return false
    }

    private fun containsLuhnCard(text: String): Boolean {
        val m = BANK_CARD_PATTERN.matcher(text)
        while (m.find()) {
            val s = m.start()
            val e = m.end()
            if ((s == 0 || !text[s - 1].isDigit()) && (e >= text.length || !text[e].isDigit()) && isValidLuhn(m.group())) return true
        }
        return false
    }

    private fun containsPhone(text: String): Boolean {
        val m = PHONE_PATTERN.matcher(text)
        while (m.find()) {
            val s = m.start()
            val e = m.end()
            if ((s == 0 || !text[s - 1].isDigit()) && (e >= text.length || !text[e].isDigit())) return true
        }
        return false
    }

    private fun globMatch(pattern: String, value: String): Boolean {
        val normalizedPattern = pattern.replace('\\', '/').trimStart('/')
        val sb = StringBuilder()
        var i = 0
        while (i < normalizedPattern.length) {
            val c = normalizedPattern[i]
            when (c) {
                '*' -> if (i + 1 < normalizedPattern.length && normalizedPattern[i + 1] == '*') {
                    if (i + 2 < normalizedPattern.length && normalizedPattern[i + 2] == '/') {
                        sb.append("(?:.*/)?"); i += 2
                    } else {
                        sb.append(".*"); i++
                    }
                } else sb.append("[^/]*")
                '?' -> sb.append("[^/]")
                '.', '(', ')', '+', '$', '^', '{', '}', '[', ']', '|', '\\' -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
            i++
        }
        val regex = Regex(sb.toString(), RegexOption.IGNORE_CASE)
        val segments = value.split('/')
        val candidates = mutableListOf(value)
        for (idx in segments.indices) candidates.add(segments.subList(idx, segments.size).joinToString("/"))
        return candidates.any { candidate -> regex.matches(candidate) || regex.matches(candidate.trimEnd('/')) }
    }
}
