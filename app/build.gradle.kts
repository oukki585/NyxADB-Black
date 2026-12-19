plugins {
    id("com.android.application")
}

android {
    namespace = "oukki.nyx.adb"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "oukki.nyx.adb"
        minSdk = 28
        targetSdk = 37
        versionCode = 15
        versionName = "1.5Black"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.87")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("com.github.termux.termux-app:terminal-view:v0.118.0")
}
