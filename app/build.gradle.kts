val gameServerUrl = providers.environmentVariable("GAME_SERVER_URL").orElse("").get()
val gameServerOrigin = providers.environmentVariable("GAME_SERVER_ORIGIN").orElse("https://spin-the-bottle.ct.ws").get()

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    buildFeatures {
        buildConfig = true
    }

    namespace = "com.aurexstudios.spinthebottle"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aurexstudios.spinthebottle"
        minSdk = 23
        targetSdk = 35
        versionCode = 8
        versionName = "1.0.7"
        buildConfigField("String", "GAME_SERVER_URL", "\"${gameServerUrl.replace("\"", "\\\"")}\"")
        buildConfigField("String", "GAME_SERVER_ORIGIN", "\"${gameServerOrigin.replace("\"", "\\\"")}\"")
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("aurex-upload-key.jks")
            storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
            keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
            keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
        }
    }

    buildTypes {
        debug {
            // Keep standard debug signing for development installs.
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
