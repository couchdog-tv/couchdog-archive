package app.couchdog.archive

import app.couchdog.archive.update.BundleCheck
import app.couchdog.archive.update.SelfUpdate
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The image's launcher and key: relaunch's release unchanged, the connector's public key, and the image's settings. */
class LauncherFilesTest {
    private fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /**
     * relaunch's release (https://github.com/couchdog-tv/relaunch) [RELAUNCH]: its SHA256SUMS, committed as
     * launcher/relaunch.SHA256SUMS, whose own sha256 is the release asset's; and relaunch.sh, the image's entrypoint,
     * committed unchanged as launcher/relaunch.sh. Never changed here: a newer relaunch is taken whole, with its
     * release's SHA256SUMS and this sum.
     */
    @Test
    fun `the launcher is relaunch's release, unchanged`() {
        val sums = File("launcher/relaunch.SHA256SUMS")
        assertEquals(RELAUNCH_SUMS, sha256(sums), "launcher/relaunch.SHA256SUMS isn't relaunch $RELAUNCH's: take it again from its release")
        val listed = sums.readLines().filter { it.isNotBlank() }.associate { it.substringAfter("  ") to it.substringBefore("  ") }
        val script = File("launcher/relaunch.sh")
        assertEquals(listed["relaunch.sh"], sha256(script), "launcher/relaunch.sh isn't relaunch $RELAUNCH's: take it again from its release, never edit it here")
        assertTrue(script.readLines()[1].startsWith("# relaunch $RELAUNCH "), "launcher/relaunch.sh says it's relaunch $RELAUNCH")
    }

    @Test
    fun `the public key reads, and is RSA of 3072 bits`() {
        val key = BundleCheck.publicKey(File("launcher/update-key.pem").readText()) as java.security.interfaces.RSAPublicKey
        assertEquals(3072, key.modulus.bitLength())
    }

    /** The image runs the launcher with the settings relaunch needs, for this app, and its health check asks this build's code. */
    @Test
    fun `the image runs the launcher, for this app`() {
        val dockerfile = File("Dockerfile").readText()
        for (setting in listOf("LAUNCHER_APP=couchdog-archive", "LAUNCHER_HOME=/data/launcher", "LAUNCHER_BUNDLED=/app",
            "LAUNCHER_PUBLIC_KEY=/etc/couchdog-archive/update-key.pem", "LAUNCHER_COMMAND=", "LAUNCHER_HEALTH_CHECK=\"sh /usr/local/bin/couchdog-archive-health\"")) {
            assertTrue(setting in dockerfile, "the image sets $setting")
        }
        val health = File("launcher/health.sh").readText()
        assertTrue("/health\"" in health && "LAUNCHER_APP_CODE:?}[,}]" in health, "the health check asks for the trial version's own code")
        assertTrue(Regex("""ENTRYPOINT \["/usr/bin/tini", "--", "sh", "/usr/local/bin/relaunch"]""").containsMatchIn(dockerfile))
        // The runtime a release's build says it needs is one this image has.
        val runtime = Regex("""LAUNCHER_RUNTIME=(\d+)""").find(dockerfile)!!.groupValues[1].toInt()
        val minRuntime = Regex("""val minRuntime = (\d+)""").find(File("build.gradle.kts").readText())!!.groupValues[1].toInt()
        assertTrue(minRuntime <= runtime, "a release needs runtime $minRuntime, newer than the image's $runtime")
    }

    /** What a Mac is installed with: the same launcher settings and key, a runtime it has, this Mac only, and the command it's updated with. */
    @Test
    fun `a Mac runs the launcher, for this app`() {
        val start = File("mac/package/start.sh").readText()
        for (setting in listOf("LAUNCHER_APP=couchdog-archive", "LAUNCHER_COMMAND=\"sh run.sh\"", "HOST=127.0.0.1", "PORT=8810", "MAC_RUNTIME=")) {
            assertTrue(setting in start, "start.sh sets $setting")
        }
        fun number(text: String, name: String) = Regex("$name ?= ?(\\d+)").find(text)!!.groupValues[1].toInt()
        // The runtime a release's build says it needs of a Mac is one its own package has.
        val (needs, has) = number(File("build.gradle.kts").readText(), "val minMacRuntime") to number(start, "MAC_RUNTIME")
        assertTrue(needs <= has, "a release needs Mac runtime $needs, newer than the package's $has")
        val install = File("mac/install.sh").readText()
        assertTrue(File("launcher/update-key.pem").readText().trim() in install, "mac/install.sh checks with launcher/update-key.pem")
        assertTrue(SelfUpdate.MAC_INSTALL in install && SelfUpdate.MAC_INSTALL in File("README.md").readText(), "one command, everywhere")
    }

    /** What a PC is installed with: the same, in the starter's xml, and the same Java as a Mac's. */
    @Test
    fun `Windows runs the launcher, for this app`() {
        val xml = File("windows/archive.xml").readText()
        fun env(name: String) = Regex("<env name=\"$name\" value=\"([^\"]*)\"/>").find(xml)?.groupValues?.get(1)
        assertEquals("couchdog-archive", env("LAUNCHER_APP"))
        assertEquals("127.0.0.1", env("HOST"))
        assertEquals("minWindowsRuntime", env("LAUNCHER_RUNTIME_KEY"))
        assertEquals("versionCode", env("LAUNCHER_HEALTH_CODE_FIELD"))
        val build = File("build.gradle.kts").readText()
        val needs = Regex("val minWindowsRuntime = (\\d+)").find(build)!!.groupValues[1].toInt()
        assertTrue(needs <= env("LAUNCHER_RUNTIME")!!.toInt(), "a release needs Windows runtime $needs, newer than Setup's")
        val within = Regex("<startwithin>(\\d+)<").find(xml)!!.groupValues[1].toLong()
        assertTrue(within * 2 < app.couchdog.archive.update.Launcher.INSTALLING.seconds, "updates wait as long as Setup does")
        val setup = SelfUpdate.WINDOWS_SETUP.substringAfterLast('/')
        assertTrue("OutputBaseFilename=${setup.removeSuffix(".exe")}\n" in File("windows/archive.iss").readText().replace("\r", ""), "Setup is named as the address says")
        assertTrue(SelfUpdate.WINDOWS_SETUP in File("README.md").readText(), "one address, everywhere")
        fun java(file: String) = Regex("download/(jdk-[^/]+)/").find(File(file).readText())!!.groupValues[1]
        assertEquals(java("mac/build-package.sh"), java("windows/build-installer.ps1"))
    }

    private companion object {
        const val RELAUNCH = "1.0.0"

        /** The sha256 of relaunch [RELAUNCH]'s SHA256SUMS, as its release says it. */
        const val RELAUNCH_SUMS = "fb6450548f3633f4c1e9e27699b07e95652dcb594c54bdba52d7bf3c34cbcf22"
    }

    @Test
    fun `Setup takes along every setting the README has, from one set up by hand`() {
        val readme = File("README.md").readText()
        val named = Regex("""^\| `([A-Z_]+)` \|""", RegexOption.MULTILINE).findAll(readme).map { it.groupValues[1] }.toSet()
        val setup = File("windows/archive.iss").readText().substringAfter("HandSettings = ").substringBefore(";")
        assertEquals(named - setOf("HOST", "DATA_DIR"), Regex("[A-Z_]{3,}").findAll(setup).map { it.value }.toSet())
    }
}
