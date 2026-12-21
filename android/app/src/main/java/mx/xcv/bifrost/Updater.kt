package mx.xcv.bifrost

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * In-app updates from the public GitHub repo's releases (1.10.0).
 *
 * Channels, DroidDeck-style:
 * - Stable: the latest non-prerelease release.
 * - Tests: prereleases. CI publishes one per pull request with tag
 *   "pr-<number>" (manual CI runs use "ci-<run>"); the release body
 *   carries machine-readable markers (versionCode / versionName /
 *   commit) written by the workflow.
 *
 * Downloads land in the cache, are SHA-256-verified against the digest
 * GitHub reports for the asset, and are handed to the system installer
 * through UpdateProvider. Android itself enforces the signature match
 * with the installed app and asks the user to confirm the install.
 */
object Updater {

    private const val RELEASES_URL =
        "https://api.github.com/repos/LuisAnaya/bifrost/releases?per_page=30"
    private const val PREFS = "bifrost-updater"
    private const val KEY_CHANNEL = "channel"
    private const val KEY_NOTIFIED_TAG = "notified_tag"
    private const val KEY_LAST_CHECK = "last_check_at"

    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_TESTS = "tests"

    data class Build(
        val tag: String,
        val name: String,
        val prerelease: Boolean,
        val body: String,
        val assetName: String,
        val assetUrl: String,
        val assetSize: Long,
        val assetDigest: String?,
        val versionCode: Int?,
        val versionName: String?
    ) {
        /** PR number for pr-<n> tags, else null. */
        val prNumber: Int? =
            Regex("^pr-(\\d+)$").find(tag)?.groupValues?.get(1)?.toIntOrNull()

        fun sizeText(): String {
            val mb = assetSize / 1_000_000.0
            return if (mb >= 1) String.format("%.1f MB", mb)
            else "${assetSize / 1_000} KB"
        }
    }

    fun channel(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CHANNEL, CHANNEL_STABLE) ?: CHANNEL_STABLE

    fun setChannel(context: Context, channel: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CHANNEL, channel).apply()
    }

    fun installedVersionCode(context: Context): Int = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode
    } catch (e: Exception) {
        0
    }

    fun installedVersionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    fun canInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                )
            )
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
            } catch (e2: Exception) {
                // No settings screen: the caller logs it.
            }
        }
    }

    /** True when [build] can replace the installed app (newer or same). */
    fun isInstallable(build: Build, context: Context): Boolean {
        val installed = installedVersionCode(context)
        val vc = build.versionCode
        if (vc != null) return vc >= installed
        val name = build.versionName ?: return false
        return compareVersions(name, installedVersionName(context)) >= 0
    }

    /** True when [build] is strictly newer than the installed app. */
    fun isNewer(build: Build, context: Context): Boolean {
        val installed = installedVersionCode(context)
        val vc = build.versionCode
        if (vc != null) return vc > installed
        val name = build.versionName ?: return false
        return compareVersions(name, installedVersionName(context)) > 0
    }

    /**
     * True when the installed app is strictly newer than [build]: the
     * shape of a test build sitting ahead of the stable line. Mirrors
     * isNewer's dual comparison, because a curated release's notes
     * may lack the versionCode marker (then the version name decides).
     */
    fun isAheadOf(build: Build, context: Context): Boolean {
        val vc = build.versionCode
        if (vc != null) return installedVersionCode(context) > vc
        val name = build.versionName ?: return false
        return compareVersions(installedVersionName(context), name) > 0
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.trimStart('v').split('.', '-').map { it.toIntOrNull() ?: 0 }
        val pb = b.trimStart('v').split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /**
     * Fetches the release list on a worker thread. The callback receives
     * the latest stable build (or null), the test builds (newest first),
     * and an error string when the fetch itself failed.
     */
    fun fetch(
        callback: (Build?, List<Build>, List<Build>, String?) -> Unit
    ) {
        thread(name = "bifrost-updater") {
            try {
                val conn = URL(RELEASES_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("User-Agent", "Bifrost-Updater")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                val text = conn.inputStream.bufferedReader().readText()
                // The releases API does not answer in publication order
                // (a newer build can arrive after older ones), so the
                // list is sorted here, newest first: versionCode when
                // both builds carry the marker, version name otherwise.
                // The sort is stable, so exact ties keep the API order.
                val builds = parseReleases(JSONArray(text))
                    .sortedWith { a, b ->
                        val ac = a.versionCode
                        val bc = b.versionCode
                        if (ac != null && bc != null && ac != bc) {
                            bc.compareTo(ac)
                        } else {
                            compareVersions(
                                b.versionName ?: "", a.versionName ?: ""
                            )
                        }
                    }
                val stables = builds.filter { !it.prerelease }
                val stable = stables.firstOrNull()
                val tests = builds.filter { it.prerelease }
                callback(stable, stables, tests, null)
            } catch (e: Exception) {
                callback(
                    null, emptyList(), emptyList(),
                    e.message ?: "network error"
                )
            }
        }
    }

    private fun parseReleases(array: JSONArray): List<Build> {
        val out = mutableListOf<Build>()
        for (i in 0 until array.length()) {
            val rel = array.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft")) continue
            val assets = rel.optJSONArray("assets") ?: continue
            var apk: JSONObject? = null
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                if (a.optString("name").endsWith(".apk")) {
                    apk = a
                    break
                }
            }
            val asset = apk ?: continue
            val body = rel.optString("body")
            val tag = rel.optString("tag_name")
            out.add(
                Build(
                    tag = tag,
                    name = rel.optString("name").ifBlank { tag },
                    prerelease = rel.optBoolean("prerelease"),
                    body = body,
                    assetName = asset.optString("name"),
                    assetUrl = asset.optString("browser_download_url"),
                    assetSize = asset.optLong("size"),
                    assetDigest = asset.optString("digest").ifBlank { null },
                    versionCode = Regex("(?m)^versionCode:\\s*(\\d+)")
                        .find(body)?.groupValues?.get(1)?.toIntOrNull(),
                    versionName = Regex("^v?(\\d+\\.\\d+\\.\\d+)")
                        .find(tag)?.groupValues?.get(1)
                        ?: Regex("(?m)^versionName:\\s*(\\S+)")
                            .find(body)?.groupValues?.get(1)
                )
            )
        }
        return out
    }

    /**
     * Downloads [build]'s APK on a worker thread, reporting progress as
     * a percentage, then verifies the SHA-256 against the digest GitHub
     * reported for the asset (when present). The callback receives the
     * verified file, or null plus an error string.
     */
    fun download(
        context: Context,
        build: Build,
        progress: (Int) -> Unit,
        done: (File?, String?) -> Unit
    ) {
        thread(name = "bifrost-updater-dl") {
            try {
                val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                // Only a plain file name and an https URL are
                // accepted from the release metadata.
                val assetName = File(build.assetName).name
                if (assetName.isBlank() ||
                    !build.assetUrl.startsWith("https://")
                ) {
                    done(null, "Refused: bad asset name or non-https URL.")
                    return@thread
                }
                val target = File(dir, assetName)
                val part = File(dir, assetName + ".part")
                val conn = URL(build.assetUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("User-Agent", "Bifrost-Updater")
                if (conn.responseCode !in 200..299) {
                    done(null, "Download failed (HTTP ${conn.responseCode}).")
                    return@thread
                }
                val total = if (build.assetSize > 0) build.assetSize
                else conn.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                conn.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var read = 0L
                        var lastPct = -1
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            read += n
                            if (total > 0) {
                                val pct = (read * 100 / total).toInt()
                                if (pct != lastPct) {
                                    lastPct = pct
                                    progress(pct)
                                }
                            }
                        }
                    }
                }
                val expected = build.assetDigest
                    ?.removePrefix("sha256:")?.lowercase()
                if (expected.isNullOrBlank()) {
                    part.delete()
                    done(
                        null,
                        "This release carries no checksum; " +
                            "download refused."
                    )
                    return@thread
                }
                if (expected != null) {
                    val actual = digest.digest()
                        .joinToString("") { "%02x".format(it) }
                    if (actual != expected) {
                        part.delete()
                        done(null, "Checksum mismatch, download discarded.")
                        return@thread
                    }
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.delete()
                    done(null, "Could not store the downloaded update.")
                    return@thread
                }
                done(target, null)
            } catch (e: Exception) {
                try {
                    File(
                        File(context.cacheDir, "updates"),
                        File(build.assetName).name + ".part"
                    ).delete()
                } catch (_: Exception) {
                    // Best-effort cleanup only.
                }
                done(null, e.message ?: "download failed")
            }
        }
    }

    /** Hands the verified APK to the system installer. */
    fun install(context: Context, file: File) {
        val uri = Uri.parse("content://${UpdateProvider.AUTHORITY}/${file.name}")
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /**
     * Opportunistic stable check (throttled to once every 6 hours):
     * posts the update notification once per release tag.
     */
    fun maybeNotify(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_CHECK, 0) < 6 * 60 * 60 * 1000L) return
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
        fetch { stable, _, _, error ->
            if (error != null || stable == null) return@fetch
            if (!isNewer(stable, context)) return@fetch
            if (prefs.getString(KEY_NOTIFIED_TAG, null) == stable.tag) return@fetch
            prefs.edit().putString(KEY_NOTIFIED_TAG, stable.tag).apply()
            Notifier.updateAvailable(
                context, stable.versionName ?: stable.tag
            )
        }
    }
}
