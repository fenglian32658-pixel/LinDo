package do_.linux.lindo

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import do_.linux.lindo.core.diagnostics.DiagnosticCategory
import do_.linux.lindo.core.diagnostics.LinDoDiagnosticLogger

class LinDoApplication : Application() {
    private var mainProcess: Boolean = true

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // GeckoView spawns dedicated child and isolated processes (:tab_*, :isolatedTab_*, :gpu_*, :socket_*, :media).
        // Isolated processes cannot access app filesDir, and child processes must not double-init app log persistence.
        mainProcess = resolveIsMainProcess(base)
        if (!mainProcess) return

        LinDoDiagnosticLogger.configurePersistence(
            directory = java.io.File(filesDir, "logs"),
            platformInfo = "Android SDK ${Build.VERSION.SDK_INT} (${Build.MANUFACTURER} ${Build.MODEL})"
        )
        LinDoDiagnosticLogger.installUncaughtExceptionHandler()
        LinDoDiagnosticLogger.info(
            DiagnosticCategory.SYSTEM,
            "Startup",
            "Android process started (pid=${Process.myPid()})"
        )
    }

    override fun onCreate() {
        super.onCreate()
        if (!mainProcess) return
        runCatching {
            val pkgInfo = packageManager.getPackageInfo(packageName, 0)
            val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
            LinDoDiagnosticLogger.bindInstalledVersion(pkgInfo.versionName, installedCode)
        }
    }

    private fun resolveIsMainProcess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val procName = runCatching { Application.getProcessName() }.getOrNull()
            if (!procName.isNullOrBlank()) {
                return procName == context.packageName
            }
        }
        val procFromProcFs = runCatching {
            java.io.File("/proc/self/cmdline").readText(Charsets.UTF_8).trimEnd('\u0000').trim()
        }.getOrNull()
        if (!procFromProcFs.isNullOrBlank()) {
            return procFromProcFs == context.packageName
        }
        val myPid = Process.myPid()
        val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager }.getOrNull()
        val match = runCatching {
            am?.runningAppProcesses?.firstOrNull { it.pid == myPid }?.processName
        }.getOrNull()
        return match.isNullOrBlank() || match == context.packageName
    }
}
