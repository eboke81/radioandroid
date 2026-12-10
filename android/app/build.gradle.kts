plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.eboke81.miradiofm"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.eboke81.miradiofm"
        minSdk = 24
        targetSdk = 34
        // Cada compilación en GitHub sube el número de versión (para poder instalar encima)
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "1.0.$versionCode"
    }

    // La clave de firma NO está en el repositorio: GitHub la escribe desde los "secrets"
    // (KEYSTORE_BASE64 y KEYSTORE_PASSWORD) justo antes de compilar.
    val ksPass = System.getenv("KEYSTORE_PASSWORD")
    val ksFile = file("release.keystore")
    signingConfigs {
        create("release") {
            if (ksPass.isNullOrEmpty() || !ksFile.exists()) {
                throw GradleException("Falta la clave de firma: añade KEYSTORE_BASE64 y KEYSTORE_PASSWORD en Settings → Secrets and variables → Actions")
            }
            storeFile = ksFile
            storePassword = ksPass
            keyAlias = "miradio"
            keyPassword = ksPass
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
}
