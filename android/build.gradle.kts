plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.ksp) apply false
    alias(libs.plugins.hilt.android) apply false
}

val forbiddenPermissionTokens = setOf(
    "android.permission.READ_SMS",
    "android.permission.READ_CONTACTS",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.RECORD_AUDIO",
    "android.permission.CAMERA",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.USE_EXACT_ALARM",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.READ_MEDIA_IMAGES",
    "android.permission.READ_MEDIA_VIDEO",
    "android.permission.READ_MEDIA_AUDIO",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.READ_EXTERNAL_STORAGE"
)

val forbiddenArtifactTokens = listOf(
    "firebase-analytics", "firebase-crashlytics", "firebase-messaging",
    "play-services-ads", "play-services-analytics", "play-services-measurement",
    "sentry", "bugly", "umeng", "jpush", "bytedance.applog", "poi-"
)

val verifyArchitectureRedlines = tasks.register("verifyArchitectureRedlines") {
    group = "verification"
    description = "Verify permission whitelist and zero telemetry SDKs."

    doLast {
        allprojects.forEach { p ->
            p.configurations.forEach { cfg ->
                val isResolvable = try { cfg.isCanBeResolved } catch (_: Exception) { false }
                if (isResolvable && cfg.name in setOf("debugRuntimeClasspath", "releaseRuntimeClasspath", "runtimeClasspath")) {
                    val resolved = runCatching { cfg.incoming.artifactView { lenient(true) }.artifacts.artifactFiles.files }.getOrDefault(emptySet())
                    resolved.forEach { f ->
                        val fname = f.name.lowercase()
                        forbiddenArtifactTokens.forEach { bad ->
                            if (fname.contains(bad)) throw GradleException("Forbidden SDK $bad in ${p.path}: ${f.name}")
                        }
                    }
                }
            }
        }

        val sourceManifest = file("app/src/main/AndroidManifest.xml")
        if (sourceManifest.exists()) {
            val text = sourceManifest.readText(Charsets.UTF_8)
            val regex = Regex("""<uses-permission[^>]*android:name="([^"]+)"""")
            val declared = regex.findAll(text).map { it.groupValues[1] }.toSet()
            val forbidden = declared.intersect(forbiddenPermissionTokens)
            if (forbidden.isNotEmpty()) throw GradleException("Forbidden permissions declared: $forbidden")
            if ("android.permission.INTERNET" !in declared) throw GradleException("INTERNET must remain declared for user BYOK")
            if (text.contains("android:allowBackup=\"true\"")) throw GradleException("allowBackup must be false")
            if (text.contains("requestLegacyExternalStorage")) throw GradleException("requestLegacyExternalStorage must not appear")
            val allowed = file("app/src/test/resources/allowed-permissions.txt")
            if (allowed.exists()) {
                val snapshot = allowed.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet() -
                    "android.permission.RECEIVE_BOOT_COMPLETED"
                val unexpected = declared - snapshot
                if (unexpected.isNotEmpty()) throw GradleException("Unexpected source manifest permissions: $unexpected")
            }
        }
    }
}

tasks.matching { it.name == "check" }.configureEach {
    dependsOn(verifyArchitectureRedlines)
}
if (tasks.findByName("check") == null) {
    tasks.register("check") {
        dependsOn(verifyArchitectureRedlines)
    }
}
