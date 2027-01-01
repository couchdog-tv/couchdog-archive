import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    application
}

group = "app.couchdog"
// Its own version, in its jar (couchdog-archive.properties) and its bundle's bundle.info. A release's build passes its
// code (`-Parchive.code=<n>`, the count of main's commits: it only grows), and is version 0.1.<n>; any other build is
// 0.1.0, code 0, so a release is always newer than it.
val releaseCode: Int = providers.gradleProperty("archive.code").orNull?.toInt() ?: 0
version = if (releaseCode > 0) "0.1.$releaseCode" else "0.1.0"

// The oldest runtime (the image's LAUNCHER_RUNTIME, Dockerfile) this build runs on: raised with the image, when a
// release needs something the image has only since (relaunch's README, "The runtime number": a runtime only adds).
val minRuntime = 1

// The same for a Mac's install (MAC_RUNTIME, mac/package/start.sh), which has a number of its own: raised when a release
// needs something newer there, or to have people take a newer Java (mac/build-package.sh). It asks nothing of the image's
// owners, nor the image's of theirs.
val minMacRuntime = 1

// And for a PC's (LAUNCHER_RUNTIME, windows/archive.xml), with a newer Java in windows/build-installer.ps1.
val minWindowsRuntime = 1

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

// Its version, where it reads it at run time (Config.VERSION, Config.CODE).
tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("code", releaseCode)
    filesMatching("couchdog-archive.properties") { expand("version" to project.version, "code" to releaseCode) }
}

// The app bundle the launcher runs (relaunch: launcher/relaunch.sh, the image's entrypoint): bundle.info, the jars in
// lib/, run.sh and run.args, in build/bundle/ (the image's /app) and as build/couchdog-archive-<version>.tar.gz, bundle.info first
// so it's read without unpacking the rest (the file order is by name). The release workflow signs and publishes the tar.
val bundleInfo by tasks.registering {
    val out = layout.buildDirectory.file("bundle-info/bundle.info")
    val info = "name=couchdog-archive\ncode=$releaseCode\nversion=${project.version}\nminRuntime=$minRuntime\nminMacRuntime=$minMacRuntime\nminWindowsRuntime=$minWindowsRuntime\n"
    inputs.property("info", info)
    outputs.file(out)
    doLast { out.get().asFile.writeText(info) }
}

// How the bundle starts itself (the image's LAUNCHER_COMMAND is `sh run.sh`), so a release can change its main class,
// its jars or the JVM's flags without a newer image.
val runScript by tasks.registering {
    val out = layout.buildDirectory.file("bundle-run/run.sh")
    val script = "#!/bin/sh\n# Starts this version of the connector, from its folder (relaunch's LAUNCHER_COMMAND).\n" +
        "exec java -cp 'lib/*' app.couchdog.archive.MainKt \"\$@\"\n"
    inputs.property("script", script)
    outputs.file(out)
    doLast { out.get().asFile.writeText(script) }
}

// The same on Windows, which has no sh: what java is given there (`java @run.args`, windows/archive.xml).
val runArgs by tasks.registering {
    val out = layout.buildDirectory.file("bundle-args/run.args")
    val args = "-cp \"lib/*\" app.couchdog.archive.MainKt\n"
    inputs.property("args", args)
    outputs.file(out)
    doLast { out.get().asFile.writeText(args) }
}

val bundleDir by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("bundle"))
    from(bundleInfo)
    from(runScript)
    from(runArgs)
    into("lib") {
        from(tasks.jar)
        from(configurations.runtimeClasspath)
    }
}

tasks.register<Tar>("bundle") {
    archiveFileName = "couchdog-archive-${project.version}.tar.gz"
    destinationDirectory = layout.buildDirectory
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(bundleDir)
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
