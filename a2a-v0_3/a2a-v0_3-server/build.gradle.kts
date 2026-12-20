import ai.koog.gradle.publish.maven.Publishing.publishToMaven

val isBeta by extra(true)

plugins {
    id("ai.kotlin.multiplatform")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(project(":a2a-v0_3:a2a-v0_3-core"))
                api(libs.kotlinx.serialization.json)
                api(libs.kotlinx.coroutines.core)
                api(libs.ktor.client.core)
                api(libs.ktor.client.content.negotiation)
                api(libs.ktor.serialization.kotlinx.json)
                implementation(project(":agents:agents-utils"))
                implementation(libs.oshai.kotlin.logging)
            }
        }

        commonTest {
            dependencies {
                implementation(project(":a2a-v0_3:a2a-v0_3-test"))
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.kotest.assertions.core)
            }
        }

        jvmTest {
            dependencies {
                implementation(kotlin("test-junit5"))
                implementation(project(":a2a-v0_3:a2a-v0_3-test"))
                implementation(project(":a2a-v0_3:a2a-v0_3-client"))
                implementation(project(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-client-jsonrpc-http"))
                implementation(project(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-server-jsonrpc-http"))

                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.logging)
                implementation(libs.ktor.server.netty)
                runtimeOnly(libs.logback.classic)
            }
        }

        jsTest {
            dependencies {
                implementation(kotlin("test-js"))
            }
        }
    }

    explicitApi()
    compilerOptions {
        freeCompilerArgs.add("-Xwarning-level=DEPRECATION:disabled")
    }
}

publishToMaven()
