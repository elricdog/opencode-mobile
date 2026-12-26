package ai.opencode.feature.settings

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.server.OpenCodeTransport
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import java.io.File

/** A newer Android release published on GitHub: its version and the APK to download. */
data class AppUpdate(val version: String, val downloadUrl: String)

/** Why an update check or download stopped. */
sealed class AppUpdateError : Exception("App update") {
    data object NoRelease : AppUpdateError()
    data object InstallPermissionNeeded : AppUpdateError()
    data class Failed(val detail: String?) : AppUpdateError()
}

/**
 * SMIOpenCode's own updater: reads the latest GitHub release of the Android app, offers it when its
 * version is newer than the running one, downloads the APK into the cache and hands it to Android's
 * installer. The install itself is always the system's confirmation dialog.
 */
class AppUpdaterClient(
    internal val check: suspend () -> AppUpdate?,
    internal val ensureInstallPermission: suspend () -> Boolean,
    internal val downloadAndInstall: suspend (update: AppUpdate, onProgress: suspend (Float) -> Unit) -> Unit,
) {
    companion object Key : DependencyKey<AppUpdaterClient> {
        /** The fork's public Android releases. */
        const val RELEASES_URL = "https://api.github.com/repos/elricdog/opencode-mobile/releases/latest"

        override val liveValue: AppUpdaterClient by lazy {
            val json = Json { ignoreUnknownKeys = true }
            AppUpdaterClient(
                check = {
                    val request = Request.Builder().url(RELEASES_URL).header("Accept", "application/vnd.github+json").build()
                    val body = withContext(Dispatchers.IO) { dependency(OpenCodeTransport).request.newCall(request).execute() }.use { it.body?.string().orEmpty() }
                    parseLatestRelease(body, AppVersion.current.version)?.let { update ->
                        AppUpdate(update.version, update.downloadUrl)
                    } ?: throw AppUpdateError.NoRelease
                },
                ensureInstallPermission = {
                    val context = dependency(AppContext)
                    if (context.packageManager.canRequestPackageInstalls()) true
                    else {
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                                .setData(Uri.parse("package:${context.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                        false
                    }
                },
                downloadAndInstall = { update, onProgress ->
                    val context = dependency(AppContext)
                    val directory = File(context.cacheDir, "updates").apply { mkdirs() }
                    val target = File(directory, "smio-pencode-${update.version}.apk")
                    if (target.exists()) target.delete()
                    val request = Request.Builder().url(update.downloadUrl).build()
                    withContext(Dispatchers.IO) { dependency(OpenCodeTransport).request.newCall(request).execute() }.use { response ->
                        if (!response.isSuccessful) throw AppUpdateError.Failed("HTTP ${response.code}")
                        val total = response.body?.contentLength() ?: -1L
                        var written = 0L
                        target.outputStream().use { out ->
                            response.body!!.byteStream().use { input ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                    written += read
                                    if (total > 0) onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updatefiles", target)
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
            )
        }

        override val testValue: AppUpdaterClient = AppUpdaterClient(
            check = { throw AppUpdateError.Failed(null) },
            ensureInstallPermission = { true },
            downloadAndInstall = { _, _ -> },
        )
    }
}

/** The latest release's newer version and APK URL, or null when it isn't newer than [current]. */
internal fun parseLatestRelease(body: String, current: String): AppUpdate? = runCatching {
    val root = Json.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
    val tag = (root["tag_name"] as? JsonPrimitive)?.content?.removePrefix("smio-android-v") ?: return@runCatching null
    if (compareVersions(tag, current) <= 0) return@runCatching null
    val assets = root["assets"] as? JsonArray ?: return@runCatching null
    val apk = assets.filterIsInstance<JsonObject>().firstOrNull { asset ->
        ((asset["name"] as? JsonPrimitive)?.content?.endsWith(".apk") == true)
    } ?: return@runCatching null
    val url = (apk["browser_download_url"] as? JsonPrimitive)?.content ?: return@runCatching null
    AppUpdate(tag, url)
}.getOrNull()

/** Component-wise numeric compare; anything non-numeric ties (0), so odd tags never offer an update. */
internal fun compareVersions(left: String, right: String): Int {
    val a = left.split('.').map { it.toIntOrNull() ?: return 0 }
    val b = right.split('.').map { it.toIntOrNull() ?: return 0 }
    for (index in 0 until maxOf(a.size, b.size)) {
        val difference = (a.getOrElse(index) { 0 }) - (b.getOrElse(index) { 0 })
        if (difference != 0) return difference
    }
    return 0
}
