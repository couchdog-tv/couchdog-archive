import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

group = "app.couchdog"
version = "0.1.0"

val ktor = "3.6.1"

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("io.ktor:ktor-server-core:$ktor")
    implementation("io.ktor:ktor-server-netty:$ktor")
    implementation("io.ktor:ktor-server-status-pages:$ktor")
    // Calling the Archive and delivering events to Couchdog: OkHttp, for its pinned TLS towards an HTTPS Couchdog.
    implementation("io.ktor:ktor-client-core:$ktor")
    implementation("io.ktor:ktor-client-okhttp:$ktor")
    implementation("org.slf4j:slf4j-simple:2.0.17")
    // Announcing the connector on its network (spec §5, "Finding connectors"), as Couchdog announces itself.
    implementation("org.jmdns:jmdns:3.6.5")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.ktor:ktor-client-mock:$ktor")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Runs on Java 21 or later, whatever JDK builds it.
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_21 } }
java { targetCompatibility = JavaVersion.VERSION_21 }

application {
    mainClass = "app.couchdog.archive.MainKt"
    applicationName = "couchdog-archive"
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
