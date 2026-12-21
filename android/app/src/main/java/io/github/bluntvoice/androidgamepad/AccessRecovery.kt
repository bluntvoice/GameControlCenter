package io.github.bluntvoice.androidgamepad

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

internal object AccessRecovery {
    fun openSettings(context: Context) {
        val component = ComponentName(context, ControllerService::class.java)
        val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, component.flattenToString())
        for (intent in listOf(details, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
            if (runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
        Toast.makeText(context, "请在系统无障碍设置中开启手柄输入", Toast.LENGTH_LONG).show()
    }

    private fun connected() = GameSession.service?.checkConnection() == true

    suspend fun recover(app: Application): String? {
        if (connected()) return null
        val enabled = ControllerService.isEnabledInSettings(app)
        if (enabled) {
            // Give an already pending bind time to complete without toggling the service.
            repeat(6) {
                delay(200)
                if (connected()) return null
            }
        }
        if (!ShellConnection.available()) return "请先启动 Shizuku 并授权控制台"
        val args = Shizuku.UserServiceArgs(ComponentName(app, ShellRecoveryService::class.java))
            .daemon(false).processNameSuffix("gamepad_recovery").version(1)
        val ready = CompletableDeferred<IAccessRecovery?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(IAccessRecovery.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) { ready.complete(null) }
            override fun onNullBinding(name: ComponentName) { ready.complete(null) }
            override fun onBindingDied(name: ComponentName) { ready.complete(null) }
        }
        val error = try {
            Shizuku.bindUserService(args, connection)
            val remote = withTimeoutOrNull(5000) { ready.await() } ?: return "Shizuku 恢复服务未连接"
            if (connected()) return null
            withContext(Dispatchers.IO) { remote.recover(enabled) }
        } finally {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
                .onFailure { Log.w("GamepadRecovery", "Cannot release recovery service", it) }
        }
        if (error != null) return error
        repeat(25) {
            if (connected()) return null
            delay(200)
        }
        return if (connected()) null else "系统未绑定手柄输入，请在无障碍设置中检查"
    }
}
