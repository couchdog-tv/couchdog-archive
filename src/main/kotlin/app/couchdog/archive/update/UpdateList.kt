package app.couchdog.archive.update

import kotlinx.serialization.Serializable

/**
 * The connector's update list: `couchdog-archive.json`, published with each release (`.github/workflows/release.yml`),
 * naming that release and its signed app bundle for the launcher ([linux]): its [Bundle.path] on the list's host, size,
 * sha256, signature and the oldest runtime (the image, or a Mac's or a PC's install) it runs on. The list's `mac` is what
 * mac/install.sh installs and its `windows` the release's Setup, never read here: both update themselves with the same bundle. The shape of Couchdog's own list
 * and Relayarr's.
 */
@Serializable
data class UpdateList(
    val versionCode: Int,
    val versionName: String,
    /** Null: a release with no bundle for the launcher. */
    val linux: Bundle? = null,
) {
    @Serializable
    data class Bundle(
        val path: String,
        val size: Long,
        val sha256: String,
        val signature: String,
        /** The image's number it needs ([Launcher.runtime]). */
        val minRuntime: Int = 0,
        /** A Mac's own number it needs, so a newer Java for one never asks anything of the other's owners. */
        val minMacRuntime: Int = 0,
        /** And a PC's. */
        val minWindowsRuntime: Int = 0,
    )
}
