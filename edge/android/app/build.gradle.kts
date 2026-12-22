plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}


val pilotAssets = providers.gradleProperty("echoPilotAssets").orNull
val pilotModelOverride = providers.gradleProperty("echoPilotModelRuntime")
val decemberRelease = providers.gradleProperty("echoDecemberRelease").orElse("false").get().toBoolean()
val fieldRelease = providers.gradleProperty("echoFieldRelease").orElse("false").get().toBoolean()
val pilotModels = pilotModelOverride.orElse((!fieldRelease || decemberRelease).toString()).get().toBoolean()
require(!fieldRelease || !pilotModels || decemberRelease) {
    "Model-enabled field builds require the December artifact gate."
}
if (decemberRelease) {
    require(pilotModels && pilotAssets != null) { "A December candidate needs the model runtime and approved assets." }
    listOf("practice-key.der", "practice-pack.json", "language.json", "language.onnx", "sound.json", "sound.onnx")
        .forEach { name -> require(file("$pilotAssets/pilot/$name").isFile) { "Missing December build asset: $name" } }
}
if (fieldRelease) {
    require(pilotAssets != null) { "A field release needs -PechoPilotAssets=/abs/dir containing the signed practice pack." }
    listOf("practice-key.der", "practice-pack.json")
        .forEach { name -> require(file("$pilotAssets/pilot/$name").isFile) { "Missing field build asset: $name" } }
}
// Usability analytics: compiled in only when a PostHog project key is supplied, and still off until
// the teacher opts in. The key is a public client key, but keep it out of git (CI's secret guard checks).
val posthogKey = (providers.gradleProperty("echoPosthogKey").orNull ?: System.getenv("ECHO_POSTHOG_KEY")).orEmpty().trim()
val posthogHost = providers.gradleProperty("echoPosthogHost").orElse("https://us.i.posthog.com").get().trim().trimEnd('/')
val analytics = posthogKey.isNotEmpty()
if (analytics) {
    require(!fieldRelease || providers.gradleProperty("echoPosthogHost").isPresent) { "Set the approved ingestion host for a keyed field build." }
    require(posthogKey.matches(Regex("phc_[A-Za-z0-9]{20,80}"))) { "echoPosthogKey must be a PostHog project key (phc_...)." }
    require(posthogHost.matches(Regex("https://[a-z0-9.-]+(:[0-9]+)?"))) { "echoPosthogHost must be an https origin without a path." }
}
// Release signing comes only from the environment of the release machine, never from git.
val releaseKeystore = System.getenv("ECHO_KEYSTORE_PATH")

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
        versionCode = providers.gradleProperty("echoVersionCode").orElse("1").get().toInt()
        versionName = providers.gradleProperty("echoVersionName").orElse("1.0").get()
        val pilotEnvironment = providers.gradleProperty("echoPilotEnvironment").orElse("offline").get()
        val researchOrigin = providers.gradleProperty("echoResearchOrigin").orElse("").get()
        require(pilotEnvironment in setOf("offline", "synthetic", "live"))
        require(!researchOrigin.contains('"') && !researchOrigin.contains('\\'))
        require(if (pilotEnvironment == "live") researchOrigin.startsWith("https://") else researchOrigin.isBlank()) {
            "Only an approved live build may embed a research origin; offline/synthetic teacher builds must remain disconnected."
        }
        buildConfigField("String", "RESEARCH_ORIGIN", "\"$researchOrigin\"")
        buildConfigField("String", "PILOT_ENVIRONMENT", "\"$pilotEnvironment\"")
        buildConfigField("boolean", "FIELD_RELEASE", fieldRelease.toString())
        buildConfigField("String", "POSTHOG_KEY", "\"${if (analytics) posthogKey else ""}\"")
        buildConfigField("String", "POSTHOG_HOST", "\"${if (analytics) posthogHost else ""}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseKeystore != null) create("release") {
            storeFile = file(releaseKeystore)
            storePassword = System.getenv("ECHO_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("ECHO_KEY_ALIAS")
            keyPassword = System.getenv("ECHO_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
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
        val analyticsSource = if (analytics) "src/withAnalytics/java" else "src/withoutAnalytics/java"
        variant.sources.kotlin?.addStaticSourceDirectory(file(analyticsSource).absolutePath)
        if (pilotAssets != null) variant.sources.assets?.addStaticSourceDirectory(file(pilotAssets).absolutePath)
        variant.sources.assets?.addStaticSourceDirectory(
            file("$rootDir/../../tools/demo/mock-data/android-assets").absolutePath
        )
    }
}

dependencies {
    if (pilotModels) implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    if (analytics) implementation("com.posthog:posthog-android:4.3.4")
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
