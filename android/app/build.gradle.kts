plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.roanyromano.rifflab"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.roanyromano.rifflab"
        minSdk = 29          // MediaStore con RELATIVE_PATH, niente permessi di storage
        targetSdk = 35
        versionCode = 2
        versionName = "2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // ONNX Runtime pesa ~20 MB per architettura: di default solo arm64 (telefoni recenti).
        // Per l'emulatore dei test: ./gradlew ... -Pabis=x86_64
        ndk { abiFilters += (project.findProperty("abis") as String? ?: "arm64-v8a").split(",") }
    }

    // Due app installabili affiancate, stessa interfaccia:
    //  - server:     separazione e analisi su un server (PC di casa o cloud)
    //  - standalone: tutto sul telefono (Demucs + Basic Pitch con ONNX Runtime)
    flavorDimensions += "engine"
    productFlavors {
        create("server") {
            dimension = "engine"
            applicationIdSuffix = ".server"
            resValue("string", "app_name", "RiffLab Server")
            buildConfigField("boolean", "STANDALONE", "false")
        }
        create("standalone") {
            dimension = "engine"
            applicationIdSuffix = ".standalone"
            resValue("string", "app_name", "RiffLab")
            buildConfigField("boolean", "STANDALONE", "true")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true   // richiesto da NewPipeExtractor con minSdk < 33
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") }
    androidResources { noCompress += "onnx" }
}

dependencies {
    implementation(project(":core"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.3")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // solo app standalone
    "standaloneImplementation"("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    "standaloneImplementation"("com.github.teamnewpipe:NewPipeExtractor:v0.27.1")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
