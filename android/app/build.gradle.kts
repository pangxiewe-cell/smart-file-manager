plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.ksp)
    alias(libs.plugins.hilt.android)
}

val releaseStorePath: String? = System.getenv("INSITU_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }

android {
    namespace = "me.insitu.files"
    compileSdk = 35

    signingConfigs {
        if (releaseStorePath != null) {
            create("releaseEnv") {
                storeFile = file(releaseStorePath)
                storePassword = System.getenv("INSITU_KEYSTORE_PASSWORD").orEmpty()
                keyAlias = System.getenv("INSITU_KEY_ALIAS").orEmpty()
                keyPassword = System.getenv("INSITU_KEY_PASSWORD").orEmpty()
            }
        }
    }

    defaultConfig {
        applicationId = "me.insitu.files"
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.0-beta1"

        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStorePath != null) {
                signingConfig = signingConfigs.getByName("releaseEnv")
            }
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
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
}

dependencies {
    implementation(project(":feature-classify"))
    implementation(project(":feature-chat"))
    implementation(project(":feature-clean"))
    implementation(project(":feature-govern"))
    implementation(project(":core-ui"))
    implementation(project(":core-domain"))
    implementation(project(":core-data"))
    implementation(project(":core-parser"))
    implementation(project(":core-storage"))
    implementation(project(":core-ai"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
}
