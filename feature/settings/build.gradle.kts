plugins {
    id("materialxray.android.feature")
}

android {
    namespace = "com.material.xray.feature.settings"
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
    // AppCompatDelegate's per-app locale APIs.
    implementation(libs.appcompat)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.core)
}
