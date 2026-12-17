package com.xeno.appcloner

import java.io.File

/**
 * Optional Root Mode (default OFF, user must enable + confirm).
 * Uses existing root only (KernelSU / Magisk / APatch) — never tries to
 * root the phone itself. Temporary (jailbreak/LKM) root is lost on restart.
 * Root is used only for clone install / clear-data / grant / force-stop and
 * reading APK paths. It never copies another app's private/login data.
 */
object RootManager {

    data class RootInfo(val available: Boolean, val manager: String, val detail: String)

    fun detect(): RootInfo {
        val managers = mutableListOf<String>()
        if (File("/data/adb/ksu").exists() || File("/data/adb/ksud").exists()) managers.add("KernelSU")
        if (File("/data/adb/magisk").exists()) managers.add("Magisk")
        if (File("/data/adb/ap").exists() || File("/data/adb/apatch").exists()) managers.add("APatch")
        val suPaths = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
        val su = suPaths.firstOrNull { File(it).exists() }
        return RootInfo(
            available = managers.isNotEmpty() || su != null,
            manager = managers.joinToString(" + ").ifEmpty { if (su != null) "su" else "নাই" },
            detail = if (su != null) "su: $su" else "su binary দেখা যায়নি (manager app-এ grant লাগতে পারে)"
        )
    }

    /** Runs a command via su. Returns (exitCode, output). */
    fun runSu(command: String, timeoutSec: Long = 60): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                try { proc.inputStream.bufferedReader().forEachLine { synchronized(out) { out.append(it).append('\n') } } }
                catch (e: Exception) {}
            }
            reader.start()
            val finished = proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) { proc.destroyForcibly(); return -1 to "Timeout: root permission দেওয়া হয়নি বা command আটকে গেছে" }
            reader.join(2000)
            proc.exitValue() to out.toString().trim()
        } catch (e: Exception) {
            -1 to (e.message ?: "su চলেনি")
        }
    }

    /** True only if su actually gives uid=0. Triggers the manager grant prompt. */
    fun checkRoot(): Pair<Boolean, String> {
        val (code, out) = runSu("id", 30)
        return (code == 0 && out.contains("uid=0")) to out
    }

    private fun q(path: String) = "'" + path.replace("'", "'\\''") + "'"

    /** APK paths (base + splits) via root `pm path`. */
    fun apkPaths(pkg: String): List<String> {
        val (code, out) = runSu("pm path ${q(pkg)}")
        if (code != 0) return emptyList()
        return out.lines().map { it.removePrefix("package:").trim() }.filter { it.endsWith(".apk") }
    }

    /** Copy an APK we cannot read normally into our folder via root. APK only, never app data. */
    fun copyApkViaRoot(src: String, dest: File): Boolean {
        dest.parentFile?.mkdirs()
        val (code, _) = runSu("cp ${q(src)} ${q(dest.absolutePath)} && chmod 644 ${q(dest.absolutePath)}")
        return code == 0 && dest.length() > 0
    }

    /** Install clone APK set via root pm (bypasses unknown-sources prompt). */
    fun installApks(apks: List<File>): Pair<Boolean, String> {
        if (apks.isEmpty()) return false to "APK নাই"
        // Stage in /data/local/tmp so system_server can read them
        val staged = mutableListOf<String>()
        for ((i, apk) in apks.withIndex()) {
            val tmp = "/data/local/tmp/xeno_clone_$i.apk"
            val (c, o) = runSu("cp ${q(apk.absolutePath)} ${q(tmp)} && chmod 644 ${q(tmp)}")
            if (c != 0) return false to "Stage হয়নি: $o"
            staged.add(tmp)
        }
        val cmd = if (staged.size == 1) "pm install -r -g ${q(staged[0])}"
                  else "pm install-multiple -r -g " + staged.joinToString(" ") { q(it) }
        val (code, out) = runSu(cmd, 300)
        runSu("rm -f " + staged.joinToString(" ") { q(it) })
        return (code == 0 && out.contains("Success", true)) to out
    }

    fun clearData(pkg: String): Pair<Boolean, String> {
        val (code, out) = runSu("pm clear ${q(pkg)}")
        return (code == 0 && out.contains("Success", true)) to out
    }

    fun forceStop(pkg: String): Pair<Boolean, String> {
        val (code, out) = runSu("am force-stop ${q(pkg)}")
        return (code == 0) to out
    }

    /** Grant every runtime permission the clone declares (best effort). */
    fun grantAllPermissions(pkg: String, permissions: List<String>): Pair<Int, Int> {
        var ok = 0
        for (perm in permissions) {
            val (code, _) = runSu("pm grant ${q(pkg)} ${q(perm)}", 15)
            if (code == 0) ok++
        }
        return ok to permissions.size
    }

    fun launch(pkg: String): Pair<Boolean, String> {
        val (code, out) = runSu("monkey -p ${q(pkg)} -c android.intent.category.LAUNCHER 1", 30)
        return (code == 0) to out
    }
}
