package com.pcl.app

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import rikka.shizuku.Shizuku

/** Only the user-facing audio button binds this optional, non-daemon shell service. */
internal object GatewayAudioAccess {
    val status = MutableStateFlow("Gateway cellular audio access not checked")
    @Volatile private var bridge: IPclCellularAudio? = null
    private var args: Shizuku.UserServiceArgs? = null
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (args == null || binder == null) return
            val service = IPclCellularAudio.Stub.asInterface(binder)
            bridge = service
            Thread {
                val result = runCatching { service.probe() }.getOrDefault("Cellular audio unavailable")
                if (bridge === service) status.value = result
            }.start()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            bridge = null
            args = null
            status.value = "Cellular audio service disconnected"
        }
    }

    fun authorize(context: Context) {
        if (!LiveVoicePolicy.unlocked(context)) { status.value = "Unlock the phone to authorize cellular audio"; return }
        if (Build.VERSION.SDK_INT < 33) { status.value = "Requires Android 13 or newer"; return }
        try {
            if (!Shizuku.pingBinder() || Shizuku.getUid() != 2000 || Shizuku.getVersion() < 13) {
                status.value = "Start Shizuku using wireless debugging first"; return
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(95)
                status.value = "Grant Shizuku access, then tap Check access again"
                return
            }
            val existing = get()
            if (existing != null) {
                Thread { status.value = runCatching { existing.probe() }.getOrDefault("Cellular audio unavailable") }.start()
                return
            }
            if (args != null) { status.value = "Connecting to cellular audio service"; return }
            val serviceArgs = Shizuku.UserServiceArgs(ComponentName(context, CellularAudioUserService::class.java))
                .processNameSuffix("cellular_audio").daemon(false).version(1)
            args = serviceArgs
            status.value = "Checking Android cellular audio access"
            Shizuku.bindUserService(serviceArgs, connection)
        } catch (_: Exception) {
            args = null
            bridge = null
            status.value = "Shizuku cellular audio access unavailable"
        }
    }

    fun get(): IPclCellularAudio? = runCatching {
        bridge?.takeIf { it.asBinder().isBinderAlive && Shizuku.pingBinder() &&
            Shizuku.getUid() == 2000 && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
    }.getOrNull()

    fun release() {
        val a = args
        args = null
        bridge = null
        if (a != null) runCatching { Shizuku.unbindUserService(a, connection, true) }
        status.value = "Gateway cellular audio access not checked"
    }
}
