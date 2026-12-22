plugins {
    id("ai.kotlin.multiplatform")
    alias(libs.plugins.kotlin.serialization)
}

val isBeta by extra(true)

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(project(":a2a-v0_3:a2a-v0_3-core"))
                api(project(":a2a-v0_3:a2a-v0_3-client"))
                api(kotlin("test"))
                api(kotlin("test-annotations-common"))
                api(libs.kotlinx.coroutines.core)
                api(libs.kotlinx.coroutines.test)
                api(libs.kotlinx.serialization.json)
                implementation(libs.kotest.assertions.core)
                implementation(libs.kotlinx.coroutines.test)
            }
        }

        jvmMain {
            dependencies {
                api(project(":test-utils"))
            }
        }

        jsMain {
            dependencies {
                api(kotlin("test-js"))
            }
        }
    }

    compilerOptions {
        freeCompilerArgs.add("-Xwarning-level=DEPRECATION:disabled")
    }
}
