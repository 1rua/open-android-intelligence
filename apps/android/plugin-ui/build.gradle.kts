plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.openandroidintelligence.plugin.ui"
    buildFeatures {
        compose = true
    }
    testOptions.unitTests.apply {
        isIncludeAndroidResources = true
        val recordScreenshots = providers.gradleProperty("oai.recordScreenshots").map(String::toBooleanStrict).orElse(false)
        all {
            // 与 conversation-ui 相同的 Robolectric 缓存位置，离线环境下复用已下载的 android-all。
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

dependencies {
    implementation(project(":design-system"))

    implementation(platform(libs.compose.bom))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")

    testImplementation("junit:junit:4.13.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.81.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}
