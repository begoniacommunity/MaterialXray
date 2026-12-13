plugins {
    id("materialxray.jvm.library")
    id("com.google.devtools.ksp")
}

// Room exports one JSON schema per database version. They are committed so that
// DatabaseMigrationChainTest can replay the migration chain and compare the result against the
// schema Room generates from the entities.
val roomSchemaDirectory = layout.projectDirectory.dir("schemas")

ksp {
    arg("room.schemaLocation", roomSchemaDirectory.asFile.path)
}

// Room's KSP-generated *_Impl.kt files trigger redundant visibility and var-could-be-val extra warnings.
kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-Xwarning-level=REDUNDANT_VISIBILITY_MODIFIER:disabled",
            "-Xwarning-level=CAN_BE_VAL:disabled",
        )
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("room.schemaLocation", roomSchemaDirectory.asFile.path)
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:common"))

    // AppDatabase extends RoomDatabase, the DAOs return Flows and the migrations and callbacks
    // receive driver connections, so all three are part of the API.
    api(libs.room.runtime)
    api(libs.sqlite)
    api(libs.coroutines.core)
    ksp(libs.room.compiler)

    testImplementation(libs.sqlite.bundled)
}
