package com.naya.hod

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// docs/FEATURES.md: 업데이트
object Updater {
    private const val LATEST = "https://api.github.com/repos/naya1228/HearOneDevice/releases/latest"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000

    class Release(val version: String, val apkUrl: String)

    @Volatile private var checked = false
    @Volatile private var cached: Release? = null

    fun check(ctx: Context, onResult: (Release?) -> Unit) {
        if (checked) {
            onResult(cached)
            return
        }
        val app = ctx.applicationContext
        val current = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: return onResult(null)
        thread {
            val found = runCatching {
                val body = withConnection(LATEST) { it.bufferedReader().use { r -> r.readText() } }
                val json = JSONObject(body)
                val version = json.getString("tag_name").removePrefix("v")
                val assets = json.getJSONArray("assets")
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.getString("name").endsWith(".apk") }
                    ?: return@runCatching null
                val url = apk.getString("browser_download_url")
                if (newer(version, current) && isHttpsUrl(url)) Release(version, url) else null
            }.getOrNull()
            cached = found
            checked = true
            onResult(found)
        }
    }

    fun install(ctx: Context, release: Release, onError: (String) -> Unit) {
        val app = ctx.applicationContext
        thread {
            var sessionId: Int? = null
            var committed = false
            val installer = app.packageManager.packageInstaller
            runCatching {
                require(isHttpsUrl(release.apkUrl)) { "HTTPS 주소만 허용됩니다" }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val id = installer.createSession(params)
                sessionId = id
                installer.openSession(id).use { session ->
                    withConnection(release.apkUrl) { input ->
                        session.openWrite("app.apk", 0, -1).use { out ->
                            input.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val result = PendingIntent.getBroadcast(app, 0, Intent(app, UpdateReceiver::class.java), flags)
                    session.commit(result.intentSender)
                    committed = true
                }
            }.onFailure { err ->
                if (!committed) sessionId?.let { runCatching { installer.abandonSession(it) } }
                onError(err.message ?: err.toString())
            }
        }
    }

    fun isHttpsUrl(url: String): Boolean = url.startsWith("https://", ignoreCase = true)

    private fun <T> withConnection(url: String, block: (InputStream) -> T): T {
        require(isHttpsUrl(url)) { "HTTPS 주소만 허용됩니다" }
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IllegalStateException("HTTPS가 아닌 주소로 이동함")
            }
            conn.inputStream.use(block)
        } finally {
            conn.disconnect()
        }
    }

    fun newer(a: String, b: String): Boolean {
        val x = a.split(".").map { it.toIntOrNull() ?: 0 }
        val y = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }
}
