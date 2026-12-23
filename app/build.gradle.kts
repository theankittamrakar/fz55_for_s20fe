plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.fzlook"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.fzlook"
        minSdk = 33 // live preview look needs RuntimeShader; the phone runs Android 13
        targetSdk = 34
        // Every build gets its own number, shown at the bottom of the settings.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 0
        versionCode = 100 + build
        versionName = "3.$build"
        ndk { abiFilters += "arm64-v8a" }
    }

    // Set by GitHub Actions. Without it Gradle makes a throwaway key, as usual.
    System.getenv("DEBUG_KEYSTORE")?.let { path ->
        signingConfigs.getByName("debug") {
            storeFile = file(path)
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    testOptions.unitTests.isIncludeAndroidResources = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13") // draws the screens so they can be looked at
}
