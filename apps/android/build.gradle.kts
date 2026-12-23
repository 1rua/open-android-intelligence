plugins {
    base
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}

// Keep the userspace/no-VPN surface gate attached to the root check task so
// every APK/library build evaluates the same forbidden-surface policy.
apply(from = "$rootDir/gradle/mvp-forbidden-surfaces.gradle.kts")
apply(from = "$rootDir/gradle/i18n-quality-gates.gradle.kts")

// 固定调试签名，统一作用于本工程下所有 APK 模块（app、assistant-holder）。
// 密钥仓库内自带：app/keystore/debug.keystore（alias androiddebugkey / 口令 android，
// 详见 app/keystore/README.md）。若不显式指定，AGP 会让每个调试包使用本机随机生成的
// ~/.android/debug.keystore，于是同一次提交在不同机器、以及每次 CI runner 上打出的
// APK 签名都不同，覆盖安装会报 INSTALL_FAILED_UPDATE_INCOMPATIBLE，必须先卸载。
// 该密钥仅用于调试，禁止用于正式发布。
val debugKeystoreFile = rootProject.layout.projectDirectory.file("app/keystore/debug.keystore")
check(debugKeystoreFile.asFile.isFile) {
    "缺少固定调试密钥：${debugKeystoreFile.asFile}（生成方式见 apps/android/app/keystore/README.md）"
}
val debugKeystoreAlias = "androiddebugkey"
val debugKeystorePassword = "android"

// Full/Play 主 APK 的完整运行依赖闭包支持 Android 12；未进入该 APK 的独立或历史模块保留 API 34 基线。
val appAndroid12RuntimeLibraries = setOf(
    ":assistant-holder",
    ":conversation-data",
    ":conversation-domain",
    ":conversation-ui",
    ":design-system",
    ":core-model",
    ":encrypted-store",
    ":gateway-client",
    ":ui-resources",
)

allprojects {
    group = "com.openandroidintelligence"
    version = "0.1.0-mvp"
}

// 只累计本次 Gradle 真正执行的测试。复用缓存时沿用 Gradle 自己的任务状态。
class TestRunSummary(private val taskPath: String) : TestListener {
    override fun beforeSuite(suite: TestDescriptor) = Unit
    override fun beforeTest(testDescriptor: TestDescriptor) = Unit
    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit

    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        if (suite.parent == null) {
            println(
                "$taskPath 本次执行 ${result.testCount} 项，成功 ${result.successfulTestCount} 项，" +
                    "失败 ${result.failedTestCount} 项，跳过 ${result.skippedTestCount} 项",
            )
        }
    }
}

subprojects {
    tasks.withType<Test>().configureEach {
        addTestListener(TestRunSummary(path))
        // Robolectric 自行解析运行时，所有 CI 测试进程在缓存缺失时共用工程的 Central 镜像。
        if (providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true)) {
            systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
        }
    }
    plugins.withId("com.android.application") {
        extensions.configure<com.android.build.api.dsl.ApplicationExtension> {
            // Native Android 16 Live Updates are guarded at runtime; targeting
            // Android 15 keeps the existing app behaviour on older devices.
            compileSdk {
                version = release(37) { minorApiLevel = 1 }
            }
            defaultConfig {
                minSdk = 31
                targetSdk = 35
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
            // 覆盖 AGP 预置的 debug 签名配置，统一指向仓库内固定密钥
            // （真正闭合"回落到机器本地随机密钥"的是下面四项赋值）。
            signingConfigs {
                getByName("debug").apply {
                    storeFile = debugKeystoreFile.asFile
                    storePassword = debugKeystorePassword
                    keyAlias = debugKeystoreAlias
                    keyPassword = debugKeystorePassword
                    // v2/v3 是现代设备实际校验的方案；保留 v1(JAR) 签名是为了让只有 JDK 的环境
                    // （apps/android/tools/verify-debug-signing.sh 的 keytool 路径）也能读出签名者证书。
                    enableV1Signing = true
                    enableV2Signing = true
                    enableV3Signing = true
                }
            }
            buildTypes {
                getByName("debug").apply {
                    signingConfig = signingConfigs.getByName("debug")
                }
            }
        }
    }
    plugins.withId("com.android.library") {
        extensions.configure<com.android.build.api.dsl.LibraryExtension> {
            compileSdk {
                version = release(37) { minorApiLevel = 1 }
            }
            defaultConfig {
                minSdk = if (project.path in appAndroid12RuntimeLibraries) 31 else 34
                // Without this a library test APK silently runs under the legacy
                // `android.test.InstrumentationTestRunner`, which ignores JUnit4
                // @Test methods: the build reports SUCCESSFUL while executing
                // zero tests.
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
        }
    }
}

// 每个 Compose 模块都加载 Slack 检查。单独的 UI 门禁只选择本轮要求的规则，普通 lint 保留全部检查。
subprojects {
    plugins.withId("org.jetbrains.kotlin.plugin.compose") {
        dependencies.add("lintChecks", "com.slack.lint.compose:compose-lint-checks:1.6.1")
        if (providers.gradleProperty("oai.composeChecks").orNull == "true") {
            val android = extensions.getByType<com.android.build.api.dsl.CommonExtension>()
            android.lint.apply {
                checkOnly += setOf("ComposeModifierComposed", "ComposeM2Api")
                error += checkOnly
            }
        }
    }
}
