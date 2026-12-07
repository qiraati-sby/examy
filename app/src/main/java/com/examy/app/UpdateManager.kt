package com.examy.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Manages in-app update checking, mandatory update blocking, and safe browser download redirection.
 */
object UpdateManager {

    private const val GITHUB_REPO = "qiraati-sby/examy"
    private const val VERSION_JSON_URL =
        "https://raw.githubusercontent.com/$GITHUB_REPO/main/version.json"
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val FALLBACK_APK_URL =
        "https://github.com/$GITHUB_REPO/releases/latest/download/Examy-v3.apk"

    private const val PREFS_NAME = "examy_update_prefs"
    private const val KEY_PENDING_JSON = "pending_update_json"

    private var activeDialogRef: WeakReference<AlertDialog>? = null

    data class UpdateInfo(
        val versionCode: Long,
        val tagName: String,
        val versionName: String,
        val notes: String,
        val apkDownloadUrl: String,
        val apkFileName: String,
        val apkSize: Long
    ) {
        fun toJson(): String {
            return JSONObject().apply {
                put("versionCode", versionCode)
                put("tagName", tagName)
                put("versionName", versionName)
                put("notes", notes)
                put("apkDownloadUrl", apkDownloadUrl)
                put("apkFileName", apkFileName)
                put("apkSize", apkSize)
            }.toString()
        }

        companion object {
            fun fromJson(raw: String): UpdateInfo? {
                return try {
                    val obj = JSONObject(raw)
                    UpdateInfo(
                        versionCode = obj.optLong("versionCode", 0L),
                        tagName = obj.optString("tagName", ""),
                        versionName = obj.optString("versionName", ""),
                        notes = obj.optString("notes", ""),
                        apkDownloadUrl = obj.optString("apkDownloadUrl", FALLBACK_APK_URL),
                        apkFileName = obj.optString("apkFileName", "Examy-v3.apk"),
                        apkSize = obj.optLong("apkSize", 0L)
                    )
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    fun getAppVersionName(context: Context): String {
        return try {
            getPackageInfo(context).versionName ?: "1.0.5"
        } catch (_: Exception) {
            "1.0.5"
        }
    }

    fun getAppVersionCode(context: Context): Long {
        return try {
            PackageInfoCompat.getLongVersionCode(getPackageInfo(context))
        } catch (_: Exception) {
            0L
        }
    }

    private fun getPackageInfo(context: Context) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }

    fun isNewerUpdate(context: Context, info: UpdateInfo): Boolean {
        val currentCode = getAppVersionCode(context)
        val currentName = getAppVersionName(context).removePrefix("v").trim()
        val remoteName = info.versionName.removePrefix("v").trim()

        val newerByCode = info.versionCode > 0L && currentCode > 0L && info.versionCode > currentCode
        val newerByName = isVersionNewer(remoteName, currentName)
        return newerByCode || newerByName
    }

    fun savePendingUpdate(context: Context, info: UpdateInfo) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_JSON, info.toJson())
            .apply()
    }

    fun clearPendingUpdate(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_JSON)
            .apply()
    }

    fun getPendingUpdate(context: Context): UpdateInfo? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_JSON, null) ?: return null
        val info = UpdateInfo.fromJson(raw)
        if (info == null || !isNewerUpdate(context, info)) {
            clearPendingUpdate(context)
            return null
        }
        return info
    }

    /**
     * Checks for a newer version of Examy. If a newer version exists, enforces a blocking update popup.
     */
    fun checkForUpdate(activity: Activity, isManualCheck: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return

        // Show cached mandatory update immediately if already detected earlier
        getPendingUpdate(activity)?.let { cached ->
            showMandatoryUpdateDialog(activity, cached)
        }

        if (isManualCheck) {
            Toast.makeText(activity, "Memeriksa pembaruan rilis...", Toast.LENGTH_SHORT).show()
        }

        thread {
            val mainHandler = Handler(Looper.getMainLooper())
            try {
                val currentVersionName = getAppVersionName(activity)
                val info = fetchFromVersionManifest(timeoutMs = 8000) ?: fetchFromReleasesApi(timeoutMs = 8000)

                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post

                    if (info == null) {
                        if (isManualCheck) {
                            Toast.makeText(
                                activity,
                                "Tidak dapat terhubung ke server pembaruan. Pastikan koneksi internet aktif.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return@post
                    }

                    if (isNewerUpdate(activity, info) && info.apkDownloadUrl.isNotBlank()) {
                        savePendingUpdate(activity, info)
                        showMandatoryUpdateDialog(activity, info)
                    } else {
                        clearPendingUpdate(activity)
                        activeDialogRef?.get()?.let { dlg ->
                            if (dlg.isShowing) dlg.dismiss()
                        }
                        if (isManualCheck) {
                            Toast.makeText(
                                activity,
                                "Aplikasi sudah menggunakan versi terbaru (v$currentVersionName)",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            } catch (_: Exception) {
                mainHandler.post {
                    if (isManualCheck && !activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(
                            activity,
                            "Tidak dapat terhubung ke server pembaruan. Pastikan koneksi internet aktif.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    /**
     * Gatekeeper before entering or continuing into an exam.
     * Blocks entry with a mandatory update popup if an update is required.
     */
    fun ensureUpToDateBeforeExam(activity: Activity, onProceed: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return

        val cached = getPendingUpdate(activity)
        if (cached != null) {
            showMandatoryUpdateDialog(activity, cached)
            return
        }

        thread {
            val mainHandler = Handler(Looper.getMainLooper())
            val info = fetchFromVersionManifest(timeoutMs = 4000) ?: fetchFromReleasesApi(timeoutMs = 4000)

            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post

                if (info != null && isNewerUpdate(activity, info) && info.apkDownloadUrl.isNotBlank()) {
                    savePendingUpdate(activity, info)
                    showMandatoryUpdateDialog(activity, info)
                } else {
                    if (info != null) {
                        clearPendingUpdate(activity)
                    }
                    onProceed()
                }
            }
        }
    }

    private fun fetchFromVersionManifest(timeoutMs: Int = 8000): UpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnectionWithRedirects(VERSION_JSON_URL, timeoutMs)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val vCode = json.optLong("versionCode", 0L)
            val vName = json.optString("versionName", "").trim()
            val tag = json.optString("tagName", if (vName.isNotEmpty()) "v$vName" else "").trim()
            val url = json.optString("apkDownloadUrl", FALLBACK_APK_URL).trim()
            val fileName = json.optString("apkFileName", "Examy-v3.apk").trim()
            val notes = json.optString("notes", "").trim()
            if (vName.isBlank() && vCode <= 0L) return null
            UpdateInfo(
                versionCode = vCode,
                tagName = tag,
                versionName = vName,
                notes = notes,
                apkDownloadUrl = url,
                apkFileName = fileName,
                apkSize = 0L
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchFromReleasesApi(timeoutMs: Int = 8000): UpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnectionWithRedirects(RELEASES_API_URL, timeoutMs)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val responseStr = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(responseStr)
            val tagName = json.optString("tag_name", "").trim()
            val body = json.optString("body", "").trim()
            val assets = json.optJSONArray("assets")

            var downloadUrl = ""
            var apkName = "Examy-v3.apk"
            var apkSize = 0L

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        val url = asset.optString("browser_download_url", "")
                        val size = asset.optLong("size", 0L)
                        if (name.contains("v3", ignoreCase = true) || name == "Examy.apk" || downloadUrl.isBlank()) {
                            downloadUrl = url
                            apkName = name
                            apkSize = size
                        }
                    }
                }
            }

            if (tagName.isBlank() || downloadUrl.isBlank()) return null
            UpdateInfo(
                versionCode = 0L,
                tagName = tagName,
                versionName = tagName.removePrefix("v").trim(),
                notes = body,
                apkDownloadUrl = downloadUrl,
                apkFileName = apkName,
                apkSize = apkSize
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Compares semantic versions: returns true if remoteVer > localVer.
     */
    fun isVersionNewer(remoteVer: String, localVer: String): Boolean {
        val rParts = remoteVer.split(".").mapNotNull { it.toIntOrNull() }
        val lParts = localVer.split(".").mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    /**
     * Displays a non-dismissible mandatory update popup.
     * Students cannot skip or continue to exam questions until they update.
     */
    fun showMandatoryUpdateDialog(activity: Activity, info: UpdateInfo) {
        if (activity.isFinishing || activity.isDestroyed) return

        val existing = activeDialogRef?.get()
        if (existing != null && existing.isShowing) {
            return
        }

        val sizeLine = if (info.apkSize > 0) {
            "\nUkuran Berkas: ${String.format("%.2f MB", info.apkSize.toFloat() / (1024 * 1024))}"
        } else {
            ""
        }
        val notesLine = if (info.notes.isNotBlank() && !info.notes.contains("###")) {
            "\nPembaruan: ${info.notes}"
        } else {
            ""
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Wajib Pembaruan Aplikasi!")
            .setMessage(
                "Versi terbaru Examy (${info.tagName}) telah dirilis.$sizeLine$notesLine\n\n" +
                    "Anda WAJIB melakukan pembaruan sekarang. Jika tidak update, Anda tidak dapat melanjutkan pengerjaan soal ujian."
            )
            .setCancelable(false)
            .setPositiveButton("Update Sekarang", null)
            .setNegativeButton("Tutup Aplikasi") { _, _ ->
                activity.finishAffinity()
            }
            .create()

        dialog.setCanceledOnTouchOutside(false)
        dialog.show()

        // Keep dialog open even after clicking "Update Sekarang" so student cannot bypass it
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            openDownloadInBrowser(activity, info)
        }

        activeDialogRef = WeakReference(dialog)
    }

    /**
     * Safely opens direct APK download URL in browser without triggering high-risk package installer permissions.
     */
    fun openDownloadInBrowser(activity: Activity, info: UpdateInfo) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(info.apkDownloadUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            Toast.makeText(activity, "Membuka unduhan pembaruan...", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(activity, "Gagal membuka tautan unduh: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Opens an HTTP/HTTPS connection and follows redirects safely before returning the final response.
     */
    private fun openConnectionWithRedirects(initialUrl: String, timeoutMs: Int): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0
        while (redirects < 5) {
            val url = URL(currentUrl)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("User-Agent", "Examy-Android-App")
                setRequestProperty("Accept", "application/json")
            }

            val status = conn.responseCode
            if (status in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect location missing")
                }
                currentUrl = URL(url, location).toString()
                redirects++
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }
}
