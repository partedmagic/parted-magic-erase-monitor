plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The release key and its password stay out of the source: build-release.sh
// passes them in from the environment (PM_KEYSTORE, PM_KEYSTORE_PASSWORD).
val pmKeystore: String? = System.getenv("PM_KEYSTORE")
val pmKeystorePassword: String? = System.getenv("PM_KEYSTORE_PASSWORD")

android {
    namespace = "com.partedmagic.erasemonitor"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.partedmagic.erasemonitor"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "1.1"
    }

    signingConfigs {
        if (pmKeystore != null && pmKeystorePassword != null) {
            create("pm") {
                storeFile = file(pmKeystore)
                storePassword = pmKeystorePassword
                keyAlias = "partedmagic"
                keyPassword = pmKeystorePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("pm")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
