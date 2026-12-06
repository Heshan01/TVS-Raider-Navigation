plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val releaseVersionCode = providers.gradleProperty("raiderVersionCode").get().toInt()
val releaseVersionName = providers.gradleProperty("raiderVersionName").get()
val signingVariables = listOf(
    "RAIDER_KEYSTORE_PATH", "RAIDER_STORE_PASSWORD", "RAIDER_KEY_ALIAS", "RAIDER_KEY_PASSWORD"
).associateWith { providers.environmentVariable(it).orNull?.takeIf(String::isNotBlank) }
val hasReleaseSigning = signingVariables.values.all { it != null }
require(hasReleaseSigning || signingVariables.values.all { it == null }) {
    "Set all four RAIDER signing environment variables together."
}

android {
    namespace = "com.heshan.tvsraider"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.heshan.tvsraider"
        minSdk = 28
        targetSdk = 34
        versionCode = releaseVersionCode
        versionName = releaseVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("raiderRelease") {
                storeFile = file(signingVariables.getValue("RAIDER_KEYSTORE_PATH")!!)
                storePassword = signingVariables.getValue("RAIDER_STORE_PASSWORD")
                keyAlias = signingVariables.getValue("RAIDER_KEY_ALIAS")
                keyPassword = signingVariables.getValue("RAIDER_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName(if (hasReleaseSigning) "raiderRelease" else "debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    testImplementation(libs.junit)
}
