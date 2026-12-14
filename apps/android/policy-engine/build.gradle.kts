plugins {
    id("com.android.library")
}

android { namespace = "com.openandroidintelligence.policy" }
dependencies {
    implementation(project(":core-model"))
    testImplementation("junit:junit:4.13.2")
}
