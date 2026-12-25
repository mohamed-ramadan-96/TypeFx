plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.jeyemz.typefx"
    compileSdk = 36

    lint {
        checkReleaseBuilds = false
    }

    defaultConfig {
        applicationId = "io.github.urboiijeyem.typefx"
        minSdk = 28
        targetSdk = 36
        versionCode = 11
        versionName = "4.6"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // signed with the debug key so the release APK installs directly
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    // Modern Xposed API: compile-time only, LSPosed provides it at runtime
    compileOnly(project(":libxposed-api"))
    // Lets the settings screen send values to LSPosed (packaged into the APK)
    implementation(project(":libxposed-service"))
}
