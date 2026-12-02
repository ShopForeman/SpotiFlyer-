package com.shabinder.spotiflyer.utils

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.shabinder.common.core_components.preference_manager.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * FlyerPlus self-update, same scheme as RollScan: every push to main is built by GitHub Actions and
 * published as a Release tagged "build-N" (N = Actions run number = versionCode), always signed
 * with the same key, so a newer build installs over the old one and keeps settings and downloads.
 */
object SelfUpdate {
    private const val REPO = "ShopForeman/SpotiFlyer-"
    private const val AUTO_CHECK_EVERY_MS = 12L * 60 * 60 * 1000

    class Release(val build: Int, val apkUrl: String, val sizeBytes: Long, val notes: String)
    class UpdateException(message: String) : IOException(message)

    fun installedBuild(context: Context): Int {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt()
        else @Suppress("DEPRECATION") info.versionCode
    }

    private fun open(url: String, token: String, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "FlyerPlus-Android")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
        }

    /** Newest "build-N" release that has an APK (ignores any other releases on the repo). */
    suspend fun latest(token: String): Release = withContext(Dispatchers.IO) {
        val conn = open("https://api.github.com/repos/$REPO/releases?per_page=30", token, "application/vnd.github+json")
        try {
            when (conn.responseCode) {
                200 -> Unit
                401 -> throw UpdateException("GitHub rejected the token. Check it in Settings → App updates, or clear it.")
                403 -> throw UpdateException("GitHub is limiting requests right now. Try again later, or add a token.")
                404 -> throw UpdateException("Can't see FlyerPlus releases. If the project is private, add a read-only token.")
                else -> throw UpdateException("GitHub error ${conn.responseCode}")
            }
            val releases = JSONArray(conn.inputStream.bufferedReader().use { it.readText() })
            var best: Release? = null
            for (i in 0 until releases.length()) {
                val r = releases.getJSONObject(i)
                if (r.optBoolean("draft")) continue
                val build = r.optString("tag_name").removePrefix("build-").toIntOrNull() ?: continue
                if (!r.optString("tag_name").startsWith("build-")) continue
                val assets = r.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val a = assets.getJSONObject(j)
                    if (!a.optString("name").endsWith(".apk")) continue
                    if (best == null || build > best.build) {
                        // API asset URL works for public and private repos (with a token).
                        best = Release(build, a.getString("url"), a.optLong("size"), r.optString("body"))
                    }
                    break
                }
            }
            best ?: throw UpdateException("No FlyerPlus builds have been published yet.")
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads the APK into the app's cache, reporting progress 0..100. */
    suspend fun download(context: Context, release: Release, token: String, progress: (Int) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, "FlyerPlus-build-${release.build}.apk")
            var url = release.apkUrl
            var conn = open(url, token, "application/octet-stream").apply { instanceFollowRedirects = false }
            // GitHub redirects to its file storage; follow it without sending the token there.
            repeat(5) {
                if (conn.responseCode in 300..399) {
                    url = conn.getHeaderField("Location") ?: throw UpdateException("Download failed (bad redirect)")
                    conn.disconnect()
                    conn = open(url, "", "application/octet-stream").apply { instanceFollowRedirects = false }
                }
            }
            try {
                if (conn.responseCode != 200) throw UpdateException("Download failed (${conn.responseCode})")
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
                conn.inputStream.use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var last = -1
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != last) {
                                    last = pct
                                    withContext(Dispatchers.Main) { progress(pct) }
                                }
                            }
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
            file
        }

    private fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    private fun openInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Settings → App updates → "Check for updates". */
    fun checkNow(activity: ComponentActivity, token: String) = check(activity, token, quiet = false)

    /** On launch, at most twice a day; only speaks up when there is something new. */
    fun checkOnLaunch(activity: ComponentActivity) {
        val prefs = PreferenceManager.instance
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheck < AUTO_CHECK_EVERY_MS) return
        prefs.lastUpdateCheck = now
        check(activity, prefs.githubToken, quiet = true)
    }

    private fun toast(activity: ComponentActivity, text: String) =
        android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()

    private fun check(activity: ComponentActivity, token: String, quiet: Boolean) {
        activity.lifecycleScope.launch {
            if (!quiet) toast(activity, "Checking for updates…")
            val installed = installedBuild(activity)
            val release = try {
                latest(token)
            } catch (e: Exception) {
                if (!quiet) toast(activity, e.message ?: "Couldn't check for updates.")
                return@launch
            }
            if (release.build <= installed) {
                if (!quiet) toast(activity, "You have the latest version (build $installed).")
                return@launch
            }
            if (activity.isFinishing) return@launch
            AlertDialog.Builder(activity)
                .setTitle("FlyerPlus build ${release.build} is available")
                .setMessage(
                    "You have build $installed." +
                        (if (release.sizeBytes > 0) " Download size: ${release.sizeBytes / (1024 * 1024)} MB." else "") +
                        "\n\nYour settings and downloaded songs are kept."
                )
                .setPositiveButton("Update") { _, _ -> downloadAndInstall(activity, release, token) }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun downloadAndInstall(activity: ComponentActivity, release: Release, token: String) {
        if (!canInstall(activity)) {
            AlertDialog.Builder(activity)
                .setTitle("Allow FlyerPlus to install updates")
                .setMessage("Turn on \"Allow from this source\" on the next screen, then come back and tap Update again.")
                .setPositiveButton("Open setting") { _, _ -> openInstallPermission(activity) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            setPadding(48, 24, 48, 24)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Downloading build ${release.build}…")
            .setView(bar)
            .setCancelable(false)
            .show()
        activity.lifecycleScope.launch {
            try {
                val file = download(activity, release, token) { bar.progress = it }
                dialog.dismiss()
                install(activity, file)
            } catch (e: Exception) {
                dialog.dismiss()
                toast(activity, e.message ?: "Download failed.")
            }
        }
    }
}

/** Own FileProvider subclass so it can't clash with a library's FileProvider in the merged manifest. */
class UpdateFileProvider : FileProvider()
