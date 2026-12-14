plugins {
    id("com.android.library")
}

android { namespace = "com.openandroidintelligence.core.model" }

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
