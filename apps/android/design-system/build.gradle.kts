plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.openandroidintelligence.design"
    buildFeatures { compose = true }
    testOptions.unitTests.apply {
        isIncludeAndroidResources = true
        all {
            val home = rootProject.layout.projectDirectory.dir(".gradle/robolectric-home").asFile
            it.systemProperty("user.home", home.absolutePath)
            it.doFirst { home.mkdirs() }
        }
    }
}

dependencies {
    implementation(project(":ui-resources"))
    api(platform(libs.compose.bom))
    api("androidx.compose.material3:material3")
    api("androidx.compose.material3.adaptive:adaptive")
    api("androidx.compose.material3.adaptive:adaptive-layout")
    implementation("androidx.compose.animation:animation")
    implementation("com.google.android.material:material:1.14.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.robolectric:robolectric:4.16")
}
