package io.github.l0688.savegarage

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.zip.ZipInputStream

class MainActivity : Activity() {

    companion object {
        private const val TAG = "SaveGarage"
        private const val REQ_FILE = 4101
        private const val DEFAULT_LANG = "zh-CN"

        @Volatile private var enginePort = 0
        @Volatile private var engineError: String? = null
        @Volatile private var engineStarting = false

        /**
         * Upstream's web-edit upload screen (viewWebEdit) has no [data-found] box, so the result of a chosen file
         * (busy, an error, or a list of saves to pick) has nowhere to render; the page only redraws existing ones.
         * Adds one in front of the upload panel's message area whenever the DOM has none.
         */
        private val FOUND_HOST_JS = """
            (function(){
              if (window.__sgFoundHost) return;
              window.__sgFoundHost = 1;
              var pending = false;
              function ensure(){
                try{
                  if (document.querySelector('[data-found]')) return;
                  var msgs = document.querySelectorAll('[data-pick-msg]');
                  for (var i = 0; i < msgs.length; i++) {
                    var m = msgs[i], p = m.closest ? m.closest('section.panel') : null;
                    if (!p || !p.querySelector('input[type=file][data-local-open]')) continue;
                    var b = document.createElement('div');
                    b.className = 'fp-found';
                    b.setAttribute('data-found', '');
                    m.parentNode.insertBefore(b, m);
                    return;
                  }
                }catch(e){}
              }
              function schedule(){
                if (pending) return;
                pending = true;
                if (window.requestAnimationFrame) window.requestAnimationFrame(function(){ pending = false; ensure(); });
                else setTimeout(function(){ pending = false; ensure(); }, 0);
              }
              try{ new MutationObserver(schedule).observe(document, {childList: true, subtree: true}); }catch(e){}
              ensure();
            })();
        """.trimIndent()

        @Synchronized
        private fun claimStart(): Boolean {
            if (enginePort != 0 || engineStarting) return false
            engineStarting = true
            engineError = null
            return true
        }
    }

    private lateinit var web: WebView
    private lateinit var overlayView: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var retry: Button
    private val main = Handler(Looper.getMainLooper())
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var webConfigured = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        when {
            enginePort != 0 -> attachWebView()
            else -> startEngine()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi() {
        val rootLayout = FrameLayout(this)
        web = WebView(this).apply { setBackgroundColor(Color.WHITE) }
        rootLayout.addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        overlayView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        progress = ProgressBar(this)
        status = TextView(this).apply {
            text = getString(R.string.preparing)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#1F2328"))
            textSize = 16f
            setPadding(0, dp(20), 0, 0)
        }
        retry = Button(this).apply {
            text = getString(R.string.retry)
            visibility = View.GONE
            setOnClickListener {
                overlayView.visibility = View.VISIBLE
                showPreparing()
                startEngine()
            }
        }
        overlayView.addView(progress)
        overlayView.addView(status)
        overlayView.addView(retry, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        rootLayout.addView(overlayView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(rootLayout)
    }

    private fun showPreparing() {
        progress.visibility = View.VISIBLE
        retry.visibility = View.GONE
        status.text = getString(R.string.preparing)
    }

    private fun showError(message: String) {
        overlayView.visibility = View.VISIBLE
        progress.visibility = View.GONE
        retry.visibility = View.VISIBLE
        status.setTextIsSelectable(true)
        status.text = message
    }

    private fun startEngine() {
        if (!claimStart()) return
        if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
        Thread {
            try {
                val root = extractAssets()
                val data = File(filesDir, "savegarage-data").apply { mkdirs() }
                val port = freePort()
                val py = Python.getInstance()
                py.getModule("sg_boot").callAttr("start_thread", root.absolutePath, data.absolutePath, port)
                val detail = waitForServer(py, port, 120_000)
                if (detail != null) throw IllegalStateException(detail)
                enginePort = port
                engineStarting = false
                main.post { attachWebView() }
            } catch (t: Throwable) {
                Log.e(TAG, "engine start failed", t)
                val msg = getString(R.string.startup_failed, t.message ?: t.javaClass.simpleName)
                engineError = msg
                engineStarting = false
                main.post { showError(msg) }
            }
        }.start()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** Waits for the editor's local server. Returns null when it answers, else a description of what went wrong. */
    private fun waitForServer(py: Python, port: Int, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val err = try {
                py.getModule("sg_boot").callAttr("error").toString()
            } catch (_: Throwable) {
                ""
            }
            if (err.isNotBlank()) return getString(R.string.error_detail, err.take(4000))
            try {
                val con = URL("http://127.0.0.1:$port/api/state").openConnection() as HttpURLConnection
                con.connectTimeout = 1000
                con.readTimeout = 3000
                try {
                    if (con.responseCode == 200) return null
                } finally {
                    con.disconnect()
                }
            } catch (_: Exception) {
                // not up yet
            }
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                break
            }
        }
        return getString(R.string.server_timeout)
    }

    /** Unpacks assets/savegarage.zip (engine, ui, vendor) into filesDir; done once per app version + upstream commit. */
    private fun extractAssets(): File {
        val root = File(filesDir, "savegarage")
        val commit = try {
            assets.open("upstream-commit.txt").bufferedReader().use { it.readText().trim() }
        } catch (_: IOException) {
            "unknown"
        }
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) {
            "?"
        }
        val want = "$version:$commit"
        val stamp = File(root, ".stamp")
        if (stamp.isFile && stamp.readText().trim() == want && File(root, "engine/app.py").isFile) return root

        runOnUiThread { status.text = getString(R.string.preparing_first) }
        root.deleteRecursively()
        root.mkdirs()
        val prefix = root.canonicalPath + File.separator
        assets.open("savegarage.zip").use { raw ->
            ZipInputStream(BufferedInputStream(raw, 1 shl 16)).use { zip ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (name.isEmpty() || entry.isDirectory) continue
                    val out = File(root, name)
                    if (!out.canonicalPath.startsWith(prefix)) continue
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos ->
                        BufferedOutputStream(fos, 1 shl 16).use { bos ->
                            while (true) {
                                val n = zip.read(buf)
                                if (n <= 0) break
                                bos.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
        }
        stamp.writeText(want)
        return root
    }

    private fun configureWebView() {
        if (webConfigured) return
        webConfigured = true
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.addJavascriptInterface(SaveBridge(this), "SaveGarageAndroid")
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return try {
                    startActivityForResult(intent, REQ_FILE)
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    callback?.onReceiveValue(null)
                    Log.w(TAG, "file chooser failed", e)
                    false
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme ?: return false
                if (scheme == "http" || scheme == "https") {
                    if (uri.host == "127.0.0.1" || uri.host == "localhost") return false
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (e: Exception) {
                        Log.w(TAG, "cannot open $uri", e)
                    }
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                overlayView.visibility = View.GONE
                applyLanguageFallback()
                web.evaluateJavascript(FOUND_HOST_JS, null)
            }
        }
    }

    private fun attachWebView() {
        if (enginePort == 0) return
        configureWebView()
        installLanguageScript(enginePort)
        overlayView.visibility = View.VISIBLE
        showPreparing()
        status.text = getString(R.string.loading)
        web.loadUrl("http://127.0.0.1:$enginePort/")
    }

    /** First run defaults to Simplified Chinese; the saved choice in localStorage wins after that. */
    private fun installLanguageScript(port: Int) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        try {
            val js = "(function(){try{if(!localStorage.getItem('save-garage-language'))" +
                "localStorage.setItem('save-garage-language','$DEFAULT_LANG');}catch(e){}})();"
            WebViewCompat.addDocumentStartJavaScript(web, js, setOf("http://127.0.0.1:$port"))
        } catch (e: Exception) {
            Log.w(TAG, "document-start language script unavailable", e)
        }
    }

    private fun applyLanguageFallback() {
        val js = "(function(){try{if(!localStorage.getItem('save-garage-language')){" +
            "if(window.SGI18N&&window.SGI18N.setLang){window.SGI18N.setLang('$DEFAULT_LANG',true);}" +
            "else{localStorage.setItem('save-garage-language','$DEFAULT_LANG');location.reload();}" +
            "}}catch(e){}})();"
        web.evaluateJavascript(js, null)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE) {
            val cb = filePathCallback
            filePathCallback = null
            var results: Array<Uri>? = null
            if (resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                results = when {
                    clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
                    data.data != null -> arrayOf(data.data!!)
                    else -> null
                }
            }
            cb?.onReceiveValue(results)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        super.onDestroy()
    }
}
