plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.android.junit5)
}

val releaseKeystorePath = providers.gradleProperty("VENTOID_RELEASE_STORE_FILE")
    .orElse(providers.environmentVariable("VENTOID_RELEASE_STORE_FILE"))
val releaseKeystorePassword = providers.gradleProperty("VENTOID_RELEASE_STORE_PASSWORD")
    .orElse(providers.environmentVariable("VENTOID_RELEASE_STORE_PASSWORD"))
val releaseKeyAlias = providers.gradleProperty("VENTOID_RELEASE_KEY_ALIAS")
    .orElse(providers.environmentVariable("VENTOID_RELEASE_KEY_ALIAS"))
val releaseKeyPassword = providers.gradleProperty("VENTOID_RELEASE_KEY_PASSWORD")
    .orElse(providers.environmentVariable("VENTOID_RELEASE_KEY_PASSWORD"))
val qemuImagePath = providers.gradleProperty("ventoidQemuImage")
val qemuImageGptPath = providers.gradleProperty("ventoidQemuImageGpt")
val qemuImageUpdatedPath = providers.gradleProperty("ventoidQemuImageUpdated")
val qemuImageUpdatedGptPath = providers.gradleProperty("ventoidQemuImageUpdatedGpt")
val qemuPreviousAssetsPath = providers.gradleProperty("ventoidPreviousAssets")

val playBuild = providers.gradleProperty("ventoidPlay").orNull == "true"

android {
    namespace = "com.ventoid.app"
    compileSdk = if (playBuild) 36 else 35

    defaultConfig {
        applicationId = "com.ventoid.app"
        minSdk = 21
        targetSdk = if (playBuild) 36 else 35
        versionCode = 17
        versionName = "0.4.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (
            releaseKeystorePath.isPresent &&
            releaseKeystorePassword.isPresent &&
            releaseKeyAlias.isPresent &&
            releaseKeyPassword.isPresent
        ) {
            create("release") {
                storeFile = file(releaseKeystorePath.get())
                storePassword = releaseKeystorePassword.get()
                keyAlias = releaseKeyAlias.get()
                keyPassword = releaseKeyPassword.get()
                enableV3Signing = true
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (signingConfigs.findByName("release") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        buildConfig = true
    }
    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
            if (qemuImagePath.isPresent) {
                it.systemProperty("ventoid.qemu.image", qemuImagePath.get())
            }
            if (qemuImageGptPath.isPresent) {
                it.systemProperty("ventoid.qemu.image.gpt", qemuImageGptPath.get())
            }
            if (qemuImageUpdatedPath.isPresent) {
                it.systemProperty("ventoid.qemu.image.updated", qemuImageUpdatedPath.get())
            }
            if (qemuImageUpdatedGptPath.isPresent) {
                it.systemProperty("ventoid.qemu.image.updated.gpt", qemuImageUpdatedGptPath.get())
            }
            if (qemuPreviousAssetsPath.isPresent) {
                it.systemProperty("ventoid.qemu.previous.assets", qemuPreviousAssetsPath.get())
            }
        }
    }
}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.core.ktx)
    implementation(libs.kotlin.stdlib.jdk8)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.libaums.core)
    implementation(libs.libaums.libusbcommunication)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.test.core)
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.test.runner)
}
