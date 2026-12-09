plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}


val pilotAssets = providers.gradleProperty("echoPilotAssets").orNull
val pilotModels = providers.gradleProperty("echoPilotModelRuntime").orElse("false").get().toBoolean()
val decemberRelease = providers.gradleProperty("echoDecemberRelease").orElse("false").get().toBoolean()
if (decemberRelease) {
    require(pilotModels && pilotAssets != null) { "A December candidate needs the model runtime and approved assets." }
    listOf("practice-key.der", "practice-pack.json", "language.json", "language.onnx", "sound.json", "sound.onnx")
        .forEach { name -> require(file("$pilotAssets/pilot/$name").isFile) { "Missing December build asset: $name" } }
}

android {
    namespace = "org.ethioware.echo"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
            ndk { abiFilters += "arm64-v8a" }
    }

    defaultConfig {
        applicationId = "org.ethioware.echo"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        val pilotEnvironment = providers.gradleProperty("echoPilotEnvironment").orElse("offline").get()
        val researchOrigin = providers.gradleProperty("echoResearchOrigin").orElse("").get()
        require(pilotEnvironment in setOf("offline", "synthetic", "live"))
        require(!researchOrigin.contains('"') && !researchOrigin.contains('\\'))
        require(if (pilotEnvironment == "live") researchOrigin.startsWith("https://") else researchOrigin.isBlank()) {
            "Only an approved live build may embed a research origin; offline/synthetic teacher builds must remain disconnected."
        }
        buildConfigField("String", "RESEARCH_ORIGIN", "\"$researchOrigin\"")
        buildConfigField("String", "PILOT_ENVIRONMENT", "\"$pilotEnvironment\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// The demo data is shared with the Python tools and the synthetic server stub, so it lives in one
// place (tools/demo/mock-data) and is packaged into the APK as assets/mock/*.json.
androidComponents {
    onVariants { variant ->
        val modelSource = if (pilotModels) "src/withPilotModels/java" else "src/withoutPilotModels/java"
        variant.sources.kotlin?.addStaticSourceDirectory(file(modelSource).absolutePath)
        if (pilotAssets != null) variant.sources.assets?.addStaticSourceDirectory(file(pilotAssets).absolutePath)
        variant.sources.assets?.addStaticSourceDirectory(
            file("$rootDir/../../tools/demo/mock-data/android-assets").absolutePath
        )
    }
}

dependencies {
    if (pilotModels) implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
