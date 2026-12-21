plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "es.note10.mando"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "es.note10.mando"
        minSdk = 31          // el Note 10+ lleva Android 12 (31)
        targetSdk = 36
        versionCode = 30
        versionName = "1.0.7"
        ndk { abiFilters += "arm64-v8a" }   // solo el Note: nada de 32 bits ni x86
    }
    buildFeatures { compose = true }
    androidResources { noCompress += "tflite" }   // el modelo de MediaPipe se lee directamente del APK
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.06.01")   // Compose 1.11: la 1.12 y la 1.13 piden compilar con la API 37 (no descargada)
    implementation(bom)
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    // Recorte de la persona para los fondos de la webcam (aprobado el 8-12-2026). La 0.10.35 y no la 1.3.0,
    // que arrastra un motor de modelos de lenguaje (litertlm, ~20 MB) que aquí no hace falta.
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
}
