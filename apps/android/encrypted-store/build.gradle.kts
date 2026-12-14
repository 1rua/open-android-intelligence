plugins {
    id("com.android.library")
}

android { namespace = "com.openandroidintelligence.encrypted.store" }
dependencies {
    implementation(project(":core-model"))
    implementation(project(":control-ports"))
    implementation(project(":conversation-domain"))
    testImplementation("junit:junit:4.13.2")
}
