plugins {
    id("ai.kotlin.jvm")
    alias(libs.plugins.kotlin.serialization)
    application
}

val isBeta by extra(true)

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xwarning-level=DEPRECATION:disabled")
    }
}

application {
    mainClass = "ai.koog.a2a.v0_3.test.tck.MainKt"
}

dependencies {
    implementation(project(":a2a-v0_3:a2a-v0_3-server"))
    implementation(project(":a2a-v0_3:a2a-v0_3-client"))
    implementation(project(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-client-jsonrpc-http"))
    implementation(project(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-server-jsonrpc-http"))

    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.logging)
    implementation(libs.ktor.server.netty)
    implementation(libs.oshai.kotlin.logging)
    runtimeOnly(libs.logback.classic)
}
