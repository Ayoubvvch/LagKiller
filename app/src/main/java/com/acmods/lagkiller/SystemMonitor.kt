package com.acmods.lagkiller

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.round

class SystemMonitor(private val context: Context) {

    private val packageManager: PackageManager = context.packageManager
    private val prefs = context.getSharedPreferences("lagkiller_prefs", Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, "apps_metadata_cache.json")
    private val lastStatsFile = File(context.filesDir, "last_system_stats.json")

    private val defaultCandidatePins = listOf(
        "com.whatsapp.w4b"
    )

    private val coreProtectedPackages = mutableSetOf(
        "android",
        "com.android.systemui",
        "com.android.launcher3",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.providers.telephony",
        "com.android.dialer",
        "com.google.android.inputmethod.latin",
        "com.android.inputmethod.latin",
        "com.topjohnwu.magisk",
        "io.github.a13e300.ksuwebui",
        "bin.mt.termex",
        "com.termux",
        "com.acmods.lagkiller"
    )

    data class CachedAppMeta(
        val pkg: String,
        val name: String,
        val isSystem: Boolean,
        val isProtected: Boolean
    )

    private val cachedApps = mutableListOf<CachedAppMeta>()
    @Volatile
    private var isAppListCached = false

    init {
        try {
            val defaultIme = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )
            if (!defaultIme.isNullOrEmpty()) {
                coreProtectedPackages.add(defaultIme.substringBefore("/"))
            }
        } catch (_: Exception) {}
        loadDiskCache()
    }

    private fun getInstalledFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_DISABLED_COMPONENTS
        } else {
            0
        }
    }

    private fun round1(value: Double): Double = round(value * 10.0) / 10.0

    private fun loadDiskCache() {
        if (!cacheFile.exists()) return
        try {
            val array = JSONArray(cacheFile.readText())
            synchronized(cachedApps) {
                cachedApps.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    cachedApps.add(
                        CachedAppMeta(
                            obj.getString("pkg"),
                            obj.getString("name"),
                            obj.getBoolean("isSystem"),
                            obj.getBoolean("isProtected")
                        )
                    )
                }
                isAppListCached = cachedApps.isNotEmpty()
            }
        } catch (_: Exception) {
            isAppListCached = false
        }
    }

    private fun saveDiskCache(list: List<CachedAppMeta>) {
        try {
            val array = JSONArray()
            for (app in list) {
                array.put(JSONObject().apply {
                    put("pkg", app.pkg)
                    put("name", app.name)
                    put("isSystem", app.isSystem)
                    put("isProtected", app.isProtected)
                })
            }
            cacheFile.writeText(array.toString())
        } catch (_: Exception) {}
    }

    /**
     * Manages user-pinned apps (99% instant workflow zone).
     * Automatically seeds WhatsApp Business (com.whatsapp.w4b) on first launch if installed.
     */
    fun getPinnedPackages(): List<String> {
        val initialized = prefs.getBoolean("pinned_initialized", false)
        if (!initialized) {
            val initial = mutableListOf<String>()
            for (pkg in defaultCandidatePins) {
                if (isPackageInstalled(pkg)) {
                    initial.add(pkg)
                }
            }
            savePinnedPackages(initial)
            prefs.edit().putBoolean("pinned_initialized", true).apply()
            return initial
        }
        val raw = prefs.getString("pinned_packages", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val p = arr.optString(i, "").trim()
                if (p.isNotEmpty() && !list.contains(p)) list.add(p)
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun savePinnedPackages(pkgs: List<String>) {
        val arr = JSONArray()
        pkgs.distinct().forEach { if (it.isNotBlank()) arr.put(it) }
        prefs.edit()
            .putString("pinned_packages", arr.toString())
            .putBoolean("pinned_initialized", true)
            .apply()
    }

    fun togglePin(pkg: String): List<String> {
        val current = getPinnedPackages().toMutableList()
        if (current.contains(pkg)) {
            current.remove(pkg)
        } else {
            current.add(0, pkg)
        }
        savePinnedPackages(current)
        return current
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return try {
            packageManager.getApplicationInfo(pkg, getInstalledFlags())
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Ultra-fast (< 2ms) in-process check for ONLY the pinned apps.
     * ZERO root shell, ZERO top/ps, ZERO full-device scan!
     */
    fun getPinnedAppsLiveStatus(): JSONArray {
        val pinned = getPinnedPackages()
        val result = JSONArray()
        val flags = getInstalledFlags()

        for (pkg in pinned) {
            val obj = JSONObject()
            obj.put("pkg", pkg)
            try {
                val info = packageManager.getApplicationInfo(pkg, flags)
                val cachedName = synchronized(cachedApps) {
                    cachedApps.firstOrNull { it.pkg == pkg }?.name
                }
                val label = cachedName ?: try {
                    info.loadLabel(packageManager).toString()
                } catch (_: Exception) {
                    pkg
                }
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isDisabled = !info.enabled
                val isSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        packageManager.isPackageSuspended(pkg)
                    } catch (_: Exception) {
                        (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
                    }
                } else {
                    false
                }

                obj.put("name", label)
                obj.put("installed", true)
                obj.put("isDisabled", isDisabled)
                obj.put("isSuspended", isSuspended)
                obj.put("isSystem", isSystem)
                obj.put("isProtected", coreProtectedPackages.contains(pkg))
            } catch (_: Exception) {
                obj.put("name", pkg)
                obj.put("installed", false)
                obj.put("isDisabled", false)
                obj.put("isSuspended", false)
                obj.put("isSystem", false)
                obj.put("isProtected", false)
            }
            result.put(obj)
        }
        return result
    }

    fun getLastSavedStats(): String {
        return if (lastStatsFile.exists()) {
            try { lastStatsFile.readText() } catch (_: Exception) { "{}" }
        } else {
            "{}"
        }
    }

    /**
     * Instant boot payload: NO root calls, NO top/ps, NO full PackageManager scan!
     * Runs in ~2-5ms for Frame-0 hydration of the 99% Pinned Vault + cached snapshot.
     */
    fun getBootPayload(): String {
        val root = JSONObject()
        root.put("pinned", getPinnedAppsLiveStatus())
        root.put("rootCached", RootShell.getCachedRootStatus() ?: JSONObject.NULL)

        val rawStats = getLastSavedStats()
        if (rawStats.isNotBlank() && rawStats != "{}") {
            try {
                root.put("stats", JSONObject(rawStats))
            } catch (_: Exception) {}
        }

        // Fast /proc/meminfo read (~0.5ms, NO root needed!)
        try {
            root.put("ram", readRamInfo())
        } catch (_: Exception) {}

        return root.toString()
    }

    /**
     * Lightweight installed apps loader (1 single Binder IPC call, ZERO root shell!).
     * Used lazily only when the user opens All / User / System / Frozen without prior scan.
     */
    fun getLightInstalledApps(): String {
        val installed = try {
            packageManager.getInstalledApplications(getInstalledFlags())
        } catch (_: Exception) {
            return JSONObject().put("apps", JSONArray()).toString()
        }

        val nameMap = synchronized(cachedApps) {
            cachedApps.associateBy({ it.pkg }, { it.name })
        }

        val newMetaList = mutableListOf<CachedAppMeta>()
        val appsArray = JSONArray()
        var frozenCount = 0

        for (info in installed) {
            val pkg = info.packageName
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isProtected = coreProtectedPackages.contains(pkg)
            val label = nameMap[pkg] ?: try {
                info.loadLabel(packageManager).toString()
            } catch (_: Exception) {
                pkg
            }
            val isDisabled = !info.enabled
            val isSuspended = (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            if (isDisabled || isSuspended) frozenCount++

            newMetaList.add(CachedAppMeta(pkg, label, isSystem, isProtected))

            appsArray.put(JSONObject().apply {
                put("pkg", pkg)
                put("name", label)
                put("cpu", 0.0)
                put("ram", 0)
                put("procs", 0)
                put("isRunning", false)
                put("isLagMaker", false)
                put("isSuspended", isSuspended)
                put("isDisabled", isDisabled)
                put("isSystem", isSystem)
                put("isProtected", isProtected)
            })
        }

        synchronized(cachedApps) {
            cachedApps.clear()
            cachedApps.addAll(newMetaList)
            isAppListCached = true
        }
        saveDiskCache(newMetaList)

        return JSONObject().apply {
            put("isLight", true)
            put("frozenCount", frozenCount)
            put("apps", appsArray)
        }.toString()
    }

    private fun readRamInfo(): JSONObject {
        var totalRamKB = 0L
        var availRamKB = 0L
        try {
            File("/proc/meminfo").useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("MemTotal:")) {
                        totalRamKB = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: 0L
                    } else if (line.startsWith("MemAvailable:")) {
                        availRamKB = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: 0L
                    }
                    if (totalRamKB > 0 && availRamKB > 0) break
                }
            }
        } catch (_: Exception) {}

        val totalRamMB = (totalRamKB / 1024).toInt()
        val availRamMB = (availRamKB / 1024).toInt()
        val usedRamMB = (totalRamMB - availRamMB).coerceAtLeast(0)
        val ramPercent = if (totalRamMB > 0) ((usedRamMB.toDouble() / totalRamMB) * 100).toInt() else 0

        return JSONObject().apply {
            put("totalMB", totalRamMB)
            put("usedMB", usedRamMB)
            put("freeMB", availRamMB)
            put("percent", ramPercent)
        }
    }

    data class AppProcData(
        var cpuPercent: Double = 0.0,
        var ramKB: Long = 0,
        var procCount: Int = 0
    )

    /**
     * Full manual scan (ONLY triggered explicitly by user tap!).
     * Combines top + ps into ONE single persistent root call,
     * and replaces 600+ per-app Binder IPC calls with 1 single getInstalledApplications call.
     */
    fun getSystemStats(): String {
        val root = JSONObject()
        root.put("scanTime", System.currentTimeMillis())
        root.put("ram", readRamInfo())

        // 1. Single combined Root command for CPU + RAM processes
        val runningAppsMap = HashMap<String, AppProcData>(64)
        var totalCpuUsed = 0.0
        var totalCpuUser = 0.0
        var totalCpuSys = 0.0

        val combined = RootShell.exec(
            "top -b -n 1 -m 40; echo __LK_PS_SEP__; ps -A -o RSS,NAME"
        )
        val topPart = combined.substringBefore("__LK_PS_SEP__")
        val psPart = if (combined.contains("__LK_PS_SEP__")) {
            combined.substringAfter("__LK_PS_SEP__")
        } else {
            ""
        }

        val wsRegex = Regex("\\s+")
        for (line in topPart.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.contains("%cpu", ignoreCase = true)) {
                for (p in trimmed.split(wsRegex)) {
                    if (p.endsWith("%user")) totalCpuUser = p.removeSuffix("%user").toDoubleOrNull() ?: 0.0
                    else if (p.endsWith("%sys")) totalCpuSys = p.removeSuffix("%sys").toDoubleOrNull() ?: 0.0
                }
                totalCpuUsed = totalCpuUser + totalCpuSys
            } else if (trimmed[0].isDigit()) {
                val parts = trimmed.split(wsRegex)
                if (parts.size >= 10) {
                    val cpuIdx = if (parts.size > 11) 8 else 6
                    val cpuVal = parts[cpuIdx].toDoubleOrNull() ?: 0.0
                    val pkgName = parts[parts.size - 1].substringBefore(":")
                    val data = runningAppsMap.getOrPut(pkgName) { AppProcData() }
                    data.cpuPercent += cpuVal
                    data.procCount += 1
                }
            }
        }

        for (line in psPart.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed[0].isDigit()) continue
            val spaceIdx = trimmed.indexOf(' ')
            if (spaceIdx <= 0) continue
            val rssKB = trimmed.substring(0, spaceIdx).toLongOrNull() ?: continue
            val fullProcName = trimmed.substring(spaceIdx + 1).trim()
            val pkgName = fullProcName.substringBefore(":")
            val data = runningAppsMap[pkgName]
            if (data != null) {
                data.ramKB += rssKB
            } else if (fullProcName.contains(".") && !fullProcName.startsWith("/")) {
                runningAppsMap[pkgName] = AppProcData(0.0, rssKB, 1)
            }
        }

        root.put("cpu", JSONObject().apply {
            put("total", round1(totalCpuUsed))
            put("user", round1(totalCpuUser))
            put("sys", round1(totalCpuSys))
        })

        // 2. ONE single Binder IPC call for all installed apps (including disabled & suspended flags!)
        val installedList = try {
            packageManager.getInstalledApplications(getInstalledFlags())
        } catch (_: Exception) {
            emptyList()
        }

        val nameMap = synchronized(cachedApps) {
            cachedApps.associateBy({ it.pkg }, { it.name })
        }

        val updatedMeta = mutableListOf<CachedAppMeta>()
        val appsArray = JSONArray()
        var lagMakersCount = 0
        var runningCount = 0
        var frozenCount = 0

        for (info in installedList) {
            val pkg = info.packageName
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isProtected = coreProtectedPackages.contains(pkg)
            val label = nameMap[pkg] ?: try {
                info.loadLabel(packageManager).toString()
            } catch (_: Exception) {
                pkg
            }
            updatedMeta.add(CachedAppMeta(pkg, label, isSystem, isProtected))

            val procData = runningAppsMap[pkg]
            val isRunning = procData != null && procData.procCount > 0
            if (isRunning) runningCount++

            val cpu = procData?.cpuPercent ?: 0.0
            val ramMB = if (procData != null) (procData.ramKB / 1024).toInt() else 0
            val procs = procData?.procCount ?: 0

            val isLagMaker = isRunning && !isProtected && (cpu >= 8.0 || ramMB >= 400)
            if (isLagMaker) lagMakersCount++

            val isDisabled = !info.enabled
            val isSuspended = (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
            if (isDisabled || isSuspended) frozenCount++

            appsArray.put(JSONObject().apply {
                put("pkg", pkg)
                put("name", label)
                put("cpu", round1(cpu))
                put("ram", ramMB)
                put("procs", procs)
                put("isRunning", isRunning)
                put("isLagMaker", isLagMaker)
                put("isSuspended", isSuspended)
                put("isDisabled", isDisabled)
                put("isSystem", isSystem)
                put("isProtected", isProtected)
            })
        }

        synchronized(cachedApps) {
            cachedApps.clear()
            cachedApps.addAll(updatedMeta)
            isAppListCached = true
        }
        saveDiskCache(updatedMeta)

        root.put("lagMakersCount", lagMakersCount)
        root.put("runningCount", runningCount)
        root.put("frozenCount", frozenCount)
        root.put("apps", appsArray)
        root.put("pinned", getPinnedAppsLiveStatus())

        val jsonStr = root.toString()
        try { lastStatsFile.writeText(jsonStr) } catch (_: Exception) {}
        return jsonStr
    }
}
