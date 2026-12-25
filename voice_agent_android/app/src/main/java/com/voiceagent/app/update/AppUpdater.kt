package com.voiceagent.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionName: String,
    val tagName: String,
    val downloadUrl: String,
    val notes: String
)

enum class InstallOutcome {
    INSTALLER_LAUNCHED,
    NEED_INSTALL_PERMISSION
}

object VersionComparator {
    fun isNewer(remote: String, local: String): Boolean {
        val cleanRemote = remote.trim().removePrefix("v").substringBefore("-")
        val cleanLocal = local.trim().removePrefix("v").substringBefore("-")
        val rParts = cleanRemote.split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = cleanLocal.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}

object AppUpdater {
    const val REPO = "e30khan-a11y/Asis"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO/releases/latest"

    @Volatile
    var pendingApkFile: File? = null
        private set

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun checkForUpdate(currentVersionName: String): Result<UpdateInfo?> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(LATEST_RELEASE_API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "AuraVoiceAssist-Updater")
                    .get()
                    .build()

                client.newCall(req).execute().use { response ->
                    if (response.code == 404) {
                        return@withContext Result.failure(
                            IllegalStateException("No public release published yet on GitHub.")
                        )
                    }
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IllegalStateException("Update check failed (HTTP ${response.code}).")
                        )
                    }

                    val root = JSONObject(response.body?.string().orEmpty())
                    val tag = root.optString("tag_name", "").trim()
                    val remoteVersion = tag.removePrefix("v").trim()
                    if (remoteVersion.isEmpty() || !VersionComparator.isNewer(remoteVersion, currentVersionName)) {
                        return@withContext Result.success(null)
                    }

                    val assets = root.optJSONArray("assets")
                    var apkUrl = ""
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = asset.optString("browser_download_url", "")
                                break
                            }
                        }
                    }

                    if (apkUrl.isBlank()) {
                        return@withContext Result.failure(
                            IllegalStateException("Release $tag found, but no APK file is attached.")
                        )
                    }

                    Result.success(
                        UpdateInfo(
                            versionName = remoteVersion,
                            tagName = tag,
                            downloadUrl = apkUrl,
                            notes = root.optString("body", "").take(500)
                        )
                    )
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun downloadAndInstall(
        context: Context,
        info: UpdateInfo,
        onProgress: (percent: Int) -> Unit = {}
    ): Result<InstallOutcome> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(info.downloadUrl)
                .header("User-Agent", "VoiceAgent-Updater")
                .get()
                .build()

            val dir = File(context.cacheDir, "updates")
            if (!dir.exists()) dir.mkdirs()
            // Clean older cached APKs
            dir.listFiles()?.forEach { old ->
                if (old.name.endsWith(".apk")) old.delete()
            }
            val apkFile = File(dir, "AuraVoiceAssist-v${info.versionName}.apk")

            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("APK download failed (HTTP ${response.code}).")
                    )
                }
                val body = response.body ?: return@withContext Result.failure(
                    IllegalStateException("Empty APK download.")
                )
                val total = body.contentLength().coerceAtLeast(1L)
                var downloaded = 0L

                body.byteStream().use { input ->
                    apkFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(((downloaded * 100) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }

            if (apkFile.length() < 100_000L) {
                return@withContext Result.failure(
                    IllegalStateException("Downloaded APK appears incomplete (${apkFile.length()} bytes).")
                )
            }

            val outcome = withContext(Dispatchers.Main) {
                launchInstaller(context, apkFile)
            }
            Result.success(outcome)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun tryResumePendingInstall(context: Context): Boolean {
        val file = pendingApkFile ?: return false
        if (!file.exists()) {
            pendingApkFile = null
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            return false
        }
        pendingApkFile = null
        launchInstaller(context, file)
        return true
    }

    private fun launchInstaller(context: Context, apkFile: File): InstallOutcome {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            pendingApkFile = apkFile
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return InstallOutcome.NEED_INSTALL_PERMISSION
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return InstallOutcome.INSTALLER_LAUNCHED
    }
}
