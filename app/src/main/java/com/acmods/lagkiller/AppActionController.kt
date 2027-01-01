package com.acmods.lagkiller

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

class AppActionController(private val context: Context) {

    private val packageManager: PackageManager = context.packageManager

    private val coreProtected = mutableSetOf(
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

    init {
        try {
            val defaultIme = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )
            if (!defaultIme.isNullOrEmpty()) {
                coreProtected.add(defaultIme.substringBefore("/"))
            }
        } catch (_: Exception) {}
    }

    fun isProtected(pkg: String): Boolean = coreProtected.contains(pkg)

    private fun validateTarget(pkg: String, actionName: String): String? {
        if (!RootShell.isValidPackageName(pkg)) {
            return resultJson(false, "معرف التطبيق غير صالح")
        }
        if (isProtected(pkg)) {
            return resultJson(false, "لا يمكن $actionName تطبيق نظام أساسي محمي")
        }
        return null
    }

    private fun getLiveStateJson(pkg: String): JSONObject {
        val state = JSONObject()
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_DISABLED_COMPONENTS
            } else {
                0
            }
            val info = packageManager.getApplicationInfo(pkg, flags)
            state.put("isDisabled", !info.enabled)
            val suspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    packageManager.isPackageSuspended(pkg)
                } catch (_: Exception) {
                    (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
                }
            } else {
                false
            }
            state.put("isSuspended", suspended)
            state.put("installed", true)
        } catch (_: Exception) {
            state.put("installed", false)
        }
        return state
    }

    private fun resultJson(
        success: Boolean,
        message: String,
        pkg: String? = null,
        extra: (JSONObject.() -> Unit)? = null
    ): String {
        return JSONObject().apply {
            put("success", success)
            put("message", message)
            if (pkg != null) {
                put("pkg", pkg)
                put("state", getLiveStateJson(pkg))
            }
            extra?.invoke(this)
        }.toString()
    }

    fun forceStop(pkg: String): String {
        validateTarget(pkg, "إيقاف")?.let { return it }
        val res = RootShell.execResult("am force-stop $pkg")
        return resultJson(
            res.success,
            if (res.success) "تم إيقاف التطبيق فوراً" else "فشل إيقاف التطبيق — تحقق من صلاحية الروت",
            pkg
        )
    }

    fun suspendApp(pkg: String): String {
        validateTarget(pkg, "تعليق")?.let { return it }
        val res = RootShell.execResult("pm suspend --user 0 $pkg && am force-stop $pkg")
        return if (res.success) {
            resultJson(true, "تم تعليق التطبيق وإيقافه", pkg)
        } else {
            val fallback = RootShell.execResult("pm suspend $pkg && am force-stop $pkg")
            resultJson(
                fallback.success,
                if (fallback.success) "تم تعليق التطبيق وإيقافه" else "تعذر تعليق التطبيق — تحقق من الروت",
                pkg
            )
        }
    }

    fun unsuspendApp(pkg: String): String {
        if (!RootShell.isValidPackageName(pkg)) {
            return resultJson(false, "معرف التطبيق غير صالح")
        }
        val res = RootShell.execResult("pm unsuspend --user 0 $pkg")
        return if (res.success) {
            resultJson(true, "تم استئناف التطبيق بنجاح", pkg)
        } else {
            val fallback = RootShell.execResult("pm unsuspend $pkg")
            resultJson(
                fallback.success,
                if (fallback.success) "تم استئناف التطبيق بنجاح" else "تعذر استئناف التطبيق",
                pkg
            )
        }
    }

    fun freezeApp(pkg: String): String {
        validateTarget(pkg, "تجميد")?.let { return it }
        val res = RootShell.execResult("pm disable-user --user 0 $pkg && am force-stop $pkg")
        val state = getLiveStateJson(pkg)
        val ok = res.success || state.optBoolean("isDisabled", false)
        return resultJson(
            ok,
            if (ok) "تم تجميد التطبيق بالكامل" else "فشل التجميد — تحقق من صلاحية الروت",
            pkg
        )
    }

    fun unfreezeApp(pkg: String): String {
        if (!RootShell.isValidPackageName(pkg)) {
            return resultJson(false, "معرف التطبيق غير صالح")
        }
        val res = RootShell.execResult("pm enable --user 0 $pkg")
        var state = getLiveStateJson(pkg)
        var ok = res.success || !state.optBoolean("isDisabled", true)
        if (!ok) {
            val fallback = RootShell.execResult("pm enable $pkg")
            state = getLiveStateJson(pkg)
            ok = fallback.success || !state.optBoolean("isDisabled", true)
        }
        return resultJson(
            ok,
            if (ok) "تم فك التجميد وتفعيل التطبيق" else "فشل فك التجميد — تحقق من الروت",
            pkg
        )
    }

    fun launchApp(pkg: String): String {
        if (!RootShell.isValidPackageName(pkg)) {
            return resultJson(false, "معرف التطبيق غير صالح")
        }
        return try {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                resultJson(true, "جاري فتح التطبيق...", pkg)
            } else {
                resultJson(false, "هذا التطبيق لا يملك واجهة قابلة للفتح", pkg)
            }
        } catch (e: Exception) {
            resultJson(false, "تعذر فتح التطبيق", pkg)
        }
    }

    fun unfreezeAndLaunch(pkg: String): String {
        if (!RootShell.isValidPackageName(pkg)) {
            return resultJson(false, "معرف التطبيق غير صالح")
        }
        // 1. Check if already enabled
        val initial = getLiveStateJson(pkg)
        if (!initial.optBoolean("installed", false)) {
            return resultJson(false, "التطبيق غير مثبت على الجهاز", pkg)
        }
        if (initial.optBoolean("isSuspended", false)) {
            RootShell.execResult("pm unsuspend --user 0 $pkg")
        }
        if (initial.optBoolean("isDisabled", false)) {
            val res = RootShell.execResult("pm enable --user 0 $pkg")
            if (!res.success) {
                RootShell.execResult("pm enable $pkg")
            }
            // Fast poll up to 600ms until Android PackageManager reflects enabled state
            var attempts = 0
            while (attempts < 24) {
                val st = getLiveStateJson(pkg)
                if (!st.optBoolean("isDisabled", true)) break
                try { Thread.sleep(25) } catch (_: InterruptedException) { break }
                attempts++
            }
        }

        val stateAfter = getLiveStateJson(pkg)
        if (stateAfter.optBoolean("isDisabled", false)) {
            return resultJson(false, "فشل فك التجميد قبل الفتح — تحقق من الروت", pkg)
        }

        // 2. Launch app immediately
        return try {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                resultJson(true, "تم فك التجميد وفتح التطبيق", pkg) {
                    put("launched", true)
                }
            } else {
                // Fallback launch via monkey if launcher cache hasn't updated yet
                RootShell.execResult("monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
                resultJson(true, "تم فك التجميد وجاري فتح التطبيق", pkg) {
                    put("launched", true)
                }
            }
        } catch (e: Exception) {
            resultJson(false, "تم فك التجميد لكن تعذر الفتح التلقائي", pkg)
        }
    }

    fun freezeBatch(pkgsJson: String): String {
        val array = try {
            JSONArray(pkgsJson)
        } catch (_: Exception) {
            return resultJson(false, "قائمة التطبيقات غير صالحة")
        }

        val validPkgs = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val pkg = array.optString(i, "").trim()
            if (RootShell.isValidPackageName(pkg) && !isProtected(pkg)) {
                validPkgs.add(pkg)
            }
        }

        if (validPkgs.isEmpty()) {
            return resultJson(false, "لا توجد تطبيقات قابلة للتجميد")
        }

        // Execute ALL freezes in a SINGLE root round-trip!
        val cmd = validPkgs.joinToString("; ") { "pm disable-user --user 0 $it >/dev/null 2>&1; am force-stop $it >/dev/null 2>&1" }
        val res = RootShell.execResult(cmd)

        val states = JSONObject()
        var frozenCount = 0
        for (pkg in validPkgs) {
            val st = getLiveStateJson(pkg)
            states.put(pkg, st)
            if (st.optBoolean("isDisabled", false)) frozenCount++
        }

        val ok = frozenCount > 0 || res.success
        return resultJson(
            ok,
            if (ok) "تم تجميد $frozenCount تطبيق دفعة واحدة" else "تعذر تجميد التطبيقات — تحقق من الروت"
        ) {
            put("frozenCount", frozenCount)
            put("states", states)
        }
    }

    fun quickBoost(): String {
        // Single fast root command to list running processes
        val psOutput = RootShell.exec("ps -A -o NAME")
        if (psOutput.isEmpty()) {
            return resultJson(false, "تعذر قراءة العمليات — تحقق من صلاحية الروت")
        }

        val installedFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_DISABLED_COMPONENTS
        } else {
            0
        }
        val userPackages = HashSet<String>()
        try {
            val installed = packageManager.getInstalledApplications(installedFlags)
            for (info in installed) {
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!isSystem && !isProtected(info.packageName)) {
                    userPackages.add(info.packageName)
                }
            }
        } catch (_: Exception) {}

        val packagesToKill = linkedSetOf<String>()
        for (line in psOutput.lineSequence()) {
            val name = line.trim().substringBefore(":")
            if (name.contains(".") && !name.startsWith("/") && userPackages.contains(name) && RootShell.isValidPackageName(name)) {
                packagesToKill.add(name)
            }
        }

        // Single batched root command for ALL kills + drop caches (10x faster than looping su!)
        val cmdBuilder = StringBuilder()
        for (pkg in packagesToKill) {
            cmdBuilder.append("am force-stop ").append(pkg).append(" >/dev/null 2>&1; ")
        }
        cmdBuilder.append("sync; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null || true")
        RootShell.execResult(cmdBuilder.toString())

        val killedCount = packagesToKill.size
        return resultJson(
            true,
            if (killedCount > 0) "تم إيقاف $killedCount تطبيق وتنظيف الذاكرة" else "تم تنظيف كاش الذاكرة بنجاح"
        ) {
            put("killedCount", killedCount)
        }
    }
}
