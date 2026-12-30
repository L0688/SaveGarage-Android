package io.github.l0688.savegarage

import android.content.ContentValues
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/** Bridge for ui/android-shell.js: edited saves offered by the page end up in Download/SaveGarage. */
class SaveBridge(private val activity: MainActivity) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun saveBase64(name: String?, mime: String?, base64: String?) {
        val safe = safeName(name)
        val type = mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        Thread {
            try {
                val bytes = Base64.decode(base64 ?: "", Base64.DEFAULT)
                save(safe, type, ByteArrayInputStream(bytes))
                toast(activity.getString(R.string.saved_to, safe))
            } catch (t: Throwable) {
                Log.e(TAG, "saveBase64 failed", t)
                toast(activity.getString(R.string.save_failed, safe))
            }
        }.start()
    }

    @JavascriptInterface
    fun download(href: String?, name: String?) {
        if (href.isNullOrBlank()) {
            toast(activity.getString(R.string.save_failed, safeName(name)))
            return
        }
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val con = (URL(href).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15000
                    readTimeout = 120000
                    instanceFollowRedirects = true
                }
                conn = con
                val code = con.responseCode
                if (code !in 200..299) throw IOException("HTTP $code")
                val safe = safeName(dispositionName(con.getHeaderField("Content-Disposition")) ?: name)
                val type = con.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
                    ?: "application/octet-stream"
                con.inputStream.use { save(safe, type, it) }
                toast(activity.getString(R.string.saved_to, safe))
            } catch (t: Throwable) {
                Log.e(TAG, "download failed", t)
                toast(activity.getString(R.string.save_failed, safeName(name)))
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    /** The file name the server's Content-Disposition header gives; the page's download attribute is often a bare "download". */
    private fun dispositionName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val star = Regex("""filename\*\s*=\s*([^;]+)""").find(header)?.groupValues?.get(1)?.trim()?.trim('"')
        if (!star.isNullOrBlank()) {
            val encoded = star.substringAfter("''", "")
            if (encoded.isNotEmpty()) {
                try {
                    return URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8")
                } catch (_: Exception) {
                }
            }
        }
        val plain = Regex("""filename\s*=\s*(?:"([^"]*)"|([^;\s]+))""").find(header)
        val quoted = plain?.groupValues?.getOrNull(1)
        val bare = plain?.groupValues?.getOrNull(2)
        return quoted?.takeIf { it.isNotBlank() } ?: bare?.takeIf { it.isNotBlank() }
    }

    @JavascriptInterface
    fun saveFailed(name: String?) {
        toast(activity.getString(R.string.save_failed, safeName(name)))
    }

    private fun save(name: String, mime: String, input: InputStream) {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SaveGarage")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("cannot create Downloads entry")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("cannot open output stream")
            out.use { os ->
                BufferedOutputStream(os, 1 shl 16).use { bos ->
                    input.copyTo(bos, 1 shl 16)
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw t
        }
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(activity, text, Toast.LENGTH_LONG).show() }
    }

    private fun safeName(name: String?): String {
        var n = (name ?: "").substringAfterLast('/').substringAfterLast('\\')
        n = n.replace(Regex("[\\x00-\\x1f\\\\/:*?\"<>|]"), "_").trim().trimEnd('.')
        if (n.isEmpty()) n = "SaveGarage-save"
        if (n.length > 120) n = n.take(120)
        return n
    }

    companion object {
        private const val TAG = "SaveGarage"
    }
}
