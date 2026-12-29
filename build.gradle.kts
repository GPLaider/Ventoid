import org.gradle.api.artifacts.dsl.LockMode
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

// Apply minimum versions only where the Android tools resolve them.
buildscript {
    dependencies.constraints {
        libs.bundles.android.tooling.get().forEach { add("classpath", it) }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}

allprojects {
    dependencyLocking {
        lockAllConfigurations()
        lockMode = LockMode.STRICT
    }
}

val toolingConstraints = libs.bundles.android.tooling.get().map { "${it.module}:${it.version}" }
val kotlinRuntime = libs.versions.kotlin.runtime.get()

subprojects {
    // AGP resolves lint in a detached configuration outside the buildscript classpath.
    dependencies.components.withModule("com.android.tools.lint:lint-gradle") {
        allVariants {
            withDependencyConstraints {
                toolingConstraints.forEach { add(it) }
            }
        }
    }
    configurations.matching { it.name.startsWith("_internal-unified-test-platform-") }.configureEach {
        toolingConstraints.forEach { dependencyConstraints.add(project.dependencies.constraints.create(it)) }
    }

    // Updating the compiler must not change the stdlib packaged with the app.
    plugins.withType<KotlinBasePlugin> {
        extensions.configure<KotlinProjectExtension> {
            coreLibrariesVersion = kotlinRuntime
        }
    }
    tasks.withType<KotlinCompilationTask<*>>().configureEach {
        // D8 in AGP 8.13.2 reads Kotlin metadata up to 2.3.
        compilerOptions.languageVersion.set(KotlinVersion.KOTLIN_2_3)
    }
}
