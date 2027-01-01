package app.couchdog.archive.update

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * What the launcher the connector runs under says, in its environment (relaunch, https://github.com/couchdog-tv/relaunch:
 * `launcher/relaunch.sh`, the image's entrypoint, and what mac/package/start.sh runs on a Mac; on Windows its
 * `relaunch.jar`, with windows/archive.xml's settings; how it works is in relaunch's README): the folder bundles are staged in ([home]), its [runtime]'s number (the image's, or a Mac's or Windows' own), the
 * key bundles are checked with, and the version it runs ([appCode], [onTrial] while that version hasn't been healthy here yet). Null where there's no launcher (`LAUNCHER_HOME` unset): run from
 * source, natively. It can't update itself there.
 */
data class Launcher(
    val home: Path,
    val runtime: Int,
    val publicKey: Path,
    val appCode: Int?,
    val onTrial: Boolean,
    /** Installed on a Mac with its command (`MAC_RUNTIME` set, mac/package/start.sh), not run in a container. */
    val onMac: Boolean = false,
    /** Installed on a PC with its Setup (windows/archive.xml). */
    val onWindows: Boolean = false,
    /** On a Mac or a PC, the program an install replaced: there until the new one has answered, and back in its place if it doesn't. */
    val replaced: Path? = null,
) {
    /**
     * Whether this version has proved itself here: it wasn't on trial as it started, or the launcher has since marked it
     * good (`versions/<code>/.good`, written once its health check passed). A change an older version couldn't read (a
     * data file in a new shape) waits until it is, so a version the launcher goes back from leaves nothing behind it. Nor
     * while an install may still put the program before it back ([replaced]).
     */
    fun trusted(now: Instant = Instant.now()): Boolean = !replacing(now) && provedHere()

    /**
     * Whether an install on a Mac or a PC is still waiting for this version to answer, and may put the one before it back
     * ([replaced], whose time is when that install put it aside). One older than any install takes was left by an install
     * cut short (a power cut): it holds nothing up. Nor does one from the future, where the clock was wrong.
     */
    fun replacing(now: Instant): Boolean {
        val since = try {
            Files.getLastModifiedTime(replaced ?: return false).toInstant()
        } catch (e: IOException) {
            return false
        }
        return Duration.between(since, now).abs() < INSTALLING
    }

    /** Deletes what an install cut short left ([replaced]). Called once this version has run a while, so it's the one to keep. */
    fun dropReplaced(now: Instant) {
        val left = replaced ?: return
        if (!Files.exists(left) || replacing(now)) return
        Files.walk(left).use { files -> files.sorted(Comparator.reverseOrder()).toList() }.forEach(Files::deleteIfExists)
    }

    private fun provedHere(): Boolean = !onTrial || appCode == null || Files.exists(home.resolve("versions").resolve(appCode.toString()).resolve(".good"))

    /** The oldest runtime [bundle] runs on, by the number this one goes by. */
    fun needs(bundle: UpdateList.Bundle): Int = when {
        onMac -> bundle.minMacRuntime
        onWindows -> bundle.minWindowsRuntime
        else -> bundle.minRuntime
    }

    /** What the launcher wrote of the last bundle it was given, or null. */
    fun outcome(): Outcome? = Outcome.read(home.resolve(OUTCOME))

    /** What the launcher wrote of a bundle (`outcome` in its folder): installed, rolled-back or refused, and why. */
    data class Outcome(val result: String, val version: String, val from: String, val reason: String, val at: Instant) {
        companion object {
            fun read(file: Path): Outcome? = try {
                val lines = Files.readAllLines(file).associate { it.substringBefore('=') to it.substringAfter('=', "") }
                lines["at"]?.toLongOrNull()?.let { at ->
                    Outcome(lines["result"].orEmpty(), lines["version"].orEmpty(), lines["from"].orEmpty(), lines["reason"].orEmpty(), Instant.ofEpochSecond(at))
                }
            } catch (e: IOException) {
                null
            }
        }
    }

    companion object {
        /** This app's name in its bundles' `bundle.info`, and the launcher's `LAUNCHER_APP`. */
        const val APP = "couchdog-archive"

        /** Where the app stages a bundle, and where the launcher says what came of one. */
        const val STAGED = "staged"
        const val OUTCOME = "outcome"

        /** Longer than an install waits for the version it put in (`limit`, mac/package/install.sh; `startwithin`, windows/archive.xml), and then stops it. */
        val INSTALLING: Duration = Duration.ofMinutes(10)

        fun fromEnv(env: Map<String, String>): Launcher? {
            val home = env["LAUNCHER_HOME"]?.takeIf { it.isNotBlank() } ?: return null
            if (env["LAUNCHER_APP"]?.let { it != APP } == true) return null
            val mac = env["MAC_RUNTIME"]?.takeIf { it.isNotBlank() }
            return Launcher(
                home = Path.of(home),
                runtime = (mac ?: env["LAUNCHER_RUNTIME"])?.trim()?.toIntOrNull() ?: 0,
                publicKey = Path.of(env["LAUNCHER_PUBLIC_KEY"]?.takeIf { it.isNotBlank() } ?: return null),
                appCode = env["LAUNCHER_APP_CODE"]?.trim()?.toIntOrNull(),
                onTrial = env["LAUNCHER_ON_TRIAL"]?.trim() == "true",
                onMac = mac != null,
                onWindows = env["LAUNCHER_RUNTIME_KEY"] == "minWindowsRuntime",
                replaced = (env["MAC_REPLACED"] ?: env["WINDOWS_REPLACED"])?.takeIf { it.isNotBlank() }?.let { Path.of(it) },
            )
        }
    }
}
