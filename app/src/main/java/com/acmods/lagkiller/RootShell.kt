package com.acmods.lagkiller

import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicLong

object RootShell {
    private const val TAG = "RootShell"

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")

    private val suBinaryCandidates = arrayOf(
        arrayOf("su"),
        arrayOf("/data/adb/magisk/magisk", "su"),
        arrayOf("/system/bin/su"),
        arrayOf("/system/xbin/su"),
        arrayOf("/sbin/su")
    )

    private val shellLock = Any()
    private var activeProcess: Process? = null
    private var shellWriter: BufferedWriter? = null
    private var shellReader: BufferedReader? = null
    private var activeSuCmd: Array<String>? = null
    private val cmdSeq = AtomicLong(0)

    @Volatile
    private var rootChecked = false

    @Volatile
    private var rootAvailable = false

    data class ExecResult(
        val success: Boolean,
        val output: String,
        val exitCode: Int = if (success) 0 else -1
    )

    fun isValidPackageName(pkg: String): Boolean {
        return pkg.isNotEmpty() && pkg.length <= 256 && SAFE_PKG_REGEX.matches(pkg)
    }

    fun getCachedRootStatus(): Boolean? {
        return if (rootChecked) rootAvailable else null
    }

    fun isRootAvailable(forceRecheck: Boolean = false): Boolean {
        if (!forceRecheck && rootChecked && activeProcess?.isAlive == true) {
            return rootAvailable
        }
        synchronized(shellLock) {
            if (!forceRecheck && rootChecked && rootAvailable && activeProcess?.isAlive == true) {
                return true
            }
            if (forceRecheck || activeProcess?.isAlive != true) {
                closeLocked()
                openShellLocked()
            }
            if (activeProcess?.isAlive == true) {
                val res = execOnLocked("id", allowRetry = false)
                rootAvailable = res.output.contains("uid=0")
                rootChecked = true
                if (!rootAvailable) {
                    closeLocked()
                }
                return rootAvailable
            }
            rootAvailable = false
            rootChecked = true
            return false
        }
    }

    private fun openShellLocked(): Boolean {
        val candidates = if (activeSuCmd != null) arrayOf(activeSuCmd!!) else suBinaryCandidates
        for (candidate in candidates) {
            try {
                val process = ProcessBuilder(*candidate)
                    .redirectErrorStream(true)
                    .start()
                val writer = BufferedWriter(OutputStreamWriter(process.outputStream))
                val reader = BufferedReader(InputStreamReader(process.inputStream))

                val token = "LKINIT_${cmdSeq.incrementAndGet()}"
                writer.write("id; echo ${token}:$?\n")
                writer.flush()

                var foundUid0 = false
                var gotMarker = false
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("$token:")) {
                        gotMarker = true
                        break
                    }
                    if (line.contains("uid=0")) {
                        foundUid0 = true
                    }
                }

                if (gotMarker && foundUid0 && process.isAlive) {
                    activeSuCmd = candidate
                    activeProcess = process
                    shellWriter = writer
                    shellReader = reader
                    rootAvailable = true
                    rootChecked = true
                    Log.i(TAG, "Persistent root shell opened via: ${candidate.joinToString(" ")}")
                    return true
                } else {
                    try { process.destroy() } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                // Try next candidate
            }
        }
        return false
    }

    private fun closeLocked() {
        try {
            shellWriter?.write("exit\n")
            shellWriter?.flush()
        } catch (_: Exception) {}
        try { shellWriter?.close() } catch (_: Exception) {}
        try { shellReader?.close() } catch (_: Exception) {}
        try { activeProcess?.destroy() } catch (_: Exception) {}
        shellWriter = null
        shellReader = null
        activeProcess = null
    }

    private fun execOnLocked(command: String, allowRetry: Boolean): ExecResult {
        if (activeProcess?.isAlive != true || shellWriter == null || shellReader == null) {
            if (!openShellLocked()) {
                return ExecResult(false, "تعذر فتح جلسة الروت (Root)", -1)
            }
        }

        val token = "LKEND_${cmdSeq.incrementAndGet()}"
        return try {
            val writer = shellWriter!!
            val reader = shellReader!!

            writer.write("$command\necho ${token}:$?\n")
            writer.flush()

            val sb = StringBuilder()
            var exitCode = -1
            while (true) {
                val line = reader.readLine() ?: throw IllegalStateException("Shell EOF")
                if (line.startsWith("$token:")) {
                    exitCode = line.substringAfter("$token:").trim().toIntOrNull() ?: 0
                    break
                }
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            }
            ExecResult(exitCode == 0, sb.toString().trim(), exitCode)
        } catch (e: Exception) {
            Log.w(TAG, "Persistent root shell hiccup on: $command", e)
            closeLocked()
            if (allowRetry) {
                if (openShellLocked()) {
                    execOnLocked(command, allowRetry = false)
                } else {
                    ExecResult(false, "انقطع اتصال الروت", -1)
                }
            } else {
                ExecResult(false, e.message ?: "خطأ في تنفيذ أمر الروت", -1)
            }
        }
    }

    fun execResult(command: String): ExecResult {
        synchronized(shellLock) {
            return execOnLocked(command, allowRetry = true)
        }
    }

    fun exec(command: String): String {
        return execResult(command).output
    }

    fun close() {
        synchronized(shellLock) {
            closeLocked()
        }
    }
}
