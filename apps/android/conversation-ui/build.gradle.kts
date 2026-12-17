plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.openandroidintelligence.conversation.ui"
    buildFeatures {
        compose = true
    }
    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    testOptions.unitTests.apply {
        isIncludeAndroidResources = true
        val recordScreenshots = providers.gradleProperty("oai.recordScreenshots").map(String::toBooleanStrict).orElse(false)
        all {
            val testHome = rootProject.layout.projectDirectory.dir(".gradle/robolectric-home").asFile
            it.systemProperty("user.home", testHome.absolutePath)
            it.doFirst { testHome.mkdirs() }
            // 普通测试只比对截图。录制会写回测试资源，因此每次显式录制都重新执行。
            it.systemProperty("roborazzi.test.record", recordScreenshots.get())
            it.systemProperty("roborazzi.test.verify", !recordScreenshots.get())
            it.outputs.upToDateWhen { !recordScreenshots.get() }
            it.outputs.doNotCacheIf("录制会写回截图基准") { recordScreenshots.get() }
        }
    }
}

dependencies {
    implementation(project(":design-system"))
    implementation(project(":ui-resources"))
    implementation(project(":conversation-domain"))
    implementation(project(":gateway-client"))
    // 圈选层的截图来自能力端口（ScreenCaptureSource），UI 只依赖接口，
    // MediaProjection 实现与装配留在 capability-ports/宿主侧。
    implementation(project(":capability-ports"))
    implementation(platform(libs.compose.bom))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation(libs.activity.compose)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")

    testImplementation(project(":conversation-data"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.2.10")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}
