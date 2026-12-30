package id.tuah.accountnest.rust

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Browser per akun: WebView terpisah dengan profil AndroidX WebKit
 * "slot_<id>" — profil yang sama dengan AccountNest v1.7, jadi sesi
 * login hasil restore backup v1.7 (app_webview + pref_store) terpakai.
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var profileName: String = ""
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        fileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        fileCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val slotId = intent.getLongExtra(EXTRA_ID, 0L)
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        profileName = "slot_$slotId"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val header = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#241D3F"))
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            val pad = (14 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            text = name
        }
        val backButton = android.widget.Button(this).apply {
            text = "← Kembali ke Daftar Akun"
            setBackgroundColor(Color.parseColor("#7C4DFF"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setOnClickListener { finish() }
        }
        webView = WebView(this)
        root.addView(backButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Pasang profil slot SEBELUM memuat halaman apa pun.
        var multiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        if (multiProfile) {
            try {
                ProfileStore.getInstance().getOrCreateProfile(profileName)
                WebViewCompat.setProfile(webView, profileName)
            } catch (e: Exception) {
                Log.e(TAG, "setProfile $profileName gagal: ${e.message}")
                multiProfile = false
            }
        }

        // Bukti profil terpasang: hitung cookie profil ini untuk URL akun
        // (hanya jumlah, nilai cookie tidak pernah ditampilkan/dicatat).
        var cookieCount = -1
        if (multiProfile) {
            try {
                val cookies = ProfileStore.getInstance()
                    .getProfile(profileName)?.cookieManager?.getCookie(url)
                cookieCount = cookies?.split(";")?.count { it.isNotBlank() } ?: 0
            } catch (_: Exception) {
            }
        }
        header.text = if (multiProfile) {
            "$name\nProfil: $profileName • Cookie sesi: $cookieCount"
        } else {
            "$name\nPERINGATAN: WebView perangkat belum mendukung profil terpisah (MULTI_PROFILE)"
        }
        Log.i(TAG, "open profile=$profileName multiProfile=$multiProfile cookies=$cookieCount")

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowContentAccess = true
        settings.allowFileAccess = false
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.setSupportZoom(true)
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(false)
        settings.mediaPlaybackRequiresUserGesture = false
        settings.userAgentString = settings.userAgentString + " AccountNest/1.7"
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            try {
                WebSettingsCompat.setSafeBrowsingEnabled(settings, true)
            } catch (_: Exception) {
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            try {
                WebSettingsCompat.setWebAuthenticationSupport(
                    settings,
                    WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_APP
                )
            } catch (_: Exception) {
            }
        }

        // Cookie pihak ketiga dibutuhkan banyak login (SSO) di WebView.
        try {
            if (multiProfile) {
                ProfileStore.getInstance().getProfile(profileName)?.cookieManager
                    ?.setAcceptThirdPartyCookies(webView, true)
            } else {
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
            }
        } catch (_: Exception) {
        }

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    filePicker.launch(arrayOf("*/*"))
                    true
                } catch (_: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        // Download manager: unduhan dari situs akun masuk folder Download
        // lewat DownloadManager Android, cookie sesi profil ikut terkirim.
        webView.setDownloadListener { dlUrl, userAgent, contentDisposition, mimeType, _ ->
            try {
                val fileName = android.webkit.URLUtil.guessFileName(dlUrl, contentDisposition, mimeType)
                val request = android.app.DownloadManager.Request(Uri.parse(dlUrl)).apply {
                    setMimeType(mimeType)
                    addRequestHeader("User-Agent", userAgent)
                    val cookies = try {
                        ProfileStore.getInstance().getProfile(profileName)?.cookieManager?.getCookie(dlUrl)
                    } catch (_: Exception) { null }
                    if (!cookies.isNullOrBlank()) addRequestHeader("Cookie", cookies)
                    setTitle(fileName)
                    setDescription("Mengunduh $fileName")
                    setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    setDestinationInExternalPublicDir(
                        android.os.Environment.DIRECTORY_DOWNLOADS, fileName
                    )
                }
                val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                dm.enqueue(request)
                android.widget.Toast.makeText(
                    this, "Mengunduh $fileName ke folder Download", android.widget.Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Log.e(TAG, "download gagal: ${e.message}")
                android.widget.Toast.makeText(
                    this, "Gagal mengunduh: ${e.message}", android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }

        // Unduhan blob:/data: dari halaman (tombol Unduh Muse) tidak bisa
        // lewat DownloadManager. Tangkap klik tautan unduh di JS, baca
        // isinya sebagai base64, simpan ke folder Download lewat jembatan.
        webView.addJavascriptInterface(BlobDownloader(), "AccountNestDownload")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                view?.evaluateJavascript(BLOB_HOOK_JS, null)
            }
        }

        if (url.isNotEmpty()) webView.loadUrl(url)
    }

    inner class BlobDownloader {
        @android.webkit.JavascriptInterface
        fun saveBase64(fileName: String, mimeType: String, base64: String) {
            Thread {
                try {
                    val safeName = fileName.replace(Regex("[^A-Za-z0-9._ -]"), "_")
                        .ifBlank { "unduhan" }
                    val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, safeName)
                        if (mimeType.isNotBlank()) {
                            put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
                        }
                        put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    ) ?: throw Exception("gagal membuat file unduhan")
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    runOnUiThread {
                        android.widget.Toast.makeText(
                            this@BrowserActivity,
                            "Terunduh: $safeName (folder Download)",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "simpan blob gagal: ${e.message}")
                    runOnUiThread {
                        android.widget.Toast.makeText(
                            this@BrowserActivity,
                            "Gagal mengunduh: ${e.message}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }
    }

    override fun onPause() {
        super.onPause()
        // Simpan cookie profil ke disk supaya sesi awet & ikut backup.
        try {
            ProfileStore.getInstance().getProfile(profileName)?.cookieManager?.flush()
        } catch (_: Exception) {
        }
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "extra_id"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_URL = "extra_url"
        private const val TAG = "AccountNest"
    }
}

private const val BLOB_HOOK_JS = """
(function(){
  if (window.__anBlobHook) return; window.__anBlobHook = true;
  document.addEventListener('click', function(e){
    var a = e.target.closest && e.target.closest('a[download], a[href^="blob:"], a[href^="data:"]');
    if (!a) return;
    var href = a.href || '';
    if (href.indexOf('blob:') !== 0 && href.indexOf('data:') !== 0) return;
    e.preventDefault(); e.stopPropagation();
    var name = a.getAttribute('download') || 'unduhan';
    fetch(href).then(function(r){ return r.blob(); }).then(function(b){
      var reader = new FileReader();
      reader.onload = function(){
        var result = String(reader.result || '');
        var base64 = result.substring(result.indexOf(',') + 1);
        window.AccountNestDownload.saveBase64(name, b.type || '', base64);
      };
      reader.readAsDataURL(b);
    }).catch(function(err){
      window.AccountNestDownload.saveBase64(name + '.gagal.txt', 'text/plain',
        btoa('Gagal membaca unduhan: ' + err));
    });
  }, true);
})();
"""
