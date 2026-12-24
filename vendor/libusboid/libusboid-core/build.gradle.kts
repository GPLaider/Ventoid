import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("maven-publish")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

val syncReadRequestRing by tasks.registering(Sync::class) {
    from(
        layout.projectDirectory.file(
            "../libusboid-android/src/main/kotlin/io/github/gplaider/libusboid/android/ReadRequestRing.kt",
        ),
    ) {
        into("io/github/gplaider/libusboid/android")
    }
    into(layout.buildDirectory.dir("generated/test/kotlin"))
}

sourceSets {
    test {
        kotlin.srcDir(syncReadRequestRing)
    }
}

tasks.named("compileTestKotlin") {
    dependsOn(syncReadRequestRing)
}

tasks.named<Test>("test") {
    dependsOn(syncReadRequestRing)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "libusboid-core"
        }
    }
}
