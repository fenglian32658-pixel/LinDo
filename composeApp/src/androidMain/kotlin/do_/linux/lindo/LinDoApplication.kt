package do_.linux.lindo

import android.app.Application
import android.content.Context
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger

class LinDoApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        LinDoDiagnosticLogger.configurePersistence(
            directory = java.io.File(filesDir, "logs"),
            platformInfo = "Android SDK ${android.os.Build.VERSION.SDK_INT} (${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})",
            loadAsync = true
        )
        LinDoDiagnosticLogger.installUncaughtExceptionHandler()
        LinDoDiagnosticLogger.info(DiagnosticCategory.SYSTEM, "Startup",
            "Android process started (pid=${android.os.Process.myPid()})")
    }

    override fun onCreate() {
        super.onCreate()
        // MUST run before any Activity / WebView / CookieManager / WebSettings call initializes Chromium.
        BrowserEnvironmentReset.applyDataDirectorySuffixOnAppStart(this)
        runCatching {
            val pkgInfo = packageManager.getPackageInfo(packageName, 0)
            val installedCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
            LinDoDiagnosticLogger.bindInstalledVersion(pkgInfo.versionName, installedCode)
        }
    }
}
