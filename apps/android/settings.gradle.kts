import org.gradle.api.initialization.resolve.RepositoriesMode

pluginManagement {
    repositories {
        val ci = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)
        if (!ci) {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/public") }
            maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        }
        google()
        // CI 先查 Google Cloud 托管的 Central 镜像。仅该镜像通信失败时允许继续查原站。
        if (ci) {
            maven {
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
                allowInsecureContinueWhenDisabled.set(true)
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val ci = providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)
        if (!ci) {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/public") }
        }
        google()
        // 与插件解析保持一致，Android SDK 和 lint 依赖优先使用 Google Maven。
        if (ci) {
            maven {
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
                allowInsecureContinueWhenDisabled.set(true)
            }
        }
        mavenCentral()
    }
}

rootProject.name = "open-android-intelligence-android"
include(
    ":app",
    ":assistant-holder",
    ":artifact-ports",
    ":capability-ports",
    ":capability-sync-runtime",
    ":core-model",
    ":control-ports",
    ":screen-control",
    ":gateway-client",
    ":conversation-domain",
    ":conversation-data",
    ":conversation-ui",
    ":design-system",
    ":policy-engine",
    ":notification-control",
    ":notification-host",
    ":notification-collector",
    ":sms-collector",
    ":call-log-collector",
    ":encrypted-store",
    ":platform-kernel",
    ":device-primitives",
    ":plugin-package",
    ":plugin-runtime-wasm",
    ":plugin-ui",
    ":ui-resources",
)
