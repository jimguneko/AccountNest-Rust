package id.tuah.accountnest.rust

import android.os.Bundle
import android.util.Log
import androidx.activity.enableEdgeToEdge
import java.io.File

class MainActivity : TauriActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    // Terapkan hasil restore (pending-webview) SEBELUM super.onCreate
    // membuat WebView utama. Kalau app_webview diganti saat WebView
    // sudah jalan, Chromium bisa menimpa pref_store (peta nama profil
    // slot_<id> -> folder Profile N) dan sesi hasil restore hilang.
    applyPendingWebViewRestore()
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
  }

  private fun applyPendingWebViewRestore() {
    try {
      val dataDir = File(applicationInfo.dataDir)
      val pending = File(dataDir, "pending-webview")
      val flag = File(dataDir, "pending-webview.flag")
      if (!flag.exists() || !pending.isDirectory) return
      val target = File(dataDir, "app_webview")
      if (target.exists()) target.deleteRecursively()
      target.mkdirs()
      pending.listFiles()?.forEach { child ->
        val dest = File(target, child.name)
        if (child.isDirectory) child.copyRecursively(dest, overwrite = true)
        else child.copyTo(dest, overwrite = true)
      }
      pending.deleteRecursively()
      flag.delete()
      Log.i("AccountNest", "pending-webview diterapkan ke app_webview")
    } catch (e: Exception) {
      Log.e("AccountNest", "gagal menerapkan pending-webview: ${e.message}")
    }
  }
}
