package id.tuah.accountnest.rust

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Browser per akun: WebView terpisah dengan profil AndroidX WebKit
 * "slot_<id>" — profil yang sama dengan AccountNest v1.7, jadi sesi
 * login hasil restore backup v1.7 (app_webview + pref_store) terpakai.
 *
 * Unduhan: porting cara teruji v1.7 (Jimmy, 30 Des 2026 — blob masih
 * gagal + tidak ada pilihan Save as, sama seperti awal build awal).
 * - Patch URL.createObjectURL menyimpan blob, URL.revokeObjectURL
 *   ditahan, nama asli direkam dari File.name + atribut download anchor.
 *   (Hook klik lama gagal: situs langsung revoke sesaat setelah klik,
 *   blob sudah hilang saat fetch jalan.)
 * - Semua unduhan (blob/data/HTTP) tampilkan pemilih "Save as" sistem
 *   SAF ACTION_CREATE_DOCUMENT dulu: pilih folder + nama, baru ditulis.
 * - Blob dialirkan per potongan 1 MB lewat JavascriptInterface.
 * - HTTP diunduh dengan cookie sesi profil slot ini.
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

    // Unduhan tertunda — menunggu pengguna memilih lokasi + nama file
    // di pemilih "Save as" sistem (SAF), baru unduhan dimulai.
    private var pendingDownload: PendingDownload? = null

    private data class PendingDownload(
        val kind: Kind,
        val url: String,
        val userAgent: String,
        val cookie: String?,
        val mimeType: String,
        val fileName: String,
        val dataUrl: String? = null,
    ) {
        enum class Kind { HTTP, BLOB, DATA }
    }

    // Kontrak Save-as dengan MIME sesuai file (bukan octet-stream
    // bawaan CreateDocument() yang membuat SAF memotong nama bertitik
    // jadi .bin).
    private val createDocumentLauncher: ActivityResultLauncher<String> =
        registerForActivityResult(object :
            androidx.activity.result.contract.ActivityResultContract<String, Uri?>() {
            override fun createIntent(context: android.content.Context, input: String): Intent {
                val mime = mimeForFileName(input, pendingDownload?.mimeType)
                return Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_TITLE, input)
            }
            override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
                if (resultCode == RESULT_OK) intent?.data else null
        }) { uri -> onSaveLocationPicked(uri) }

    /** MIME dari ekstensi nama asli; fallback mime server, lalu octet-stream. */
    private fun mimeForFileName(name: String, serverMime: String?): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        val byExt = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        if (!byExt.isNullOrEmpty()) return byExt
        if (ext == "apk") return "application/vnd.android.package-archive"
        return serverMime?.takeIf { it.isNotEmpty() && it != "application/octet-stream" }
            ?: "application/octet-stream"
    }

    /**
     * Nama file unduhan yang menghormati titik. Prioritas:
     * Content-Disposition filename*= / filename= (utuh), lalu segmen
     * terakhir path URL, lalu guessFileName. Ekstensi hanya ditambah
     * bila nama belum punya ekstensi.
     */
    private fun resolveDownloadFileName(url: String, contentDisposition: String?,
                                        mimeType: String?): String {
        fun clean(raw: String): String {
            var n = raw.trim().trim('"', '\'')
            try { n = java.net.URLDecoder.decode(n, "UTF-8") } catch (_: Exception) {}
            n = n.substringAfterLast('/').substringAfterLast('\\')
            return n.replace(Regex("[\\/:*?\"<>|]"), "_").trim()
        }
        val cd = contentDisposition.orEmpty()
        val star = Regex("filename\\*\\s*=\\s*(?:UTF-8'')?([^;]+)", RegexOption.IGNORE_CASE)
            .find(cd)?.groupValues?.get(1)
        val plain = Regex("filename\\s*=\\s*(\"[^\"]+\"|[^;]+)", RegexOption.IGNORE_CASE)
            .find(cd)?.groupValues?.get(1)
        var name = clean(star ?: plain ?: "")
        if (name.isEmpty()) {
            val path = try { Uri.parse(url).lastPathSegment.orEmpty() } catch (_: Exception) { "" }
            if (path.contains('.')) name = clean(path)
        }
        if (name.isEmpty()) {
            // Untuk blob:/data: guessFileName menghasilkan nama UUID
            // .bin yang tidak berguna, jadi lewati dan biarkan fallback
            // "unduhan" + ekstensi MIME di bawah.
            val scheme = url.substringBefore(':', "").lowercase()
            if (url.isNotBlank() && scheme != "blob" && scheme != "data") {
                val guessed = try {
                    URLUtil.guessFileName(url, contentDisposition, mimeType)
                } catch (_: Exception) { "" }
                name = clean(guessed.orEmpty())
                if (name.lowercase().endsWith(".bin")) {
                    name = name.dropLast(4).trimEnd('.', ' ')
                }
            }
        }
        if (name.isEmpty() || name == "." || name == "..") name = "unduhan"
        if (name.startsWith(".")) name = "unduhan$name"
        if (!name.contains('.')) {
            val ext = MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(mimeType.orEmpty())
            if (!ext.isNullOrEmpty()) name = "$name.$ext"
        }
        return name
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

        // Jembatan JavaScript untuk streaming unduhan blob.
        webView.addJavascriptInterface(BlobDownloadBridge(), "AccountNestBlob")

        // Unduhan JANGAN dilempar ke DownloadManager / aplikasi luar:
        // blob: hanya hidup di memori WebView dan aplikasi luar tidak
        // punya sesi login slot ini. Tampilkan pemilih "Save as" dulu.
        webView.setDownloadListener { dlUrl, userAgent, contentDisposition, mimeType, _ ->
            downloadFile(dlUrl, userAgent, contentDisposition.orEmpty(), mimeType.orEmpty())
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: android.graphics.Bitmap?) {
                // Pasang sedini mungkin; flag per-dokumen mencegah dobel.
                view?.let { injectBlobPatch(it) }
            }
            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                // Penangkap blob: situs seperti muse.ai membuat blob
                // lalu langsung revokeObjectURL() sesaat setelah tombol
                // unduh diklik. Patch menyimpan blob + menahan revoke.
                view?.let { injectBlobPatch(it) }
            }
        }

        if (url.isNotEmpty()) webView.loadUrl(url)
    }

    /**
     * Unduh file dari WebView: TIDAK langsung mengunduh. Tampilkan
     * dulu pemilih "Save as" sistem (pilih folder + nama), baru
     * unduhan dimulai ke lokasi itu. Cookie dari profil slot ini.
     */
    private fun downloadFile(url: String, userAgent: String, contentDisposition: String, mimeType: String) {
        Log.i(TAG, "klik-unduh jenis=${url.substringBefore(':')} mime=$mimeType")
        if (url.startsWith("blob:")) {
            downloadBlobViaJs(url, contentDisposition, mimeType)
            return
        }
        if (url.startsWith("data:")) {
            val approx = url.substringAfter(",", "").length.toLong() * 3 / 4
            if (approx > MAX_BYTES) {
                Toast.makeText(this, "File melebihi batas unduhan 1 GB", Toast.LENGTH_LONG).show()
                return
            }
            askSaveLocation(
                PendingDownload(
                    PendingDownload.Kind.DATA, "", "", null, mimeType,
                    resolveDownloadFileName(url, contentDisposition, mimeType), url,
                ),
            )
            return
        }
        val fileName = resolveDownloadFileName(url, contentDisposition, mimeType)
        val cookie = try {
            ProfileStore.getInstance().getProfile(profileName)?.cookieManager?.getCookie(url)
                ?: CookieManager.getInstance().getCookie(url)
        } catch (_: Exception) {
            try { CookieManager.getInstance().getCookie(url) } catch (_: Exception) { null }
        }
        askSaveLocation(
            PendingDownload(PendingDownload.Kind.HTTP, url, userAgent, cookie, mimeType, fileName),
        )
    }

    /** Tampilkan pemilih "Save as" sistem untuk unduhan yang tertunda. */
    private fun askSaveLocation(pending: PendingDownload) {
        pendingDownload = pending
        try {
            createDocumentLauncher.launch(pending.fileName)
        } catch (e: Exception) {
            pendingDownload = null
            Toast.makeText(this, "Tidak bisa membuka pemilih penyimpanan: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Pengguna sudah memilih lokasi + nama file (atau membatalkan). */
    private fun onSaveLocationPicked(uri: Uri?) {
        val pending = pendingDownload ?: return
        if (uri == null) {
            pendingDownload = null
            Toast.makeText(this, "Unduhan dibatalkan", Toast.LENGTH_SHORT).show()
            return
        }
        val savedName = displayNameOf(uri) ?: pending.fileName
        Log.i(TAG, "lokasi-dipilih nama=$savedName jenis=${pending.kind}")
        Toast.makeText(this, "Mengunduh: $savedName", Toast.LENGTH_LONG).show()
        when (pending.kind) {
            PendingDownload.Kind.HTTP -> {
                pendingDownload = null
                Thread { downloadHttpToUri(pending, uri, savedName) }.start()
            }
            PendingDownload.Kind.DATA -> {
                pendingDownload = null
                Thread { writeDataUrlToUri(pending.dataUrl.orEmpty(), uri, savedName) }.start()
            }
            PendingDownload.Kind.BLOB -> {
                try {
                    val out = contentResolver.openOutputStream(uri, "wt")
                        ?: throw Exception("gagal membuka file tujuan")
                    blobOut = out
                    blobWritten = 0
                    blobTotal = -1
                    blobSavedName = savedName
                    blobActive = true
                    startBlobStream(pending.url)
                } catch (e: Exception) {
                    pendingDownload = null
                    Toast.makeText(this, "Unduhan gagal: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** HTTP: unduh dengan cookie sesi slot, alirkan ke URI pilihan. */
    private fun downloadHttpToUri(pending: PendingDownload, uri: Uri, savedName: String) {
        try {
            var current = pending.url
            var redirects = 0
            var conn: HttpURLConnection
            while (true) {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    if (pending.userAgent.isNotBlank()) setRequestProperty("User-Agent", pending.userAgent)
                    if (!pending.cookie.isNullOrBlank()) setRequestProperty("Cookie", pending.cookie)
                }
                val code = conn.responseCode
                if (code in 301..308 && code != 304) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank() || ++redirects > 10) throw Exception("redirect tidak valid (HTTP $code)")
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code !in 200..299) throw Exception("server menjawab HTTP $code")
                break
            }
            var written = 0L
            conn.inputStream.use { input ->
                val out = contentResolver.openOutputStream(uri, "wt")
                    ?: throw Exception("gagal membuka file tujuan")
                out.use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        if (written > MAX_BYTES) throw Exception("File melebihi batas unduhan 1 GB")
                        o.write(buf, 0, n)
                    }
                    o.flush()
                }
            }
            conn.disconnect()
            Log.i(TAG, "http-selesai nama=$savedName byte=$written")
            runOnUiThread {
                Toast.makeText(this, "Terunduh: $savedName ($written byte)", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "http gagal: ${e.message}")
            runOnUiThread {
                Toast.makeText(this, "Gagal mengunduh $savedName: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Decode data: URL per potongan base64 ke URI pilihan. */
    private fun writeDataUrlToUri(dataUrl: String, uri: Uri, savedName: String) {
        try {
            val header = dataUrl.substringBefore(",", "")
            val payload = dataUrl.substringAfter(",", "")
            val out = contentResolver.openOutputStream(uri, "wt")
                ?: throw Exception("gagal membuka file tujuan")
            var written = 0L
            out.use { o ->
                if (header.endsWith(";base64", ignoreCase = true)) {
                    var i = 0
                    val step = 4 * 1024 * 1024 // kelipatan 4 untuk base64
                    while (i < payload.length) {
                        val end = minOf(i + step, payload.length)
                        val bytes = Base64.decode(payload.substring(i, end), Base64.DEFAULT)
                        written += bytes.size
                        if (written > MAX_BYTES) throw Exception("File melebihi batas unduhan 1 GB")
                        o.write(bytes)
                        i = end
                    }
                } else {
                    val bytes = java.net.URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
                    written = bytes.size.toLong()
                    o.write(bytes)
                }
                o.flush()
            }
            Log.i(TAG, "data-selesai nama=$savedName byte=$written")
            runOnUiThread {
                Toast.makeText(this, "Terunduh: $savedName ($written byte)", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "data gagal: ${e.message}")
            runOnUiThread {
                Toast.makeText(this, "Gagal mengunduh $savedName: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Nama file yang dipilih pengguna di pemilih "Save as". */
    private fun displayNameOf(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Pasang penangkap blob di halaman — simpan setiap blob yang
     * dibuat URL.createObjectURL, tahan revokeObjectURL supaya blob
     * tetap hidup sampai unduhan selesai dibaca. Rekam NAMA ASLI dari
     * File.name dan atribut download anchor saat diklik, karena
     * DownloadListener tidak menerima nama itu.
     */
    private fun injectBlobPatch(view: WebView) {
        val js = "(function(){" +
            "if(window.__accountNestBlobPatched)return;" +
            "window.__accountNestBlobPatched=true;" +
            "window.__blobMap={};" +
            "window.__blobFileNames={};" +
            "var origCreate=URL.createObjectURL.bind(URL);" +
            "URL.createObjectURL=function(blob){" +
            "var url=origCreate(blob);" +
            "try{window.__blobMap[url]=blob;" +
            "if(blob&&blob.name){window.__blobFileNames[url]=blob.name;}" +
            "var keys=Object.keys(window.__blobMap);" +
            "if(keys.length>20){var old=keys[0];delete window.__blobMap[old];delete window.__blobFileNames[old];}}" +
            "catch(e){};" +
            "return url;};" +
            "URL.revokeObjectURL=function(url){};" +
            "var recordAnchor=function(a){" +
            "try{if(a&&a.download&&a.href){window.__blobFileNames[a.href]=a.download;}}catch(e){}};" +
            "var origClick=HTMLAnchorElement.prototype.click;" +
            "HTMLAnchorElement.prototype.click=function(){recordAnchor(this);return origClick.call(this);};" +
            "var origDispatch=HTMLAnchorElement.prototype.dispatchEvent;" +
            "HTMLAnchorElement.prototype.dispatchEvent=function(ev){" +
            "try{if(ev&&ev.type==='click'){recordAnchor(this);}}catch(e){};" +
            "return origDispatch.call(this,ev);};" +
            "document.addEventListener('click',function(e){" +
            "try{var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;" +
            "if(a)recordAnchor(a);}catch(err){}},true);" +
            "})();"
        view.evaluateJavascript(js, null)
    }

    /**
     * Unduh URL blob: tanyakan nama asli dulu ke JS (tanpa membaca
     * isi blob), tampilkan pemilih "Save as", baru setelah pengguna
     * memilih lokasi blob dialirkan per potongan 1 MB.
     */
    private fun downloadBlobViaJs(url: String, contentDisposition: String, mimeType: String) {
        val fallbackName = resolveDownloadFileName(url, contentDisposition, mimeType)
        val esc = { s: String -> s.replace("\\", "\\\\").replace("'", "\\'") }
        webView.evaluateJavascript(
            "(window.__blobFileNames&&window.__blobFileNames['${esc(url)}'])||''",
        ) { raw ->
            var name = raw?.trim().orEmpty()
            if (name.length >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
                name = name.substring(1, name.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            }
            if (name.isEmpty() || name == "null") name = fallbackName
            askSaveLocation(
                PendingDownload(PendingDownload.Kind.BLOB, url, "", null, mimeType, name),
            )
        }
    }

    // Keadaan streaming blob yang sedang berjalan.
    @Volatile private var blobActive = false
    @Volatile private var blobOut: OutputStream? = null
    @Volatile private var blobWritten = 0L
    @Volatile private var blobTotal = -1L
    @Volatile private var blobSavedName = ""

    /**
     * Alirkan blob ke file tujuan per potongan 1 MB. Bridge sinkron =
     * backpressure alami (JS menunggu tulisan selesai). Tiap potongan
     * membawa nomor urut + total; bridge mengembalikan false bila
     * gagal supaya JS berhenti. Batas 1 GB dicek sebelum mulai.
     */
    private fun startBlobStream(url: String) {
        val esc = { t: String -> t.replace("\\", "\\\\").replace("'", "\\'") }
        val js = "(function(){" +
            "var url='${esc(url)}';" +
            "var CHUNK=1048576;" +
            "var fail=function(m){window.AccountNestBlob.onBlobError(m);};" +
            "var stream=function(blob){" +
            "var total=blob.size;" +
            "if(!window.AccountNestBlob.onBlobBegin(total)){return;};" +
            "if(total===0){window.AccountNestBlob.onBlobDone();return;};" +
            "var index=0;" +
            "var next=function(){" +
            "if(index*CHUNK>=total){window.AccountNestBlob.onBlobDone();return;};" +
            "var slice=blob.slice(index*CHUNK,Math.min((index+1)*CHUNK,total));" +
            "var reader=new FileReader();" +
            "reader.onloadend=function(){if(!reader.result){fail('FileReader hasil kosong di potongan '+index);return;};" +
            "var ok=window.AccountNestBlob.onBlobChunk(index,total,reader.result);" +
            "if(!ok){return;};" +
            "index++;" +
            "if(index*CHUNK>=total){window.AccountNestBlob.onBlobDone();}else{next();}};" +
            "reader.onerror=function(){fail('FileReader gagal membaca blob')};" +
            "reader.readAsDataURL(slice);};" +
            "next();};" +
            "if(window.__blobMap&&window.__blobMap[url]){" +
            "var b=window.__blobMap[url];delete window.__blobMap[url];stream(b);}" +
            "else{fetch(url).then(function(r){return r.blob();}).then(stream)" +
            ".catch(function(e){fail(e.message);});}" +
            "})();"
        webView.evaluateJavascript(js, null)
        // Watchdog: 45 detik tanpa potongan baru = gagal dengan alasan
        // jelas, bukan diam.
        val watchdog = Handler(Looper.getMainLooper())
        var lastSeen = -1L
        lateinit var check: Runnable
        check = Runnable {
            if (blobActive) {
                if (blobWritten == lastSeen) {
                    Log.e(TAG, "blob-macet tertulis=$blobWritten total=$blobTotal")
                    BlobDownloadBridge().onBlobError(
                        "Blob berhenti mengalir di $blobWritten dari $blobTotal byte (45 detik tanpa data)")
                } else {
                    lastSeen = blobWritten
                    watchdog.postDelayed(check, 45_000)
                }
            }
        }
        watchdog.postDelayed(check, 45_000)
    }

    /** Jembatan JavaScript untuk streaming unduhan blob. */
    private inner class BlobDownloadBridge {
        @JavascriptInterface
        fun onBlobBegin(total: Long): Boolean {
            if (!blobActive) return false
            Log.i(TAG, "blob-mulai ukuran=$total nama=$blobSavedName")
            if (total > MAX_BYTES) {
                onBlobError("File ${total / (1024 * 1024)} MB melebihi batas unduhan 1 GB")
                return false
            }
            blobTotal = total
            return true
        }

        /** Satu potongan 1 MB — tulis ke file tujuan, false bila berhenti. */
        @JavascriptInterface
        fun onBlobChunk(index: Int, total: Long, dataUrl: String): Boolean {
            if (!blobActive) return false
            val out = blobOut ?: return false
            return try {
                val bytes = Base64.decode(dataUrl.substringAfter(",", ""), Base64.DEFAULT)
                synchronized(out) {
                    out.write(bytes)
                    blobWritten += bytes.size
                    if (blobWritten > MAX_BYTES) {
                        throw Exception("File melebihi batas unduhan 1 GB")
                    }
                }
                true
            } catch (e: Exception) {
                finishBlob(ok = false, error = e.message ?: "gagal menulis potongan file")
                false
            }
        }

        @JavascriptInterface
        fun onBlobDone() {
            if (!blobActive) return
            if (blobTotal > 0 && blobWritten != blobTotal) {
                finishBlob(ok = false,
                    error = "Unduhan blob tidak lengkap: $blobWritten dari $blobTotal byte")
            } else {
                finishBlob(ok = true, error = null)
            }
        }

        @JavascriptInterface
        fun onBlobError(message: String) {
            if (!blobActive) return
            finishBlob(ok = false, error = message)
        }

        private fun finishBlob(ok: Boolean, error: String?) {
            val written = blobWritten
            val total = blobTotal
            val savedName = blobSavedName
            blobActive = false
            try { blobOut?.flush(); blobOut?.close() } catch (_: Exception) {}
            blobOut = null
            pendingDownload = null
            Log.i(TAG, if (ok) "blob-selesai nama=$savedName tertulis=$written total=$total"
                       else "blob-gagal nama=$savedName tertulis=$written total=$total error=$error")
            runOnUiThread {
                if (ok) {
                    Toast.makeText(this@BrowserActivity,
                        "Terunduh: $savedName ($written byte)", Toast.LENGTH_LONG).show()
                } else if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@BrowserActivity,
                        "Gagal mengunduh $savedName: $error", Toast.LENGTH_LONG).show()
                }
            }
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
        private const val MAX_BYTES = 1024L * 1024 * 1024
    }
}
