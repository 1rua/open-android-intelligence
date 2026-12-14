plugins {
    id("com.android.library")
}

android { namespace = "com.openandroidintelligence.control" }

dependencies {
    implementation(project(":core-model"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
