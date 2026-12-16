package ru.primekey

import android.app.PendingIntent
import android.content.*
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.net.URL

object Updater {
    @Volatile private var busy = false

    /** Тихая проверка раз в 6 часов, когда клавиатура скрыта */
    fun auto(c: Context) {
        val p = c.getSharedPreferences("s", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT < 31 || !c.packageManager.canRequestPackageInstalls()) return
        if (System.currentTimeMillis() - p.getLong("checked", 0) < 6 * 3600_000L) return
        p.edit().putLong("checked", System.currentTimeMillis()).apply()
        check(c, false)
    }

    fun check(context: Context, verbose: Boolean) {
        val c = context.applicationContext
        fun say(s: String) { if (verbose) Handler(Looper.getMainLooper()).post { Toast.makeText(c, s, Toast.LENGTH_LONG).show() } }
        if (busy || BuildConfig.REPO.isEmpty()) return
        busy = true
        Thread {
            try {
                val json = JSONObject(URL("https://api.github.com/repos/${BuildConfig.REPO}/releases/latest").readText())
                val code = json.getString("tag_name").removePrefix("v").toInt()
                if (code <= BuildConfig.VERSION_CODE) say("Установлена последняя версия")
                else {
                    say("Скачиваю 1.$code…")
                    install(c, json.getJSONArray("assets").getJSONObject(0).getString("browser_download_url"))
                }
            } catch (e: Exception) { say("Ошибка обновления: ${e.message}") }
            busy = false
        }.start()
    }

    private fun install(c: Context, url: String) {
        val installer = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("apk", 0, -1).use { out ->
                URL(url).openStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, InstallReceiver::class.java), flags).intentSender)
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
