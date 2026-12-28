import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingVariables = listOf(
    "RELEASE_KEYSTORE_PATH", "RELEASE_KEYSTORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD",
).associateWith { providers.environmentVariable(it).orNull?.takeIf(String::isNotBlank) }
val hasReleaseSigning = signingVariables.values.all { it != null }
if (!hasReleaseSigning && signingVariables.values.any { it != null }) {
    throw GradleException("Set all four RELEASE_KEY* variables to sign the APK.")
}

android {
    namespace = "dev.steinhorst.thorplayer"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.steinhorst.thorplayer"
        minSdk = 33
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.0"
    }

    buildFeatures {
        buildConfig = true
    }

    if (hasReleaseSigning) {
        signingConfigs.create("release") {
            storeFile = file(signingVariables.getValue("RELEASE_KEYSTORE_PATH")!!)
            storePassword = signingVariables.getValue("RELEASE_KEYSTORE_PASSWORD")
            keyAlias = signingVariables.getValue("RELEASE_KEY_ALIAS")
            keyPassword = signingVariables.getValue("RELEASE_KEY_PASSWORD")
        }
        buildTypes.getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
