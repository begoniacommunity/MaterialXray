plugins {
    id("materialxray.android.library")
    id("materialxray.android.compose")
    kotlin("plugin.serialization")
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:ui"))
}
