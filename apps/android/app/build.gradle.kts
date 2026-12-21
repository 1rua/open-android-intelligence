import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

tasks.withType<Test>().configureEach {
    // App tests emulate distinct installations but host registries and Compose idling resources
    // are process globals. A prior class must not leak callbacks or Android state into the next.
    // Keep compiled outputs/caches; isolate only the test JVM, without disabling idle checks.
    forkEvery = 1
    // 每个测试类一个 JVM 意味着 Robolectric 启动开销占主导。并发 fork 在不共享进程
    // 状态的前提下把这些启动开销重叠起来；上界由 CI 实际核数与内存决定。
    maxParallelForks = (providers.gradleProperty("oai.testParallelForks").orNull?.toIntOrNull() ?: 1)
        .coerceAtLeast(1)
    maxHeapSize = providers.gradleProperty("oai.testMaxHeap").orNull ?: "1g"
    when (providers.gradleProperty("oai.testJit").orElse("default").get()) {
        "default" -> Unit
        // 仅实验切换编译层级；保持测试断言、超时、线程与进程隔离不变。
        "startup" -> jvmArgs("-XX:TieredStopAtLevel=1")
        else -> error("无效的测试 JIT 策略")
    }
    when (providers.gradleProperty("oai.testGc").orElse("default").get()) {
        "default" -> Unit
        "serial" -> jvmArgs("-XX:+UseSerialGC")
        else -> error("无效的测试垃圾回收策略")
    }
    // 仅显式清单中的测试允许经 JUnit Suite 复用进程；其余测试仍逐类启动 JVM。
    // 默认关闭，完成同源码、重复、乱序、并行验收后由 CI 明确启用。
    val reuseClasses = providers.gradleProperty("oai.testReuseClasses").orElse("").get()
        .split(',').filter(String::isNotBlank)
    val reuseAllowlist = rootProject.file("ci/app-jvm-reuse.txt")
    val allowedClasses = if (reuseAllowlist.isFile) reuseAllowlist.readLines()
        .map { it.substringBefore('#').trim() }.filter(String::isNotBlank).toSet() else emptySet()
    check(reuseClasses.all { it in allowedClasses }) { "JVM 复用请求包含未审计的测试类" }
    inputs.file(reuseAllowlist).optional().withPropertyName("jvmReuseAllowlist")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("oai.testReuseClasses", reuseClasses.joinToString(","))
    systemProperty("oai.testReuseAllowlist", allowedClasses.sorted().joinToString("\n"))
    systemProperty("oai.testReuseSeed", providers.gradleProperty("oai.testReuseSeed").orElse("0").get())
    if (reuseClasses.isEmpty()) {
        exclude("**/ci/ReusableAppTestGroup*.class")
    } else {
        // 只排除被 Suite 接管的类文件。真实类名仍保留在 --tests 过滤器中，
        // JUnit 子树及 JUnit XML 因而保留原始类/方法身份。
        reuseClasses.forEach { exclude("${it.replace('.', '/')}.class") }
    }

    val performanceEnabled = providers.gradleProperty("oai.testPerformance").orElse("false").get().toBooleanStrict()
    if (performanceEnabled) {
        // 性能验收需要真实执行；仅禁用测试结果复用，编译和依赖缓存照常使用。
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("性能验收必须实际执行测试") { true }
        val performancePath = layout.buildDirectory.dir("reports/app-performance").get().asFile.absolutePath
        systemProperty("oai.testPerformanceDir", performancePath)
        jvmArgs("-Xlog:gc:file=$performancePath/gc-%p.log:time,uptime")
        doFirst { File(performancePath).mkdirs() }
    }
    // 源码守卫也读取其他 UI 模块。跨模块新增违规必须使测试缓存失效。
    val uiModules = listOf("app", "conversation-ui", "assistant-holder", "design-system")
    val uiSetFile = rootProject.layout.projectDirectory.file("ci/ui-source-sets.txt")
    val uiSets = providers.fileContents(uiSetFile).asText.get().lines().filter(String::isNotBlank)
    inputs.file(uiSetFile).withPathSensitivity(PathSensitivity.RELATIVE)
    val uiSources = uiModules.map { module ->
        rootProject.fileTree("$module/src") {
            include(uiSets.map { "$it/**/*.kt" })
        }
    }
    inputs.files(uiSources).withPropertyName("uiSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("ci/material-token-baseline.txt")).withPropertyName("materialTokenBaseline")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// 固定调试签名（app/keystore/debug.keystore，见同目录 README.md）在根工程
// build.gradle.kts 里对所有 APK 模块统一配置，此处无需重复声明。

val appBaseVersion = Properties().apply {
    file("version.properties").inputStream().use(::load)
}
val appRepositoryRoot = rootProject.projectDir.resolve("../..")
fun appGitValue(vararg arguments: String): String? = runCatching {
    providers.exec {
        workingDir(appRepositoryRoot)
        commandLine("git", *arguments)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().takeIf { it.isNotEmpty() }
}.getOrNull()

val appCommit = providers.environmentVariable("OAI_GIT_COMMIT").orNull
    ?: appGitValue("rev-parse", "HEAD").orEmpty()
val appCommitCount = if (appGitValue("rev-parse", "--is-shallow-repository") == "false") {
    appGitValue("rev-list", "--count", "HEAD")?.toIntOrNull()
} else null
val appReleaseChannel = providers.environmentVariable("OAI_UPDATE_CHANNEL").orElse("development").get()
// 每次源码提交预留十个渠道阶段：开发为 0、编号测试版为 1、正式版为 2。
val appVersionCodeChannelScale = 10
val appVersionCode = providers.environmentVariable("OAI_VERSION_CODE").orNull?.let {
    checkNotNull(it.toIntOrNull()) { "App versionCode 必须是有效整数" }
}
    ?: appCommitCount?.let { Math.multiplyExact(it, appVersionCodeChannelScale) }
    ?: appBaseVersion.getProperty("versionCode").toInt()
val appVersionName = providers.environmentVariable("OAI_VERSION_NAME").orNull
    ?: if (appCommitCount != null && appCommit.isNotEmpty()) {
        "${appBaseVersion.getProperty("versionName")}-dev.$appCommitCount+${appCommit.take(12)}"
    } else appBaseVersion.getProperty("versionName")

check(appReleaseChannel in setOf("development", "preview", "stable")) { "未知的 App 更新渠道" }
check(appVersionCode in 1..2_100_000_000) { "App versionCode 超出 Android 发行范围" }
check(appVersionName.matches(Regex("[0-9A-Za-z.+-]+"))) { "App versionName 格式无效" }
check(appCommit.isEmpty() || appCommit.matches(Regex("[0-9a-f]{40}"))) { "App 提交信息必须是完整的 Git SHA" }

// Release signing inputs. The `doFirst` guard below must not reference any
// script-level value: closing over one captures the Kotlin script instance,
// which the configuration cache refuses to serialize. `Provid`ers are read
// fresh inside the action instead, so nothing script-owned is captured.
val releaseStoreFile = providers.environmentVariable("OAI_RELEASE_KEYSTORE").orNull?.let(::file)
val releaseStorePassword = providers.environmentVariable("OAI_RELEASE_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("OAI_RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("OAI_RELEASE_KEY_PASSWORD").orNull

// Read at configuration time into a plain data holder that the task action
// copies; the action itself only touches this local snapshot.
data class ReleaseSigningSnapshot(
    val keystorePath: String?,
    val storePassword: String?,
    val keyAlias: String?,
    val keyPassword: String?,
)
val releaseSigningSnapshot = ReleaseSigningSnapshot(
    keystorePath = releaseStoreFile?.absolutePath,
    storePassword = releaseStorePassword,
    keyAlias = releaseKeyAlias,
    keyPassword = releaseKeyPassword,
)

// 仅分发流水线显式开启，日常调试、仪表测试和模拟器仍使用标准包。
val distributionApk = providers.gradleProperty("oai.distributionApk").map(String::toBooleanStrict).orElse(false).get()
// 更新检查与打包共用发行架构，本机构建即使支持模拟器也按发行包判断兼容性。
val distributionAbi = "arm64-v8a"

android {
    namespace = "com.openandroidintelligence.mobile"
    defaultConfig {
        applicationId = "com.openandroidintelligence.mobile"
        versionName = appVersionName
        versionCode = appVersionCode
        buildConfigField("String", "DISTRIBUTION_ABI", "\"$distributionAbi\"")
        buildConfigField("String", "UPDATE_CHANNEL", "\"$appReleaseChannel\"")
        buildConfigField("String", "GIT_COMMIT", "\"$appCommit\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            if (distributionApk) ndk.abiFilters += distributionAbi
            buildConfigField("boolean", "ALLOW_PHONE_CONTROL", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ALLOW_PHONE_CONTROL", "false")
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    androidResources {
        generateLocaleConfig = true
        // AAPT2 -c 参数要求资源限定符必须带区域前缀 'r' (即 zh-rCN)，而非纯短横线 zh-CN；同时保留英文资源
        localeFilters += listOf("zh-rCN", "en")
    }
    signingConfigs {
        create("release") {
            storeFile = releaseStoreFile
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
        // 当 CI 或本地提供了外部统一发行密钥时，将 debug 签名也指向该密钥，
        // 使得测试版与正式版产物拥有完全一致的签名证书，升级覆盖安装时无需卸载。
        if (releaseStoreFile != null && releaseStoreFile.isFile) {
            getByName("debug").apply {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        // 只启用代码和资源缩减，不改变调试标志、源码集、日志或签名身份。
        if (distributionApk) configureEach { optimization { enable = true } }
        getByName("release") {
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    testOptions.unitTests.apply {
        isIncludeAndroidResources = true
        val recordScreenshots = providers.gradleProperty("oai.recordScreenshots").map(String::toBooleanStrict).orElse(false)
        all {
            // 互通用例直接启动手机脚本，脚本和固定官方源码有变化时须重新验证。
            val scripts = rootProject.fileTree("../../integrations/skills/oai-phone-control/scripts") {
                include("*.mjs")
            }
            val host = rootProject.file("../../tools/remote-interop/phone-loopback.mjs")
            val loader = rootProject.file("../../tools/remote/shared-vm-loader.mjs")
            it.inputs.files(scripts, host, loader).withPropertyName("phoneInterop").withPathSensitivity(PathSensitivity.RELATIVE)
            listOf("tools/remote-interop", "tools/remote-server").forEach { source ->
                it.inputs.files(rootProject.fileTree("../../$source") { exclude("node_modules/**", "dist/**") })
                    .withPathSensitivity(PathSensitivity.RELATIVE)
            }
            it.inputs.property("phoneHostAvailable", host.isFile)
            // Resolve to a plain String: closing over a Project-derived File
            // captured the script/Project object and made the configuration
            // cache unstorable.
            val testHomePath = rootProject.layout.projectDirectory
                .dir(".gradle/robolectric-home").asFile.absolutePath
            it.systemProperty("user.home", testHomePath)
            // 常规测试只验证已入库的截图，显式录制时每次执行并禁止缓存写入。
            it.systemProperty("roborazzi.test.record", recordScreenshots.get())
            it.systemProperty("roborazzi.test.verify", !recordScreenshots.get())
            it.outputs.upToDateWhen { !recordScreenshots.get() }
            it.outputs.doNotCacheIf("录制会写回截图基准") { recordScreenshots.get() }
            // Robolectric downloads its android-all runtime into `user.home`.
            // The directory must exist, or every test fails in
            // MavenDependencyResolver with FileNotFoundException. Only the plain
            // String is captured here, so this stays configuration-cache safe.
            it.doFirst { File(testHomePath).mkdirs() }
        }
    }
    if (providers.gradleProperty("oai.testPerformance").orElse("false").get().toBooleanStrict()) {
        // 性能实验才注册公开的 Robolectric 统计插件，普通门禁不额外开启其统计器。
        sourceSets.getByName("test").resources.directories.add("src/testPerformance/resources")
    }
}

androidComponents {
    // 构建类型与 Play 共用，恢复其默认配置，避免分发参数改变 Play 包。
    if (distributionApk) {
        beforeVariants(selector().withFlavor("distribution" to "play")) { variant ->
            variant.isMinifyEnabled = false
            variant.shrinkResources = false
        }
    }
    onVariants(selector().withFlavor("distribution" to "full")) { variant ->
        if (distributionApk) {
            variant.packaging.dex.useLegacyPackaging.set(true)
            variant.packaging.jniLibs.useLegacyPackaging.set(true)
        }
    }
}

// Fail before producing any release APK/AAB, including direct Gradle builds.
//
// Why a standalone task instead of a `doFirst` guard on the packaging tasks:
// any lambda declared in this Kotlin script closes over the script instance, and
// the configuration cache refuses to serialize that. That made
// `:app:assembleFullRelease` fail to store its cache entry, which broke stable
// release builds once the cache was enabled globally. A plain task with declared
// inputs has no script reference and can be cached normally.
abstract class VerifyReleaseSigning : DefaultTask() {
    @get:Input
    @get:Optional
    abstract val keystorePath: Property<String>

    @get:Input
    @get:Optional
    abstract val storePassword: Property<String>

    @get:Input
    @get:Optional
    abstract val keyAlias: Property<String>

    @get:Input
    @get:Optional
    abstract val keyPassword: Property<String>

    @TaskAction
    fun verify() {
        val keystoreFile = keystorePath.orNull?.let { File(it) }
        check(keystoreFile?.isFile == true && storePassword.orNull?.isNotBlank() == true &&
            keyAlias.orNull?.isNotBlank() == true && keyPassword.orNull?.isNotBlank() == true) {
            "Release signing requires the four OAI_RELEASE_* environment variables; see apps/android/README.md"
        }
        val keystore = KeyStore.getInstance(KeyStore.getDefaultType())
        keystoreFile!!.inputStream().use { keystore.load(it, storePassword.get().toCharArray()) }
        val certificate = checkNotNull(keystore.getCertificate(keyAlias.get())) {
            "Release signing certificate missing"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { "%02X".format(it) }
        check(digest != "37D9445FAB11D827B032B84B0739ACB2C33AA8ACE1F319ED20A4CC612624CE33") {
            "The public debug identity must never sign a release build"
        }
    }
}

val verifyReleaseSigning = tasks.register<VerifyReleaseSigning>("verifyReleaseSigning") {
    group = "verification"
    description = "Reject release packaging without a usable, non-debug signing identity."
    keystorePath.set(releaseSigningSnapshot.keystorePath)
    storePassword.set(releaseSigningSnapshot.storePassword)
    keyAlias.set(releaseSigningSnapshot.keyAlias)
    keyPassword.set(releaseSigningSnapshot.keyPassword)
}

tasks.matching { it.name.matches(Regex("(package|bundle).*Release|sign.*ReleaseBundle")) }.configureEach {
    dependsOn(verifyReleaseSigning)
}

dependencies {
    implementation(project(":design-system"))
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation(project(":ui-resources"))
    implementation(project(":core-model"))
    implementation(project(":assistant-holder"))
    implementation(project(":gateway-client"))
    implementation(project(":encrypted-store"))
    implementation(project(":conversation-domain"))
    implementation(project(":conversation-data"))
    implementation(project(":conversation-ui"))

    implementation(platform(libs.compose.bom))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation(libs.activity.compose)
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // Process-wide visibility: the app has to act on coming back to the
    // foreground, not on one Activity's lifecycle.
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // 应用更新使用独立客户端；Call.cancel 可立即中止正在读取的响应。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.10")
    // API 36 tests require JDK 21; application bytecode remains Java 17.
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
    // Compose 界面语义测试：禁用态条目的点击门控只在组件层保证，
    // 需要在界面层用语义树验证「点了没反应」。
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4-accessibility")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
