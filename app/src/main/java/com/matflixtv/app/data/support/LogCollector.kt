package com.matflixtv.app.data.support

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File

/**
 * Keeps this app's own log across restarts: a child `logcat --pid=<us>` writes 512 KB + 1 rotated file into files/logs.
 * logcat ends by itself when our pid is gone, so nothing is left running. Before each start the previous run's files are
 * folded into prev.log (capped), so we never depend on whether logcat appends or truncates an existing file.
 */
object LogCollector {
    private const val TAG = "LogCollector"
    private const val PREV_MAX = 512 * 1024

    private fun dir(c: Context) = File(c.filesDir, "logs")
    @Volatile private var logcat: java.lang.Process? = null

    /** On each return to the app. logcat can end while the app lives on (a tester's Shield, 20 Dec: 3 h not logged until
     *  a force close); a new one also takes what is still in the system's log buffer
     *  since (some lines then appear twice). Call off the main thread. */
    fun keepRunning(c: Context) {
        val p = logcat ?: return // not started (yet)
        if (runCatching { p.exitValue() }.isFailure) return // still running (isAlive needs API 26)
        Log.w(TAG, "Log capture had stopped: starting it again")
        start(c)
    }

    /** Call off the main thread. Never throws. */
    fun start(c: Context) {
        try {
            val d = dir(c).apply { mkdirs() }
            val prev = File(d, "prev.log")
            val old = listOf(File(d, "app.log.1"), File(d, "app.log")).filter { it.isFile }
            if (old.isNotEmpty()) {
                val all = (listOf(prev) + old).filter { it.isFile }.joinToString("") { it.readText() }
                prev.writeText(all.takeLast(PREV_MAX))
                old.forEach { it.delete() }
            }
            logcat = ProcessBuilder("logcat", "-v", "threadtime", "--pid=${Process.myPid()}", "-f", File(d, "app.log").path, "-r", "512", "-n", "1")
                .redirectErrorStream(true).apply { if (android.os.Build.VERSION.SDK_INT >= 26) redirectOutput(File("/dev/null")) }.start()
        } catch (e: Exception) {
            Log.w(TAG, "Log capture not started", e)
        }
    }

    /** Oldest first: earlier runs, the rotated file, the current file. */
    fun read(c: Context): Pair<String, String> {
        val d = dir(c)
        fun t(n: String) = runCatching { File(d, n).takeIf { it.isFile }?.readText() }.getOrNull().orEmpty()
        return t("prev.log") + t("app.log.1") to t("app.log")
    }
}
