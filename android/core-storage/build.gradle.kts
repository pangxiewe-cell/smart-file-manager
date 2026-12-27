plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "me.insitu.files.core.storage"
    compileSdk = 35

    defaultConfig {
        minSdk = 30
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

dependencies {
    implementation(project(":core-domain"))
    implementation(project(":core-parser"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.zip4j)

    testImplementation(project(":core-data"))
    testImplementation(libs.junit.jupiter)
    // 仅 JVM 单测使用：在桌面 JVM 上提供真实 FTS5 引擎（生产端仍使用 Room + BundledSQLiteDriver）。
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")
    testRuntimeOnly(libs.junit.platform.launcher)
}
