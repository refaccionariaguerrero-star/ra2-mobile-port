package com.ra2mobile.port.update

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Consulta GitHub Releases del repositorio público `refaccionariaguerrero-star/ra2-mobile-port`,
 * compara la versión instalada y descarga/lanza la actualización del APK directamente en Android.
 */
object AppUpdater {

    private const val REPO_OWNER = "refaccionariaguerrero-star"
    private const val REPO_NAME = "ra2-mobile-port"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    fun getCurrentVersion(activity: Activity): String {
        return try {
            @Suppress("DEPRECATION")
            val pInfo = activity.packageManager.getPackageInfo(activity.packageName, 0)
            pInfo.versionName ?: "0.1.0"
        } catch (_: Exception) {
            "0.1.0"
        }
    }

    fun checkForUpdate(activity: Activity, silent: Boolean = false, onStatus: (String) -> Unit) {
        if (!silent) onStatus("Buscando actualizaciones...")
        Thread {
            try {
                val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 10000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "RA2MobilePort-Android")
                }

                val code = conn.responseCode
                if (code != 200) {
                    if (!silent) {
                        activity.runOnUiThread { onStatus("No se pudo comprobar (HTTP $code)") }
                    }
                    return@Thread
                }

                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val latestTag = json.optString("tag_name", "").trim()
                val releaseNotes = json.optString("body", "Nueva versión disponible.")
                val assets = json.optJSONArray("assets")

                var apkUrl: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "")
                            break
                        }
                    }
                }

                val currentVer = normalizeVersion(getCurrentVersion(activity))
                val remoteVer = normalizeVersion(latestTag)

                activity.runOnUiThread {
                    if (apkUrl.isNullOrBlank()) {
                        if (!silent) onStatus("No hay APK publicado aún.")
                    } else if (isNewer(remoteVer, currentVer)) {
                        onStatus("¡Nueva versión $latestTag disponible!")
                        showUpdateDialog(activity, latestTag, releaseNotes, apkUrl, onStatus)
                    } else if (!silent) {
                        onStatus("Ya tienes la última versión (v$currentVer).")
                        Toast.makeText(activity, "Tu app ya está actualizada (v$currentVer)", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                if (!silent) {
                    activity.runOnUiThread {
                        onStatus("Error de conexión: ${e.message ?: "sin internet"}")
                    }
                }
            }
        }.start()
    }

    private fun showUpdateDialog(
        activity: Activity,
        tag: String,
        notes: String,
        apkUrl: String,
        onStatus: (String) -> Unit
    ) {
        AlertDialog.Builder(activity)
            .setTitle("Actualización disponible ($tag)")
            .setMessage(notes.ifBlank { "¿Deseas descargar e instalar la nueva versión?" })
            .setPositiveButton("Descargar e instalar") { _, _ ->
                downloadAndInstall(activity, apkUrl, onStatus)
            }
            .setNegativeButton("Luego", null)
            .show()
    }

    private fun downloadAndInstall(
        activity: Activity,
        apkUrl: String,
        onStatus: (String) -> Unit
    ) {
        // Verificar permiso para instalar APKs desde esta app (Android 8+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            onStatus("Activa 'Instalar apps desconocidas' y vuelve a intentar.")
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(permIntent)
            return
        }

        onStatus("Descargando APK...")
        Thread {
            try {
                val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(updatesDir, "update.apk")

                val conn = (URL(apkUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "RA2MobilePort-Android")
                }

                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buf = ByteArray(8192)
                        var downloaded = 0L
                        var lastPct = -1
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (total > 0) {
                                val pct = ((downloaded * 100) / total).toInt()
                                if (pct != lastPct && pct % 5 == 0) {
                                    lastPct = pct
                                    activity.runOnUiThread { onStatus("Descargando... $pct%") }
                                }
                            }
                        }
                    }
                }

                activity.runOnUiThread {
                    onStatus("Abriendo instalador...")
                    val installIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(ApkFileProvider.APK_URI, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(installIntent)
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    onStatus("Error al descargar: ${e.message ?: "fallo de red"}")
                }
            }
        }.start()
    }

    private fun normalizeVersion(v: String): String =
        v.trim().removePrefix("v").removePrefix("V")

    private fun isNewer(remote: String, current: String): Boolean {
        val rParts = remote.split(".").mapNotNull { it.toIntOrNull() }
        val cParts = current.split(".").mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val cv = cParts.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}

