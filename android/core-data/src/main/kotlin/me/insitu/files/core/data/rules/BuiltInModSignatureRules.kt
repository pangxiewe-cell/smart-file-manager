package me.insitu.files.core.data.rules

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.AppSignatureRuleEntity
import me.insitu.files.core.domain.classify.ModSignatureRule
import me.insitu.files.core.domain.model.ResourceType

/**
 * 将入库的内置规则包 `app_signature_rules` 还原为分类引擎可直接消费的 [ModSignatureRule]。
 * 规则正文来自本地 Room，不联网、不解析 tracker 地址、不做物理写。
 */
object BuiltInModSignatureRules {
    private const val RULE_KIND_MOD_RESOURCE = "MOD_RESOURCE"
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun load(db: InSituDatabase): List<ModSignatureRule> =
        db.appSignatureRuleDao().listEnabledByKind(RULE_KIND_MOD_RESOURCE)
            .mapNotNull { entity -> fromJson(entity) }

    fun fromJson(entity: AppSignatureRuleEntity): ModSignatureRule? = runCatching {
        val root = json.parseToJsonElement(entity.signatureJson) as? JsonObject ?: return null
        val match = root.obj("match") ?: JsonObject(emptyMap())
        val firstMagic = match.array("magic_signatures").firstOrNull()?.str("hex")
        val manifestProofPolicy = root.str("manifest_proof_policy").orEmpty()
        ModSignatureRule(
            ruleId = entity.ruleId,
            enabled = entity.enabled,
            priority = entity.priority,
            extensions = match.strSet("extensions"),
            magicHex = firstMagic?.takeIf { it.isNotBlank() },
            zipEntriesAny = match.strSet("zip_entries_any"),
            zipEntriesAll = match.strSet("zip_entries_all"),
            dirGlobs = match.strList("dir_globs"),
            resourceType = ResourceType.fromWire(root.str("resource_type") ?: "software_resource"),
            confidence = root.double("confidence") ?: 0.8,
            hostAppDesc = root.str("host_app_hint"),
            excludeIfApk = root.bool("exclude_if_apk") ?: true,
            requireMinecraftManifestProof = manifestProofPolicy.startsWith("REQUIRE", ignoreCase = true),
            protectedByDefault = root.bool("protected_by_default") ?: true
        )
    }.getOrNull()

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.array(key: String): List<JsonObject> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun JsonObject.strSet(key: String): Set<String> = strList(key).toSet()

    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
}
