plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.openandroidintelligence.assistant"
    buildFeatures {
        compose = true
    }
    testOptions.unitTests.apply {
        isIncludeAndroidResources = true
        val recordScreenshots = providers.gradleProperty("oai.recordScreenshots").map(String::toBooleanStrict).orElse(false)
        all {
            val testHome = rootProject.layout.projectDirectory.dir(".gradle/robolectric-home").asFile
            it.systemProperty("user.home", testHome.absolutePath)
            it.doFirst { testHome.mkdirs() }
            // 默认验证，显式录制时不能复用先前结果或把录制任务缓存起来。
            it.systemProperty("roborazzi.test.record", recordScreenshots.get())
            it.systemProperty("roborazzi.test.verify", !recordScreenshots.get())
            it.outputs.upToDateWhen { !recordScreenshots.get() }
            it.outputs.doNotCacheIf("录制会写回截图基准") { recordScreenshots.get() }
        }
    }
}

tasks.withType<Test>().configureEach {
    // Compose 的 idling resource 与 Android 组件注册表都是进程全局状态：同一 JVM 里
    // 先跑过的测试类会把未释放的 idler 留给后面的类，后者在 `waitForIdle` 里永远等不到
    // 静止（表现为 AppNotIdleException 60 秒超时）。App 模块用同样的理由配了 forkEvery=1，
    // 本模块既有 Compose 行为测试、也有真实 Activity/VoiceInteractionSession 生命周期
    // 测试，隔离要求相同。只隔离测试 JVM，不关闭 idling 检查。
    forkEvery = 1
    maxHeapSize = providers.gradleProperty("oai.testMaxHeap").orNull ?: "1g"
}

dependencies {
    implementation(project(":design-system"))
    implementation(project(":core-model"))
    implementation(project(":ui-resources"))
    // 复用同一套设计令牌与助理表面：助理进程只组合 UI，不初始化 Gateway。
    implementation(project(":conversation-ui"))
    // 时间线渲染直接读取领域类型（TimelineEntry / TimelineAttachment / ApprovalChoice）：
    // conversation-ui 对 conversation-domain 是 implementation，不会传递到本模块。
    implementation(project(":conversation-domain"))
    implementation(platform(libs.compose.bom))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime:2.8.7")
    // 附件选择器 Activity 需要自己的 ActivityResultRegistry（会话没有）。
    // conversation-ui 的 activity-compose 是 implementation，不会传递到本模块。
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.savedstate:savedstate:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("junit:junit:4.13.2")
    // 录音状态机用虚拟时间验证计时、防重复提交与会话切换，不依赖真实等待。
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    // 助理界面的 Compose 行为回归（输入栏、录音态、无障碍标签）。
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}
