plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions supplies these. Local builds fall back to harmless defaults.
val buildNumber = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
val repoSlug = System.getenv("GITHUB_REPOSITORY") ?: "sensengutierrez/Smooth-Camera-Ai"
val keystoreFile = System.getenv("KEYSTORE_FILE")

android {
    namespace = "io.github.sensengutierrez.lumacam"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.sensengutierrez.lumacam"
        minSdk = 29
        targetSdk = 34
        versionCode = buildNumber
        versionName = "2.0.$buildNumber"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("String", "REPO", "\"$repoSlug\"")
    }

    signingConfigs {
        if (keystoreFile != null) {
            create("release") {
                storeFile = file(keystoreFile)
                storeType = "PKCS12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "lumacam"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        debug { ndk { abiFilters += "x86_64" } }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}

dependencies {
    val camerax = "1.5.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // On-device AI (bundled models): person mask and scene labels.
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    // Tells pictures of people from pictures of a hand alone.
    implementation("com.google.mlkit:face-detection:16.1.7")
    // Cuts out any subject, not only people. The model itself is delivered by Google Play services.
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    testImplementation("junit:junit:4.13.2")
}
