val isCi = System.getenv("CI").equals("true", ignoreCase = true)

pluginManagement {
    repositories {
        if (!isCi) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central")
            maven("https://maven.aliyun.com/repository/gradle-plugin")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (!isCi) {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "InSitu"

include(":app")
include(":feature-classify")
include(":feature-chat")
include(":feature-clean")
include(":feature-govern")
include(":core-ui")
include(":core-domain")
include(":core-data")
include(":core-parser")
include(":core-storage")
include(":core-ai")
include(":architecture-test")
