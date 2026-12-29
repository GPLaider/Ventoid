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
val isoQaImagePath = providers.gradleProperty("ventoidIsoQaImage")
val qemuPreviousAssetsPath = providers.gradleProperty("ventoidPreviousAssets")

android {
    namespace = "com.ventoid.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ventoid.app"
        minSdk = 21
        targetSdk = 35
        versionCode = 24
        versionName = "1.1.2"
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
    dependenciesInfo {
        // Keep dependency metadata in Play bundles only.
        includeInApk = false
    }
    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
            // Install tests keep a disk and EFI image alive together.
            it.maxHeapSize = "1g"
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
            if (isoQaImagePath.isPresent) {
                it.systemProperty("ventoid.iso.qa.image", isoQaImagePath.get())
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
    implementation(project(":libusboid-android"))

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.test.core)
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.test.runner)
}

val fakeUsbSourceDir = layout.buildDirectory.dir("generated/test/usb")

val syncFakeUsbStoragePipe by tasks.registering(Sync::class) {
    from(
        rootProject.layout.projectDirectory.file(
            "vendor/libusboid/libusboid-core/src/test/kotlin/io/github/gplaider/libusboid/FakeUsbStoragePipe.kt",
        ),
    )
    into(fakeUsbSourceDir)
}

android.sourceSets.getByName("test").java.srcDir(fakeUsbSourceDir)

// Kotlin compilation can run without AGP's unit-test preBuild.
tasks.matching { it.name.contains("UnitTest") }.configureEach {
    dependsOn(syncFakeUsbStoragePipe)
}

// Kotlin common metadata lacks an Android build type, so pick release to avoid debug/release ambiguity.
configurations.matching { it.name == "implementationDependenciesMetadata" }.configureEach {
    attributes.attribute(com.android.build.api.attributes.BuildTypeAttr.ATTRIBUTE, objects.named(com.android.build.api.attributes.BuildTypeAttr::class.java, "release"))
}
