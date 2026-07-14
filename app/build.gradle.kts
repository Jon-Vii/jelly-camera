plugins {
    id("com.android.application")
}

android {
    namespace = "dev.jonatan.jellycamera"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.jonatan.jellycamera"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
