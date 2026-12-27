package me.insitu.files.arch

import com.lemonappdev.konsist.api.Konsist
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * G1 static architecture red lines (docs/03 section 1.4 / TASK-05A):
 * 1. :core-domain has zero android.* / androidx.* / okhttp3.* imports.
 * 2. Only :core-ai may reference okhttp3 / HttpURLConnection / URLConnection.
 * 3. Destructive file write/delete APIs only in :core-storage whitelisted classes.
 */
class ArchitectureRulesTest {

    private val androidDir: File by lazy { locateAndroidDir() }

    private fun locateAndroidDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val settings = File(dir, "settings.gradle.kts")
            if (settings.isFile && File(dir, "core-domain").isDirectory) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("Cannot locate android/ root containing settings.gradle.kts from ${System.getProperty("user.dir")}")
    }

    private fun moduleMainScope(moduleDirName: String): List<com.lemonappdev.konsist.api.declaration.KoFileDeclaration> {
        val mainDir = File(androidDir, "$moduleDirName/src/main")
        if (!mainDir.isDirectory) return emptyList()
        val relativePath = "$moduleDirName/src/main"
        return Konsist.scopeFromDirectory(relativePath).files
            .filter { file ->
                val p = file.path.replace('\\', '/')
                p.contains("/$moduleDirName/src/main/")
            }
            .toList()
    }

    private fun moduleBuildFile(moduleDirName: String): File = File(androidDir, "$moduleDirName/build.gradle.kts")

    @Test
    fun `core-domain has no android or network framework imports`() {
        val files = moduleMainScope("core-domain")
        assertTrue(files.size > 10, "Expected Konsist to scan core-domain sources, got ${files.size}")
        val violations = mutableListOf<String>()
        for (f in files) {
            for (imp in f.imports) {
                val n = imp.name
                if (n.startsWith("android.") || n.startsWith("androidx.") || n.startsWith("okhttp3.") || n.startsWith("java.sql")) {
                    violations.add("${f.path}: import $n")
                }
            }
            val buildText = moduleBuildFile("core-domain").readText(Charsets.UTF_8).lowercase()
            for (forbidden in listOf("room-", "androidx.room", "datastore", "work-runtime", "okhttp")) {
                if (buildText.contains(forbidden)) violations.add("core-domain/build.gradle.kts contains $forbidden")
            }
        }
        assertTrue(violations.isEmpty(), "core-domain boundary violations:\n" + violations.joinToString("\n"))
    }

    @Test
    fun `only core-ai may reference okhttp3 or URLConnection`() {
        val allowedModules = setOf("core-ai")
        val moduleDirs = androidDir.listFiles { f -> f.isDirectory && File(f, "src/main").isDirectory }
            ?.map { it.name }?.sorted().orEmpty()
        val violations = mutableListOf<String>()
        for (module in moduleDirs) {
            if (module in allowedModules) continue
            val files = moduleMainScope(module)
            for (f in files) {
                for (imp in f.imports) {
                    val n = imp.name
                    if (n.startsWith("okhttp3") || n.endsWith("HttpURLConnection") || n.endsWith("URLConnection")) {
                        violations.add("${f.path}: import $n")
                    }
                }
                val codeLines = f.text.lines()
                    .map { it.trim() }
                    .filter { !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }
                    .joinToString("\n")
                for (token in listOf("HttpURLConnection", "URLConnection", "okhttp3.")) {
                    if (codeLines.contains(token)) violations.add("${f.path}: references $token")
                }
            }
        }
        assertTrue(violations.isEmpty(), "Non-core-ai network stack violations:\n" + violations.joinToString("\n"))
    }

    @Test
    fun `destructive physical file APIs confined to SafeFileExecutor and L0InboxWriter in core-storage`() {
        val destructiveTokens = listOf(
            ".delete(",
            ".deleteRecursively(",
            ".renameTo(",
            "FileOutputStream(",
            "Files.move(",
            "Files.copy(",
            "Files.delete(",
            "executeDirect(",
            "forceDelete("
        )
        val moduleDirs = androidDir.listFiles { f -> f.isDirectory && File(f, "src/main").isDirectory }
            ?.map { it.name }?.sorted().orEmpty()
        val violations = mutableListOf<String>()
        for (module in moduleDirs) {
            if (module == "architecture-test") continue
            val files = moduleMainScope(module)
            for (f in files) {
                val normPath = f.path.replace('\\', '/')
                val isWhitelisted = module == "core-storage" && (
                    "/executor/" in normPath || "/inbox/" in normPath || "/recycle/" in normPath ||
                        "SafeFileExecutor" in normPath || "L0InboxWriter" in normPath
                    )
                if (isWhitelisted) continue
                val codeLines = f.text.lines()
                    .map { it.trim() }
                    .filter { !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }
                    .joinToString("\n")
                for (token in destructiveTokens) {
                    if (codeLines.contains(token)) {
                        violations.add("$normPath calls forbidden token $token")
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), "Physical write/delete boundary violations:\n" + violations.joinToString("\n"))
    }
}
