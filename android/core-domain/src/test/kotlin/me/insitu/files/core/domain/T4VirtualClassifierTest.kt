package me.insitu.files.core.domain

import me.insitu.files.core.domain.classify.ClassificationInput
import me.insitu.files.core.domain.classify.DefaultVirtualClassifierEngine
import me.insitu.files.core.domain.classify.ManualOverrideSnapshot
import me.insitu.files.core.domain.classify.ModSignatureRule
import me.insitu.files.core.domain.classify.AiClassificationHint
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.ResourceType
import me.insitu.files.core.domain.parser.MagicFileProbe
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.domain.parser.ProbeSource
import me.insitu.files.core.domain.storage.StabilityDecision
import me.insitu.files.core.domain.storage.StabilityGate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class T4VirtualClassifierTest {

    private val engine = DefaultVirtualClassifierEngine()

    private fun probeSource(bytes: ByteArray): ProbeSource = object : ProbeSource {
        override val sizeBytes: Long = bytes.size.toLong()
        override fun readSlice(offset: Long, length: Int): ByteArray =
            bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
        override fun sha256(): String = "0".repeat(64)
        override fun xxhash64Hex(): String = "0".repeat(16)
        override fun quickXxhash64Hex(): String = "0".repeat(16)
    }

    private fun zipBytes(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((k, v) in entries) {
                zos.putNextEntry(ZipEntry(k))
                zos.write(v.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun archiveEntries(names: List<String>): List<ArchiveEntryData> = names.map {
        ArchiveEntryData("FILE", it, it.substringAfterLast('/'), 128L, 100L, null, false, null)
    }

    private fun inputFor(
        displayName: String,
        bytes: ByteArray,
        entries: List<String> = emptyList(),
        manual: ManualOverrideSnapshot? = null
    ): ClassificationInput {
        val ext = displayName.substringAfterLast('.', "")
        val probe = MagicFileProbe.probe(probeSource(bytes), displayName)
        return ClassificationInput(
            fileId = "fid_" + displayName.hashCode(),
            displayName = displayName,
            extension = ext,
            relativeParentDir = "Download",
            sourceTag = "DOWNLOAD",
            templateId = null,
            probe = probe,
            archiveEntries = if (entries.isEmpty()) null else archiveEntries(entries),
            existingManualOverride = manual
        )
    }

    @Test
    fun `disguised apk zip png txt and elf pdf restored by real magic and structure`() {
        // 1) APK 内容打包为 zip 扩展名（内部含 AndroidManifest.xml + classes.dex）
        val apkZip = zipBytes(mapOf("AndroidManifest.xml" to "binary-manifest", "classes.dex" to "dex\n035", "resources.arsc" to "arsc"))
        val apkRes = engine.classifyLocal(inputFor("renamed_app.zip", apkZip, listOf("AndroidManifest.xml", "classes.dex", "resources.arsc")), emptyList())
        assertEquals(PrimaryCategory.APK, apkRes.primaryCategory)
        assertFalse(apkRes.protectedFlag)
        assertTrue(apkRes.evidence.isNotEmpty())

        // 2) PNG 魔数改 .txt
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64)
        val pngRes = engine.classifyLocal(inputFor("disguised.txt", pngMagic), emptyList())
        assertEquals(PrimaryCategory.IMAGE, pngRes.primaryCategory)
        assertFalse(pngRes.protectedFlag)
        assertTrue(pngRes.auxTags.contains("扩展名异常"))

        // 3) ELF 魔数改 .pdf
        val elfMagic = byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 2, 1, 1, 0) + ByteArray(64)
        val elfRes = engine.classifyLocal(inputFor("disguised.pdf", elfMagic), emptyList())
        assertEquals(PrimaryCategory.MOD_RESOURCE, elfRes.primaryCategory)
        assertTrue(elfRes.protectedFlag)
        assertEquals(ResourceType.SOFTWARE_RESOURCE, elfRes.resourceType)
    }

    @Test
    fun `mod extensions and mod zip manifests classified as protected mod resource`() {
        val extNames = listOf("shader.mcpack", "map.mcworld", "main.obb", "pakchunk0.pak", "qwen.gguf", "model.onnx")
        for (name in extNames) {
            val ext = name.substringAfterLast('.')
            val probe = ProbeResult("UNKNOWN", "application/octet-stream", "", false, false, PrimaryCategory.OTHER, false, false)
            val input = ClassificationInput("id_$ext", name, ext, "Games/Mods", "DOWNLOAD", null, probe)
            val r = engine.classifyLocal(input, emptyList())
            assertEquals(PrimaryCategory.MOD_RESOURCE, r.primaryCategory, "Expected MOD_RESOURCE for $name")
            assertTrue(r.protectedFlag, "Mod resource $name must be protected by default")
        }

        val mcpackZip = zipBytes(mapOf("pack.mcmeta" to "{\"pack\":{\"pack_format\":6}}", "textures/a.png" to "png"))
        val r1 = engine.classifyLocal(inputFor("my_pack.zip", mcpackZip, listOf("pack.mcmeta", "textures/a.png")), emptyList())
        assertEquals(PrimaryCategory.MOD_RESOURCE, r1.primaryCategory)
        assertTrue(r1.protectedFlag)

        val fabricZip = zipBytes(mapOf("fabric.mod.json" to "{\"schemaVersion\":1}", "fabric/Mod.class" to "class"))
        val r2 = engine.classifyLocal(inputFor("fabric_mod.zip", fabricZip, listOf("fabric.mod.json", "fabric/Mod.class")), emptyList())
        assertEquals(PrimaryCategory.MOD_RESOURCE, r2.primaryCategory)
        assertTrue(r2.protectedFlag)

        val androidSideZip = zipBytes(mapOf("AndroidManifest.xml" to "plugin-manifest"))
        val r3 = engine.classifyLocal(inputFor("plugin_side.zip", androidSideZip, listOf("AndroidManifest.xml")), emptyList())
        assertEquals(PrimaryCategory.MOD_RESOURCE, r3.primaryCategory)
        assertTrue(r3.protectedFlag)

        // 明确传入了内置风格规则时同样命中
        val rules = listOf(
            ModSignatureRule("mc.pack", extensions = setOf("mcpack"), zipEntriesAny = setOf("pack.mcmeta"), resourceType = ResourceType.RESOURCE_PACK, confidence = 0.95)
        )
        assertTrue(engine.classifyLocal(inputFor("a.mcpack", zipBytes(mapOf("pack.mcmeta" to "{}")), listOf("pack.mcmeta")), rules).protectedFlag)
    }

    @Test
    fun `ordinary document zips false positive rate on mod classification under 5 percent`() {
        val ordinarySamples = listOf(
            mapOf("word/document.xml" to "<w:document/>", "[Content_Types].xml" to "<Types/>"),
            mapOf("xl/workbook.xml" to "<workbook/>", "xl/sharedStrings.xml" to "<sst/>"),
            mapOf("ppt/presentation.xml" to "<p/>"),
            mapOf("readme.txt" to "hello world", "docs/guide.md" to "# Guide"),
            mapOf("src/Main.kt" to "fun main() {}", "build.gradle.kts" to "plugins {}")
        )
        var modCount = 0
        var total = 0
        repeat(4) {
            for (files in ordinarySamples) {
                total++
                val zip = zipBytes(files)
                val r = engine.classifyLocal(inputFor("docs_${it}_${total}.zip", zip, files.keys.toList()), emptyList())
                if (r.primaryCategory == PrimaryCategory.MOD_RESOURCE) modCount++
            }
        }
        assertTrue(modCount.toDouble() / total <= 0.05, "False positive rate $modCount/$total exceeded 5%")
    }

    @Test
    fun `manual override never overwritten by reclassification or ai hint`() {
        val apkZip = zipBytes(mapOf("AndroidManifest.xml" to "m", "classes.dex" to "d"))
        val manual = ManualOverrideSnapshot(PrimaryCategory.DOCUMENT, "OFFICE", ResourceType.UNKNOWN, protectionUnlockedByUser = false)
        val input = inputFor("installer.zip", apkZip, listOf("AndroidManifest.xml", "classes.dex"), manual = manual)
        val result = engine.classifyLocal(input, emptyList())
        assertEquals(PrimaryCategory.DOCUMENT, result.primaryCategory)
        assertTrue(result.manualOverride)
        assertEquals("user", result.recognitionSource)

        val aiMerged = engine.mergeAiHint(result, AiClassificationHint(PrimaryCategory.VIDEO, null, 0.99, "wrong guess"), confirmedByUser = true, sensitiveFlag = false)
        assertEquals(PrimaryCategory.DOCUMENT, aiMerged.primaryCategory)

        // AI 即便被确认也不能解锁模组保护
        val modResult = engine.classifyLocal(inputFor("a.pak", ByteArray(32)), emptyList())
        assertTrue(modResult.protectedFlag)
        val aiTryUnlock = engine.mergeAiHint(modResult, AiClassificationHint(PrimaryCategory.OTHER, null, 0.99, "unlock"), confirmedByUser = true, sensitiveFlag = false)
        assertTrue(aiTryUnlock.protectedFlag)
        val unconfirmed = engine.mergeAiHint(modResult, AiClassificationHint(PrimaryCategory.ARCHIVE, null, 0.99, "x"), confirmedByUser = false, sensitiveFlag = false)
        assertEquals(modResult, unconfirmed)
    }

    @Test
    fun `unfinished download fragments are filtered by stability gate`() {
        val gate = StabilityGate()
        val suffixes = listOf(".crdownload", ".part", ".tmp", ".!bt", ".!qb", ".aria2", ".xltd")
        for (s in suffixes) {
            val name = "movie.mp4$s"
            val entry = DiscoveredEntry(
                location = FileLocation("/storage/emulated/0/Download/$name", "primary", ChannelType.L1),
                displayName = name, extension = s.drop(1), sizeBytes = 1024, mtimeMs = 1_000L, inode = null,
                sourceId = "src1", sourceTag = "DOWNLOAD"
            )
            val (decision, obs) = gate.evaluate(entry, previous = null, monotonicElapsedMs = 0L, wallNowMs = 10_000L)
            assertTrue(decision is StabilityDecision.IgnoreFragment, "Fragment $s should be ignored, got $decision")
            assertEquals(null, obs)
        }
    }
}
