package app.couchdog.archive.update

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * What the launcher the connector runs under says, in its environment (relaunch, https://github.com/couchdog-tv/relaunch:
 * `launcher/relaunch.sh`, the image's entrypoint, and what mac/package/start.sh runs on a Mac; how it works is in
 * relaunch's README): the folder bundles are staged in ([home]), its runtime's number, the key bundles are checked with, and the version it runs ([appCode], [onTrial]
 * while that version hasn't been healthy here yet). Null where there's no launcher (`LAUNCHER_HOME` unset): run from
 * source, natively. It can't update itself there.
 */
data class Launcher(
    val home: Path,
    val runtime: Int,
    val publicKey: Path,
    val appCode: Int?,
    val onTrial: Boolean,
    /** Installed on a Mac with its command (`INSTALLED=mac`, mac/package/start.sh), not run in a container. */
    val onMac: Boolean = false,
) {
    /**
     * Whether this version has proved itself here: it wasn't on trial as it started, or the launcher has since marked it
     * good (`versions/<code>/.good`, written once its health check passed). A change an older version couldn't read (a
     * data file in a new shape) waits until it is, so a version the launcher goes back from leaves nothing behind it.
     */
    fun trusted(): Boolean = !onTrial || appCode == null || Files.exists(home.resolve("versions").resolve(appCode.toString()).resolve(".good"))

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

        fun fromEnv(env: Map<String, String>): Launcher? {
            val home = env["LAUNCHER_HOME"]?.takeIf { it.isNotBlank() } ?: return null
            if (env["LAUNCHER_APP"]?.let { it != APP } == true) return null
            return Launcher(
                home = Path.of(home),
                runtime = env["LAUNCHER_RUNTIME"]?.trim()?.toIntOrNull() ?: 0,
                publicKey = Path.of(env["LAUNCHER_PUBLIC_KEY"]?.takeIf { it.isNotBlank() } ?: return null),
                appCode = env["LAUNCHER_APP_CODE"]?.trim()?.toIntOrNull(),
                onTrial = env["LAUNCHER_ON_TRIAL"]?.trim() == "true",
                onMac = env["INSTALLED"]?.trim() == "mac",
            )
        }
    }
}
