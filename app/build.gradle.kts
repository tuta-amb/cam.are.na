plugins {
    id("com.android.application") version "9.2.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.10"
}
val demoBuild = providers.gradleProperty("demoScreens").orNull == "true"
android {
    namespace = "lol.stag.camarena"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "lol.stag.camarena"
        minSdk = 30
        targetSdk = 36
        versionCode = 7
        versionName = "2.1.0"
        buildConfigField("boolean", "DEMO", demoBuild.toString())
    }
    if (demoBuild) sourceSets.getByName("main").assets.srcDir(rootProject.file("ci/fixtures"))
    buildFeatures { compose = true; buildConfig = true }
    // One APK per architecture, so a phone only downloads its own codec libraries, plus a universal fallback.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    // Unit tests and lint use the shipped variant, so CI compiles the app once.
    testBuildType = "smoke"
    androidResources { localeFilters += "en" }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // The exact R8 output that ships, signed with the debug key so CI can drive it.
        create("smoke") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            if (demoBuild) applicationIdSuffix = ".preview"
        }
    }
    packaging {
        // Compress the codec libraries in the sideload APKs; Android extracts them on install.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin", "**/*.kotlin_builtins")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    // JNI is used only to render a JPEG cover from JPEG XL. The app needs no UI dependencies from this library.
    implementation("io.github.awxkee:jxl-coder:2.6.0") { isTransitive = false }
    // Only its MP4 writer, to move MKV tracks into an MP4 without re-encoding.
    implementation("androidx.media3:media3-muxer:1.11.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
