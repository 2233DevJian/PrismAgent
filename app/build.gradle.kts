plugins {
    id("com.android.application")
}

android {
    namespace = "dev.prism.agent"
    compileSdk = 36
    buildFeatures { resValues = true }
    defaultConfig {
        applicationId = "dev.prism.agent"
        minSdk = 30
        targetSdk = 35
        versionCode = 9
        versionName = "0.6.1"
        resValue("string", "prism_update_manifest_url", providers.gradleProperty("prismUpdateManifestUrl")
            .orElse("https://prismagent.top/updates.json").get())
        testInstrumentationRunner = "dev.prism.agent.qa.PhoneToolChecks"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }
    sourceSets {
        getByName("main").kotlin.srcDir("../third_party/andcode/src/main/kotlin")
        getByName("test").kotlin.srcDir("../third_party/andcode/src/test/kotlin")
    }
}

dependencies {
    implementation("androidx.javascriptengine:javascriptengine:1.1.1")
    implementation("com.google.re2j:re2j:1.9")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
