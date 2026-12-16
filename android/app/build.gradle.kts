import org.gradle.api.tasks.Exec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val repoRoot: File = rootProject.projectDir.parentFile
val generatedJniLibs = layout.buildDirectory.dir("generated/jniLibs")
val generatedUniffi = layout.buildDirectory.dir("generated/uniffi/kotlin")

android {
    namespace = "app.potato.camera"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "app.potato.camera"
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "1.0.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true }

    androidResources {
        noCompress += "tflite"
    }

    sourceSets["main"].java.srcDir(generatedUniffi)
    sourceSets["main"].jniLibs.srcDir(generatedJniLibs)
}

// Builds the Rust film engine for Android and generates Kotlin bindings (UniFFI).
val buildRust by tasks.registering(Exec::class) {
    group = "potato"
    description = "Build potato-core (Rust) and generate Kotlin bindings"
    workingDir = repoRoot
    commandLine(
        "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
        "-File", File(repoRoot, "scripts/build-rust.ps1").absolutePath
    )
    inputs.dir(File(repoRoot, "core/potato-core/src"))
    inputs.dir(File(repoRoot, "films"))
    inputs.file(File(repoRoot, "core/potato-core/Cargo.toml"))
    inputs.file(File(repoRoot, "core/potato-core/uniffi.toml"))
    outputs.dir(generatedJniLibs)
    outputs.dir(generatedUniffi)
}
val fetchModels by tasks.registering(Exec::class) {
    group = "potato"
    description = "Download offline MiDaS v2.1 Small LiteRT depth model if missing"
    workingDir = repoRoot
    val modelFile = File(repoRoot, "android/app/src/main/assets/models/midas_small_256_fp16.tflite")
    onlyIf { !modelFile.exists() || modelFile.length() < 30_000_000L }
    commandLine(
        "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
        "-File", File(repoRoot, "scripts/fetch-models.ps1").absolutePath
    )
}
tasks.named("preBuild") { dependsOn(buildRust, fetchModels) }
// Ensure KSP sees UniFFI-generated Kotlin sources before symbol processing runs.
tasks.matching { it.name.startsWith("ksp") }.configureEach { dependsOn(buildRust) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.datastore:datastore-preferences:1.1.7")

    // Room database for non-destructive photo negatives & edit recipes
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // UniFFI-generated bindings use JNA to call into libpotato_core.so
    implementation("net.java.dev.jna:jna:5.15.0@aar")

    // On-device LiteRT runtime (CPU + GPU CompiledModel, Kotlin 2.1 metadata) for MiDaS depth estimation
    implementation("com.google.ai.edge.litert:litert:2.0.3")

    testImplementation("junit:junit:4.13.2")
}
