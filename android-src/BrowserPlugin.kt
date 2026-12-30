package id.tuah.accountnest.rust

import android.app.Activity
import android.content.Intent
import android.webkit.CookieManager
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.Plugin

@InvokeArg
class OpenAccountArgs {
    var id: Long = 0
    var name: String = ""
    var url: String = ""
}

/**
 * Jembatan Rust -> Kotlin: membuka akun di BrowserActivity berprofil
 * slot_<id>, restart aplikasi sesudah restore, dan flush cookie
 * sebelum backup.
 */
@TauriPlugin
class BrowserPlugin(private val activity: Activity) : Plugin(activity) {

    @Command
    fun openAccount(invoke: Invoke) {
        try {
            val args = invoke.parseArgs(OpenAccountArgs::class.java)
            val intent = Intent(activity, BrowserActivity::class.java).apply {
                putExtra(BrowserActivity.EXTRA_ID, args.id)
                putExtra(BrowserActivity.EXTRA_NAME, args.name)
                putExtra(BrowserActivity.EXTRA_URL, args.url)
            }
            activity.startActivity(intent)
            invoke.resolve()
        } catch (e: Exception) {
            invoke.reject(e.message ?: "Gagal membuka akun")
        }
    }

    @Command
    fun restartApp(invoke: Invoke) {
        try {
            val intent = activity.packageManager
                .getLaunchIntentForPackage(activity.packageName)
            if (intent != null) {
                val restart = Intent.makeRestartActivityTask(intent.component)
                activity.startActivity(restart)
            }
            invoke.resolve()
            // Proses lama harus mati supaya MainActivity berikutnya
            // menerapkan pending-webview sebelum WebView apa pun dibuat.
            android.os.Process.killProcess(android.os.Process.myPid())
        } catch (e: Exception) {
            invoke.reject(e.message ?: "Gagal restart")
        }
    }

    @Command
    fun flushCookies(invoke: Invoke) {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
        invoke.resolve()
    }
}
