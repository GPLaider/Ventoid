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

// The recovered trials are separate debug applications and never sign a release.
val localPackageOnly = providers.gradleProperty("ventoidLocalPackage").orNull?.toBooleanStrict() ?: false
val updateOnly = providers.gradleProperty("ventoidUpdateOnly").orNull?.toBooleanStrict() ?: false
require(!(localPackageOnly && updateOnly)) { "Choose just one Ventoid trial mode" }

android {
    namespace = "com.ventoid.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ventoid.app"
        minSdk = 21
        targetSdk = 35
        versionCode = 25
        versionName = "1.1.3"
        buildConfigField("boolean", "LOCAL_PACKAGE_ONLY", localPackageOnly.toString())
        buildConfigField("boolean", "UPDATE_ONLY", updateOnly.toString())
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
        debug {
            if (localPackageOnly) {
                applicationIdSuffix = ".localpackage"
                versionNameSuffix = "-local-package"
            } else if (updateOnly) {
                applicationIdSuffix = ".updatetrial"
                versionNameSuffix = "-update-test"
            }
        }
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
            // External QA fixtures change the set of exercised paths.
            it.inputs.dir("src/main/assets")
            for (variable in listOf("VENTOID_TEST_ARCHIVE", "VENTOID_TEST_RAW_EFI")) {
                val path = providers.environmentVariable(variable).orNull
                if (!path.isNullOrBlank()) it.inputs.file(path).withPropertyName(variable)
            }
            for (variable in listOf("VENTOID_TEST_SECTORS", "VENTOID_TEST_SYNTHETIC")) {
                it.inputs.property(variable, providers.environmentVariable(variable).orElse(""))
            }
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
                val previous = file(qemuPreviousAssetsPath.get())
                it.systemProperty("ventoid.qemu.previous.assets", previous.absolutePath)
                it.inputs.files(previous.resolve("boot.img"), previous.resolve("core.img"), previous.resolve("ventoy.disk.img"))
                    .withPropertyName("ventoidPreviousImages")
            }
        }
    }
}

// Compile the importer only for the local trial and the host archive tests.
android.sourceSets.getByName("main").java.srcDir(if (localPackageOnly) "src/localPackage/java" else "src/bundled/java")
android.sourceSets.getByName(if (localPackageOnly) "main" else "test").java.srcDir("src/archive/java")

if (localPackageOnly || updateOnly) {
    androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) {
        it.enable = false
    }
    val trial = if (localPackageOnly) "localPackage" else "updateTrial"
    android.sourceSets.getByName("debug").res.srcDir("src/$trial/res")
    android.sourceSets.getByName("androidTest").java.setSrcDirs(listOf("src/$trial/androidTest/java"))
}

if (localPackageOnly) {
    val licenseDir = layout.buildDirectory.dir("generated/localPackage/assets")
    val copyPackageNotices by tasks.registering(Sync::class) {
        from("src/main/assets") { include("licenses/**") }
        into(licenseDir)
    }
    android.sourceSets.getByName("main").assets.setSrcDirs(listOf(licenseDir, "src/localPackage/assets"))
    tasks.named("preBuild") { dependsOn(copyPackageNotices) }
}

// Keep one strict dependency lock across all three builds, including the host tests.
val archiveCodec by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.core.ktx)
    implementation(libs.kotlin.stdlib.jdk8)
    implementation(libs.kotlinx.coroutines.android)
    implementation(project(":libusboid-android"))

    archiveCodec(libs.xz)
    if (localPackageOnly) implementation(files(archiveCodec)) else testImplementation(files(archiveCodec))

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
