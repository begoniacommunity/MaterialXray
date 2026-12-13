plugins {
    id("materialxray.android.feature")
}

android {
    namespace = "com.material.xray.feature.routing"
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:xray"))
    implementation(project(":core:network"))
    implementation(project(":core:android"))
    implementation(project(":core:database"))
    implementation(project(":core:data"))
    implementation(project(":core:runtime"))

    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
}
