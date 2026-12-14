plugins {
    id("com.android.library")
}

android {
    namespace = "com.openandroidintelligence.screen"
    testOptions.unitTests.apply {
        isIncludeAndroidResources = true
        all {
            val testHome = rootProject.layout.projectDirectory.dir(".gradle/robolectric-home").asFile
            it.systemProperty("user.home", testHome.absolutePath)
            it.doFirst { testHome.mkdirs() }
        }
    }
}

dependencies {
    api(project(":control-ports"))
    // 原生浮窗与设计系统共用 Material Components，无需接入 Compose 运行时。
    implementation("com.google.android.material:material:1.14.0")
    // 无障碍按需截图的系统壳实现 capability-ports 里的 AccessibilityScreenshotRuntime。
    // 依赖方向是 screen-control → capability-ports，反向不存在，因此不会形成循环。
    implementation(project(":capability-ports"))
    implementation(project(":gateway-client"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation(project(":platform-kernel"))
}
