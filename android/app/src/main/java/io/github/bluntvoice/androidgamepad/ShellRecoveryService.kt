package io.github.bluntvoice.androidgamepad

import android.os.Binder
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Short-lived Shizuku user service. No caller supplied package, command, key or setting value. */
class ShellRecoveryService : IAccessRecovery.Stub() {
    private val pkg = BuildConfig.APPLICATION_ID
    private val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES

    private fun command(vararg args: String): String {
        val child = ProcessBuilder("/system/bin/cmd", *args).redirectErrorStream(true).start()
        try {
            check(child.waitFor(3, TimeUnit.SECONDS)) { "系统设置响应超时" }
            val output = child.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trimEnd('\r', '\n')
            check(child.exitValue() == 0) { "系统拒绝操作，请检查 Shizuku 权限" }
            return output
        } finally {
            child.destroy()
        }
    }

    private fun read(): String {
        val value = command("settings", "--user", "0", "get", "secure", key)
        return if (value == "null") "" else value
    }

    private fun write(value: String) {
        check(command("settings", "--user", "0", "put", "secure", key, value).isEmpty()) {
            "系统未允许修改，请手动开启无障碍"
        }
    }

    @Synchronized
    override fun recover(rebind: Boolean): String? = try {
        val caller = Binder.getCallingUid()
        check(Process.myUid() == 2000 && caller in 10000..99999 &&
            command("activity", "get-current-user") == "0") { "仅支持主用户的 Shizuku 调试模式" }
        check(command("package", "list", "packages", "-U", "--user", "0", pkg)
            .lineSequence().any { it == "package:$pkg uid:$caller" }) { "无法核实控制台身份" }
        val permission = command("appops", "get", "--user", "0", pkg, "BIND_ACCESSIBILITY_SERVICE")
        check(permission.substringBefore(';').trim() == "BIND_ACCESSIBILITY_SERVICE: allow") {
            "请先在系统设置中确认无障碍权限"
        }
        ServiceSelection(::read, ::write).recover(rebind) { SystemClock.sleep(400) }
        null
    } catch (failure: IllegalStateException) {
        failure.message ?: "系统未确认操作"
    } catch (failure: Exception) {
        Log.w("GamepadRecovery", "Recovery unavailable: ${failure.javaClass.simpleName}")
        "无法访问系统设置，请手动开启"
    }

    @Synchronized
    override fun destroy() {
        exitProcess(0)
    }
}
