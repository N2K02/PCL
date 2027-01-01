package com.pcl.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs on both phones.
 *  - GATEWAY (phone with the SIM): accepts the selected Remote over Bluetooth, reports
 *    SIM call state, and answers/rejects/dials on request.
 *  - REMOTE (companion phone): connects to the selected Gateway, rings on incoming calls,
 *    and sends answer/reject/dial commands.
 */
class LinkService : Service() {

    companion object {
        const val ROLE_GATEWAY = "gateway"
        const val ROLE_REMOTE = "remote"

        const val ACTION_START = "com.pcl.app.START"
        const val ACTION_STOP = "com.pcl.app.STOP"
        const val ACTION_ANSWER = "com.pcl.app.ANSWER"
        const val ACTION_REJECT = "com.pcl.app.REJECT"
        const val ACTION_HANGUP = "com.pcl.app.HANGUP"
        const val ACTION_AUDIO_DOWN = "com.pcl.app.AUDIO_DOWN"
        const val ACTION_AUDIO_UP = "com.pcl.app.AUDIO_UP"
        const val ACTION_AUDIO_SPEAKER = "com.pcl.app.AUDIO_SPEAKER"
        /** Remote: "Call back" on a missed-call notification. */
        const val ACTION_CALL_BACK = "com.pcl.app.CALL_BACK"
        const val EXTRA_NUMBER = "number"
        const val EXTRA_NAME = "name"
        const val EXTRA_CALL_TOKEN = "call_token"
        /** MainActivity: which tab to open ("calls"). */
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_ROLE = "role"
        const val EXTRA_DEVICE = "device"
        const val EXTRA_REASON = "reason"

        const val CALL_IDLE = "IDLE"
        const val CALL_RINGING = "RINGING"
        const val CALL_OFFHOOK = "OFFHOOK"

        private const val CH_STATUS = "pcl_status"
        private const val CH_CALLS = "pcl_calls"
        // Old channels, deleted on start: the "vgs_" ones from before the rename, and the
        // hotspot channel from when PCL switched the Gateway's Wi-Fi hotspot for calls.
        private val LEGACY_CHANNELS = listOf("vgs_status", "vgs_calls", "vgs_mirror", "vgs_hotspot", "pcl_hotspot")
        private const val ID_STATUS = 1
        private const val ID_INCOMING = 2
        private const val ID_MISSED = 46
        private const val TRAFFIC_SAMPLE_MS = 5_000L
        private const val CALL_CONTROL_TIMEOUT_MS = 15_000L
        /** Recheck SIM state only while ringing if Android omits OFFHOOK/IDLE events. */
        private const val PHONE_STATE_RECHECK_MS = 500L
        /** Remote: a SIM call connecting this soon after this phone asked to dial is this phone's. */
        private const val DIAL_WINDOW_MS = 60_000L

        /** Restarts the link with the saved role and phone, if the user left it running. */
        fun startSaved(context: Context, reason: String) {
            val prefs = Prefs.of(context)
            if (!prefs.getBoolean(Prefs.LINK_ENABLED, false)) return
            if (Build.VERSION.SDK_INT >= 31 &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) return
            val intent = Intent(context, LinkService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_ROLE, prefs.getString(Prefs.ROLE, ROLE_REMOTE))
                .putExtra(EXTRA_DEVICE, prefs.getString(Prefs.PEER_DEVICE, null))
                .putExtra(EXTRA_REASON, reason)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w("PCL", "Could not restart the link $reason", e)
            }
        }
    }

    @Volatile var role: String = ROLE_REMOTE
        private set
    @Volatile var connectionState: String = "Stopped"
        private set
    @Volatile var connected: Boolean = false
        private set
    @Volatile var gatewayVolume = 0
        private set
    @Volatile var gatewayMaxVolume = 1
        private set
    @Volatile var gatewayAudioRoute = "UNKNOWN"
        private set
    @Volatile var gatewayAudioError: String? = null
        private set
    @Volatile var gatewayAvailableAudioRoutes: Set<String> = emptySet()
        private set

    @Volatile var gatewayVolumeMode = "AUTO"
        private set
    private val volumeModes = setOf("AUTO", "CALL", "MEDIA", "RING")
    private var selectedGatewayVolumeMode: String
        get() = Prefs.of(this).getString("gateway_volume_mode", "AUTO")
            ?.takeIf { it in volumeModes } ?: "AUTO"
        set(value) {
            Prefs.of(this).edit().putString("gateway_volume_mode", value).apply()
        }

    fun requestGatewayVolumeMode(mode: String) {
        if (mode in volumeModes) sendAudioRequest("AUDIO_MODE", mode)
    }

    private val audioRequestSequence = AtomicLong()
    @Volatile private var latestAudioRequestId: String? = null
    private val pendingAudioRequests = ConcurrentHashMap<String, Runnable>()
    private val audioTimeoutHandler = Handler(Looper.getMainLooper())

    private fun clearPendingAudioRequests() {
        pendingAudioRequests.values.forEach(audioTimeoutHandler::removeCallbacks)
        pendingAudioRequests.clear()
        latestAudioRequestId = null
    }

    private fun sendAudioRequest(command: String, value: String) {
        if (role != ROLE_REMOTE || !connected || callControlsRestricted ||
            callState == CALL_IDLE || activeCallToken == null) {
            gatewayAudioError = "A synchronized SIM call is required for audio controls"
            Hub.log("Audio command unavailable: no synchronized SIM call")
            Hub.notifyUi()
            return
        }
        val token = activeCallToken ?: return
        gatewayAudioError = null
        Hub.notifyUi()
        val id = audioRequestSequence.incrementAndGet().toString()
        latestAudioRequestId = id
        val timeout = Runnable {
            if (pendingAudioRequests.remove(id) != null) {
                if (latestAudioRequestId == id) {
                    gatewayAudioError = "Gateway did not confirm $command (timeout)"
                    Hub.notifyUi()
                }
                Hub.log("Audio command timed out: $command")
            }
        }
        pendingAudioRequests[id] = timeout
        audioTimeoutHandler.postDelayed(timeout, 5_000L)
        Hub.log("Remote audio request: $command #$id")
        send(command, value, id, token.toString())
    }

    fun requestGatewayVolume(level: Int) {
        sendAudioRequest("AUDIO_VOLUME", level.coerceAtLeast(0).toString())
    }

    fun requestGatewayRoute(route: String) {
        // The Gateway owns the authoritative call state and validates availability.
        // Do not reject the click just because a device-status snapshot is stale.
        if (role == ROLE_REMOTE && connected && GatewayAudioRoutePolicy.valid(route))
            sendAudioRequest("AUDIO_ROUTE", route)
    }

    fun refreshGatewayAudio() {
        if (role == ROLE_REMOTE && connected) send("AUDIO_QUERY")
    }

    private fun gatewayStream(audio: AudioManager): Int = when (selectedGatewayVolumeMode) {
        "CALL" -> AudioManager.STREAM_VOICE_CALL
        "MEDIA" -> AudioManager.STREAM_MUSIC
        "RING" -> AudioManager.STREAM_RING
        else -> when {
            callState != CALL_IDLE ||
                audio.mode == AudioManager.MODE_IN_CALL ||
                audio.mode == AudioManager.MODE_IN_COMMUNICATION -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    /** Audio commands must not affect a different call if Bluetooth is delayed. */
    private fun gatewayAudioCommandAllowed(
        token: String?, kind: String, requestId: String,
    ): Boolean {
        val observed = currentGatewayPhoneState()
        if (callState != CALL_IDLE && observed != null && observed != CALL_IDLE &&
            !callControlsRestricted && SimCallTokenPolicy.matches(simCallStartedMs, token))
            return true
        send("AUDIO_RESULT", kind, "STALE_CALL", requestId)
        return false
    }

    private fun gatewaySetVolumeMode(raw: String, requestId: String) {
        if (raw !in volumeModes) {
            send("AUDIO_RESULT", "MODE", "INVALID", requestId)
            return
        }
        selectedGatewayVolumeMode = raw
        Hub.log("Gateway volume mode: $raw")
        send("AUDIO_RESULT", "MODE", "APPLIED", requestId)
        gatewayAudioStatus()
    }

    private fun gatewayAudioStep(raw: String, requestId: String = "") {
        val audio = getSystemService(AudioManager::class.java)
        val delta = raw.toIntOrNull()
        if (audio == null || delta == null || delta !in -1..1 || delta == 0) {
            send("AUDIO_RESULT", "STEP", "INVALID", requestId)
            return
        }
        val stream = gatewayStream(audio)
        try {
            val before = audio.getStreamVolume(stream)
            audio.adjustStreamVolume(stream, if (delta > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
            val after = audio.getStreamVolume(stream)
            Hub.log("Gateway audio step: stream=$stream, $before -> $after")
            send("AUDIO_RESULT", "STEP", if (after != before) "APPLIED" else "NOT_APPLIED", requestId)
        } catch (e: Exception) {
            Hub.log("Gateway audio step failed: ${e.message ?: e.javaClass.simpleName}")
            send("AUDIO_RESULT", "STEP", "ERROR", requestId)
        } finally { gatewayAudioStatus() }
    }

    /** Only telephony-capable Bluetooth endpoints qualify, never media-only A2DP. */
    private fun gatewayAvailableRoutes(audio: AudioManager): Set<String> {
        val types = if (Build.VERSION.SDK_INT >= 31) {
            audio.availableCommunicationDevices.filter { it.isSink }.map { it.type }
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }.map { it.type }
        }
        return GatewayAudioRoutePolicy.available(types)
    }

    /** Explicit PCL routing overrides must not remain after the SIM call ends. */
    private var ownsCommunicationRoute = false
    private var ownsLegacyBluetoothSco = false
    private fun releaseGatewayAudioRoute() {
        if (role == ROLE_GATEWAY) {
            val audio = getSystemService(AudioManager::class.java)
            if (ownsCommunicationRoute && Build.VERSION.SDK_INT >= 31) {
                runCatching { audio?.clearCommunicationDevice() }
            }
            if (ownsLegacyBluetoothSco && Build.VERSION.SDK_INT < 31) {
                @Suppress("DEPRECATION")
                runCatching { audio?.stopBluetoothSco() }
            }
        }
        ownsCommunicationRoute = false
        ownsLegacyBluetoothSco = false
    }

    private fun gatewayRoute(audio: AudioManager): String {
        if (Build.VERSION.SDK_INT < 31) {
            @Suppress("DEPRECATION")
            return if (audio.isBluetoothScoOn) "BLUETOOTH"
            else if (audio.isWiredHeadsetOn) "WIRED_HEADSET"
            else if (audio.isSpeakerphoneOn) "SPEAKER" else "EARPIECE"
        }
        return when (audio.communicationDevice?.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLUETOOTH"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET -> "WIRED_HEADSET"
            else -> "UNKNOWN"
        }
    }

    private var pendingRouteVerification: Runnable? = null
    private var pendingRouteVerificationId: String? = null
    private fun cancelRouteVerification(outcome: String? = null) {
        pendingRouteVerification?.let(audioTimeoutHandler::removeCallbacks)
        pendingRouteVerification = null
        val canceledId = pendingRouteVerificationId
        pendingRouteVerificationId = null
        if (outcome != null && canceledId != null && role == ROLE_GATEWAY && connected) {
            send("AUDIO_RESULT", "ROUTE_VERIFY", outcome, canceledId)
        }
    }

    private fun verifyGatewayRouteLater(route: String, requestId: String) {
        cancelRouteVerification()
        val session = writer
        val task = Runnable {
            pendingRouteVerification = null
            pendingRouteVerificationId = null
            if (!running || role != ROLE_GATEWAY || !connected || writer !== session ||
                callState == CALL_IDLE) return@Runnable
            val audio = getSystemService(AudioManager::class.java) ?: return@Runnable
            val actual = gatewayRoute(audio)
            val outcome = if (actual == route) "APPLIED" else "NOT_APPLIED"
            Hub.log("Gateway delayed route verification: requested=$route actual=$actual result=$outcome")
            send("AUDIO_RESULT", "ROUTE_VERIFY", outcome, requestId)
            gatewayAudioStatus()
        }
        pendingRouteVerification = task
        pendingRouteVerificationId = requestId
        audioTimeoutHandler.postDelayed(task, 1_200L)
    }

    private fun gatewayAudioStatus() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        try {
            val stream = gatewayStream(audio)
            send("AUDIO_STATUS", audio.getStreamVolume(stream).toString(),
                audio.getStreamMaxVolume(stream).toString(), gatewayRoute(audio), selectedGatewayVolumeMode,
                gatewayAvailableRoutes(audio).sorted().joinToString(","))
        } catch (e: Exception) {
            Hub.log("Gateway audio status unavailable: ${e.javaClass.simpleName}")
        }
    }

    private fun gatewaySetAudioVolume(raw: String, requestId: String = "") {
        val audio = getSystemService(AudioManager::class.java)
        val level = raw.toIntOrNull()
        if (audio == null || level == null) {
            send("AUDIO_RESULT", "VOLUME", "INVALID", requestId)
            return
        }
        val stream = gatewayStream(audio)
        try {
            val before = audio.getStreamVolume(stream)
            val target = level.coerceIn(0, audio.getStreamMaxVolume(stream))
            audio.setStreamVolume(stream, target, 0)
            val actual = audio.getStreamVolume(stream)
            Hub.log("Gateway volume: stream=$stream, mode=${audio.mode}, $before -> $actual / ${audio.getStreamMaxVolume(stream)}")
            send("AUDIO_RESULT", "VOLUME", if (actual == target) "APPLIED" else "NOT_APPLIED", requestId)
        } catch (e: Exception) {
            Hub.log("Gateway volume failed: ${e.javaClass.simpleName}")
            send("AUDIO_RESULT", "VOLUME", "ERROR", requestId)
        } finally {
            gatewayAudioStatus()
        }
    }

    private fun gatewaySetAudioRoute(route: String, requestId: String = "") {
        if (liveVoice.busy()) {
            send("AUDIO_RESULT", "ROUTE", "BUSY", requestId)
            return
        }
        if (!GatewayAudioRoutePolicy.valid(route)) {
            send("AUDIO_RESULT", "ROUTE", "INVALID", requestId)
            return
        }
        val audio = getSystemService(AudioManager::class.java)
        if (audio == null) {
            send("AUDIO_RESULT", "ROUTE", "ERROR", requestId)
            return
        }
        // MODE_IN_COMMUNICATION may describe an unrelated VoIP call. Only
        // target a verified live cellular call, never a third-party audio session.
        val active = callState == CALL_OFFHOOK && currentGatewayPhoneState() == CALL_OFFHOOK
        if (!active || callControlsRestricted) {
            Hub.log("Gateway audio route not applied: no unambiguous connected SIM call")
            send("AUDIO_RESULT", "ROUTE", "NO_CALL", requestId)
            gatewayAudioStatus()
            return
        }
        try {
            if (route !in gatewayAvailableRoutes(audio)) {
                Hub.log("Gateway audio route unavailable: $route")
                send("AUDIO_RESULT", "ROUTE", "UNAVAILABLE", requestId)
                gatewayAudioStatus()
                return
            }
            cancelRouteVerification("SUPERSEDED")
            Hub.log("Gateway audio route requested: $route; mode=${audio.mode}")
            val accepted = if (Build.VERSION.SDK_INT >= 31) {
                val target = audio.availableCommunicationDevices.firstOrNull {
                    it.isSink && GatewayAudioRoutePolicy.matches(route, it.type)
                }
                target != null && audio.setCommunicationDevice(target).also {
                    if (it) ownsCommunicationRoute = true
                }
            } else {
                @Suppress("DEPRECATION")
                when (route) {
                    "BLUETOOTH" -> {
                        audio.startBluetoothSco()
                        ownsLegacyBluetoothSco = true
                        audio.isBluetoothScoOn = true
                    }
                    "SPEAKER", "EARPIECE" -> {
                        // Release only the SCO request started by PCL, not the
                        // system dialer's own Bluetooth call-audio connection.
                        if (ownsLegacyBluetoothSco) {
                            audio.stopBluetoothSco()
                            ownsLegacyBluetoothSco = false
                        }
                        audio.isSpeakerphoneOn = route == "SPEAKER"
                    }
                }
                true
            }
            val actual = gatewayRoute(audio)
            val result = when {
                actual == route -> "APPLIED"
                accepted -> "PENDING"
                else -> "NOT_APPLIED"
            }
            Hub.log("Gateway audio route: requested=$route actual=$actual result=$result")
            send("AUDIO_RESULT", "ROUTE", result, requestId)
            if (result == "PENDING") verifyGatewayRouteLater(route, requestId)
        } catch (e: Exception) {
            Hub.log("Gateway audio route failed: ${e.javaClass.simpleName}")
            send("AUDIO_RESULT", "ROUTE", "ERROR", requestId)
        } finally {
            gatewayAudioStatus()
        }
    }

    @Volatile var callState: String = CALL_IDLE
        private set
    @Volatile var callNumber: String = ""
        private set
    @Volatile var callName: String = ""
        private set
    @Volatile private var callSimIdentity: SimCallIdentity? = null
    @Volatile var availableSimSlots: Set<Int> = emptySet()
        private set
    @Volatile var callDirection: String = ""
        private set
    @Volatile var callControlError: String? = null
        private set

    @Volatile var downloadBytesPerSecond: Long = 0L
        private set
    @Volatile var uploadBytesPerSecond: Long = 0L
        private set
    private val rxTotal = AtomicLong(0L)
    private val txTotal = AtomicLong(0L)
    private var lastRxSample = 0L
    private var lastTxSample = 0L
    private val trafficHandler = Handler(Looper.getMainLooper())
    private val trafficNotificationGate = TrafficNotificationGate()
    private val trafficSampler = object : Runnable {
        override fun run() {
            if (!running) return
            val rx = rxTotal.get()
            val tx = txTotal.get()
            // Sampled every few seconds and shown per second; an idle link wakes the phone
            // rarely, and the notification is only touched when the numbers change.
            val down = if (connected) (rx - lastRxSample).coerceAtLeast(0L) * 1000L / TRAFFIC_SAMPLE_MS else 0L
            val up = if (connected) (tx - lastTxSample).coerceAtLeast(0L) * 1000L / TRAFFIC_SAMPLE_MS else 0L
            lastRxSample = rx; lastTxSample = tx
            if (down != downloadBytesPerSecond || up != uploadBytesPerSecond) {
                downloadBytesPerSecond = down
                uploadBytesPerSecond = up
                Hub.notifyUi() // The foreground UI keeps its 3-second samples.
            }
            // Rebuilding system notifications on every sample churns SystemUI.
            // Connection and call-state changes still use immediate updateStatus().
            if (connected && trafficNotificationGate.shouldPublish(
                    SystemClock.elapsedRealtime(), down, up)) {
                runCatching { nm.notify(ID_STATUS, statusNotification()) }
            }
            trafficHandler.postDelayed(this, LinkTrafficPolicy.nextIntervalMs(connected))
        }
    }

    /** Protocol version and app version the other phone reported in HELLO; null until HELLO arrives. */
    @Volatile var peerProtocol: Int? = null
        private set
    @Volatile var peerAppVersion: String = ""
        private set
    @Volatile private var helloReceived = false

    /** A warning to show when the two phones run different PCL versions, or null when they match. */
    val versionWarning: String?
        get() {
            if (!connected || !helloReceived) return null
            val theirs = peerProtocol
            val named = if (peerAppVersion.isNotEmpty()) " (${peerAppVersion})" else ""
            return when {
                theirs == Protocol.VERSION -> null
                theirs == null || theirs < Protocol.VERSION ->
                    "The other phone runs an older PCL$named. Update it so both phones run the same version; some features won't work until then."
                else -> "This phone runs an older PCL than the other phone$named. Update this phone from the Update tab."
            }
        }

    private val appVersion: String by lazy {
        try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    @Volatile private var callControlRequest = 0
    @Volatile private var pendingCallCommand: String? = null
    @Volatile private var pendingAnswer = false
    @Volatile private var pendingReject = false
    @Volatile private var pendingCallAccepted = false
    /** Timestamp identity of the live Gateway SIM call. */
    @Volatile private var activeCallToken: Long? = null
    @Volatile private var pendingCallToken: Long? = null
    private var pendingDeclineRecord: CallHistory.Record? = null

    @Volatile private var running = false
    @Volatile private var generation = 0
    @Volatile private var deviceAddress: String? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var writer: FrameWriter? = null
    private var worker: Thread? = null
    private val io = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(128))
    private val linkPolicy = LinkPolicy()
    internal val liveVoice by lazy { LiveVoiceController(applicationContext,
        owner = { writer?.takeIf { hasSecureLink() && it.peerSupportsLiveVoice && it.peerSupportsAdvancedCalls } },
        gateway = { role == ROLE_GATEWAY },
        snapshot = { if (role == ROLE_GATEWAY) GatewayInCallService.snapshot else advancedSnapshot() },
        control = { w, parts -> sendFor(w, *parts) },
        frame = { w, lease, packet -> sendVoiceFrame(w, lease, packet) }) }
    // Contacts and telecom providers can block for seconds on some OEMs. Do not
    // query them on the Bluetooth reader or the phone-state broadcast thread.
    private val contactsExecutor = Executors.newSingleThreadExecutor()
    private val phoneDataExecutor = Executors.newSingleThreadExecutor()
    // Keep liveness checks off the main thread and independent from slow contacts I/O.
    private val callStateExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var verifiedSimSlots: Set<Int> = emptySet()
    // Optional CallLog I/O must never delay Bluetooth command processing.
    private val callLogExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(8))
    private val pendingCallLogTasks = mutableSetOf<Runnable>()
    private var receiverRegistered = false
    private val gatewayCallCallbacks = mutableMapOf<Int, Pair<TelephonyManager, TelephonyCallback>>()
    private var gatewaySubscriptionsListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var bluetoothReceiverRegistered = false
    @Volatile private var peerRefreshesCallState = false
    @Volatile private var peerSupportsQueryIds = false
    private var ringQuerySequence = 0L
    private var pendingRingQueryId = 0L
    @Volatile private var remoteAlertExpired = false
    private val ringingLock = Any()
    private var ringDeadline: RemoteRingDeadline? = null
    private var ringWakeLock: PowerManager.WakeLock? = null
    private var ringtone: Ringtone? = null

    /** Fail closed if a Bluetooth-off broadcast is missed while the Remote is ringing.
     * BluetoothSocket.isConnected does not itself prove link liveness; the Gateway's
     * call-state confirmations provide the separate three-second liveness bound.
     */
    @SuppressLint("MissingPermission")
    private fun remoteBluetoothAvailable(): Boolean {
        if (!connected || socket?.isConnected != true) return false
        return try {
            getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }
    }

    private val remoteRingCheck = object : Runnable {
        override fun run() {
            synchronized(ringingLock) {
                val deadline = ringDeadline ?: return
                val now = SystemClock.elapsedRealtime()
                if (!running || !remoteBluetoothAvailable() || deadline.expired(now)) {
                    clearRemoteIncomingAlert()
                    Hub.log("Remote ringing stopped: Gateway state no longer confirmed")
                } else {
                    if (deadline.refreshSupported && peerSupportsQueryIds) {
                        pendingRingQueryId = ++ringQuerySequence
                        send("CALL_STATE_QUERY", pendingRingQueryId.toString())
                    }
                    trafficHandler.postDelayed(this, deadline.nextCheckIn(now))
                }
            }
        }
    }
    private var callWaitingSeen = false
    private var multipleActiveSimCalls = false
    @Volatile var callControlsRestricted = false
        private set

    private fun updateControlRestriction() {
        callControlsRestricted = SimCallConcurrencyPolicy.shouldBlock(callWaitingSeen, multipleActiveSimCalls)
    }

    private val gatewayRecheckInFlight = AtomicBoolean(false)

    /** Gateway: recover phone-state transitions missed by the Android broadcast. */
    private val gatewayPhoneStateRecheck = object : Runnable {
        override fun run() {
            if (!running || role != ROLE_GATEWAY || callState == CALL_IDLE) return
            if (!gatewayRecheckInFlight.compareAndSet(false, true)) return
            val sessionGeneration = generation
            try {
                callStateExecutor.execute {
                    val observed = currentGatewayPhoneState()
                    trafficHandler.post {
                        gatewayRecheckInFlight.set(false)
                        if (!running || generation != sessionGeneration || role != ROLE_GATEWAY) return@post
                        if (SimCallConcurrencyPolicy.shouldRecheck(callState, observed, callWaitingSeen)) {
                            Hub.log("Reconciled SIM phone-state transition: $observed")
                            applyGatewayPhoneState(observed!!, null)
                        } else {
                            scheduleGatewayPhoneStateRecheck()
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                gatewayRecheckInFlight.set(false)
            }
        }
    }

    private fun scheduleGatewayPhoneStateRecheck() {
        trafficHandler.removeCallbacks(gatewayPhoneStateRecheck)
        if (running && role == ROLE_GATEWAY && callState != CALL_IDLE) {
            trafficHandler.postDelayed(gatewayPhoneStateRecheck,
                if (callState == CALL_RINGING) PHONE_STATE_RECHECK_MS else 1_000L)
        }
    }

    /** Remote: this phone answered or placed the current SIM call, so it shows it until it ends. */
    @Volatile private var simCallHere = false
    private var simDialAt = 0L

    /** Remote: the current SIM call was answered or placed on the Gateway, so this phone stays quiet. */
    @Volatile var simCallOnGateway = false
        private set

    val isActive: Boolean get() = running

    private val nm: NotificationManager by lazy { getSystemService(NotificationManager::class.java)!! }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Hub.service = this
        CallHistory.init(this)
        AppLog.init(this)
        createChannels()
    }

    override fun onDestroy() {
        shutdown()
        liveVoice.destroy()
        GatewayAudioAccess.release()
        io.shutdownNow()
        contactsExecutor.shutdownNow()
        phoneDataExecutor.shutdownNow()
        callStateExecutor.shutdownNow()
        callLogExecutor.shutdownNow()
        Hub.service = null
        Hub.notifyUi()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                Prefs.of(this).edit().putBoolean(Prefs.LINK_ENABLED, true).apply()
                begin(
                    intent.getStringExtra(EXTRA_ROLE) ?: ROLE_REMOTE,
                    intent.getStringExtra(EXTRA_DEVICE),
                    intent.getStringExtra(EXTRA_REASON)
                )
            }
            null -> {
                // Android restarted the service after killing it (START_STICKY).
                val prefs = Prefs.of(this)
                if (!running && prefs.getBoolean(Prefs.LINK_ENABLED, false)) {
                    begin(
                        prefs.getString(Prefs.ROLE, ROLE_REMOTE) ?: ROLE_REMOTE,
                        prefs.getString(Prefs.PEER_DEVICE, null),
                        "after Android stopped it"
                    )
                } else if (!running) {
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                Prefs.of(this).edit().putBoolean(Prefs.LINK_ENABLED, false).apply()
                shutdown()
                stopSelf()
            }
            ACTION_ANSWER, ACTION_REJECT, ACTION_HANGUP -> {
                if (!running) stopSelf()
                else if (validNotificationCallAction(intent)) {
                    when (intent.action) {
                        ACTION_ANSWER -> answer()
                        ACTION_REJECT -> reject()
                        ACTION_HANGUP -> hangUp()
                    }
                } else Hub.log("Ignored stale notification action for a different SIM call")
            }
            ACTION_AUDIO_DOWN, ACTION_AUDIO_UP -> {
                if (running && connected && validNotificationCallAction(intent)) {
                    val delta = if (intent.action == ACTION_AUDIO_UP) 1 else -1
                    Hub.log("Remote audio step: $delta")
                    sendAudioRequest("AUDIO_STEP", delta.toString())
                } else Hub.log("Ignored stale notification volume action")
            }
            ACTION_AUDIO_SPEAKER -> {
                if (running && connected && validNotificationCallAction(intent)) {
                    val target = GatewayAudioRoutePolicy.next(
                        gatewayAudioRoute, gatewayAvailableAudioRoutes)
                    if (target != null) {
                        Hub.log("Remote audio route: $target")
                        requestGatewayRoute(target)
                    } else {
                        gatewayAudioError = "No alternative Gateway call-audio output available"
                        Hub.notifyUi()
                    }
                } else Hub.log("Ignored stale notification audio route action")
            }
            ACTION_CALL_BACK -> {
                nm.cancel(ID_MISSED)
                val number = intent.getStringExtra(EXTRA_NUMBER).orEmpty()
                if (running && number.isNotEmpty()) dial(number, intent.getStringExtra(EXTRA_NAME).orEmpty())
                else if (!running) stopSelf()
            }
        }
        Hub.notifyUi()
        return if (running) START_STICKY else START_NOT_STICKY
    }

    private fun begin(newRole: String, device: String?, reason: String?) {
        if (running) shutdown()
        role = newRole
        deviceAddress = device
        running = true
        connectionState = "Starting…"
        rxTotal.set(0L); txTotal.set(0L); lastRxSample = 0L; lastTxSample = 0L
        downloadBytesPerSecond = 0L; uploadBytesPerSecond = 0L
        trafficNotificationGate.reset()
        try {
            goForeground()
        } catch (e: Exception) {
            // Android can refuse a foreground service started from the background.
            running = false
            connectionState = "Stopped"
            Hub.log("Android didn't allow PCL to start ${reason ?: ""}: ${e.message ?: e.javaClass.simpleName}. Open PCL and press Start.")
            stopSelf()
            return
        }
        if (reason != null) Hub.log("Link restarted $reason")
        trafficHandler.removeCallbacks(trafficSampler)
        trafficHandler.postDelayed(trafficSampler, TRAFFIC_SAMPLE_MS)
        // Establish a generation before scheduling background provider reads.
        startWorker()
        if (role == ROLE_GATEWAY) registerPhoneReceiver()
        registerBluetoothDisconnectReceiver()
    }

    // ---------------------------------------------------------------- public actions (UI)

    /** A lock-screen action is valid only for the call that opened that screen. */
    fun currentIncomingToken(): Long? = activeCallToken.takeIf {
        role == ROLE_REMOTE && connected && callState == CALL_RINGING &&
            !callControlsRestricted && !remoteAlertExpired
    }

    fun answerForCall(token: Long?) {
        if (token != null && currentIncomingToken() == token) answer()
    }

    fun rejectForCall(token: Long?) {
        if (token != null && currentIncomingToken() == token) reject()
    }

    private fun validNotificationCallAction(intent: Intent): Boolean {
        val token = intent.getLongExtra(EXTRA_CALL_TOKEN, 0L)
        val action = intent.action.orEmpty()
        return role == ROLE_REMOTE && token > 0L && activeCallToken == token &&
            !callControlsRestricted && when (action) {
                ACTION_ANSWER, ACTION_REJECT -> currentIncomingToken() == token
                ACTION_HANGUP, ACTION_AUDIO_DOWN, ACTION_AUDIO_UP, ACTION_AUDIO_SPEAKER ->
                    callState == CALL_OFFHOOK
                else -> false
            }
    }

    fun answer() {
        if (role == ROLE_GATEWAY) {
            gatewayAnswer()
        } else {
            // Keep ringing until the Gateway confirms OFFHOOK; a failed answer
            // must not silently dismiss the incoming call.
            requestGateway("ANSWER")
        }
    }

    fun reject() {
        if (role == ROLE_GATEWAY) {
            gatewayEnd(rejectRinging = true)
        } else {
            // Mark Declined only once the Gateway confirms the rejection.
            requestGateway("REJECT")
        }
    }

    fun hangUp() {
        if (role == ROLE_GATEWAY) gatewayEnd() else requestGateway("HANGUP")
    }

    /** [name] is only used for the Remote's call history. */
    fun dial(number: String, name: String = "") {
        if (role == ROLE_GATEWAY) {
            gatewayDial(number)
        } else {
            requestGateway("DIAL", number, displayName = name)
        }
    }

    /** Directed SIM calling is only available with a verified voice account. */
    fun dialWithSim(number: String, name: String, slot: Int) {
        if (slot !in 0..1) {
            callControlError = "FAILED: Invalid SIM slot"
            Hub.notifyUi()
            return
        }
        if (role == ROLE_GATEWAY) {
            gatewayDial(number, slot)
        } else if (peerProtocol == null || peerProtocol!! < 9) {
            callControlError = "FAILED: Update the Gateway to support verified SIM selection"
            Hub.notifyUi()
        } else if (slot !in availableSimSlots) {
            callControlError = "FAILED: Selected SIM does not have a verified voice account"
            Hub.notifyUi()
        } else {
            requestGateway("DIAL_SIM", number, slot, displayName = name)
        }
    }

    internal fun advancedSnapshot(): AdvancedSnapshot =
        writer?.takeIf { hasSecureLink() && it.peerSupportsAdvancedCalls }?.advanced?.snapshot ?: AdvancedSnapshot(0,emptyList())

    internal fun advancedStatus(): String = writer?.advanced?.status.orEmpty()
    internal fun advancedBusy(): Boolean = writer?.advanced?.busy() == true

    /** Only a matching secure socket can receive call-specific Telecom state. */
    internal fun publishAdvancedCalls() {
        trafficHandler.post { liveVoice.validate() }
        val w = writer ?: return
        if (role != ROLE_GATEWAY || !hasSecureLink() || !w.peerSupportsAdvancedCalls) return
        val state = GatewayInCallService.snapshot
        sendFor(w, "ADV_STATE", state.revision.toString(), state.wire())
    }

    internal fun requestAdvanced(id: Long, action: Int, digit: String) {
        val w = writer ?: return
        if (role != ROLE_REMOTE || !hasSecureLink() || !w.peerSupportsAdvancedCalls) return
        val request = w.advanced.begin(id, action, digit) ?: return
        sendFor(w, "ADV_REQUEST", request.sequence.toString(), request.revision.toString(),
            request.id.toString(), request.action.toString(), request.digit)
        trafficHandler.postDelayed({
            if (writer === w && w.advanced.finish(request.sequence, "No confirmation from Gateway")) Hub.notifyUi()
        }, 7_000L)
        Hub.notifyUi()
    }

    fun hasSecureLink(): Boolean = connected && helloReceived && peerProtocol == Protocol.VERSION && writer?.secure == true

    /** Explicit link round trip; it is not a test of cellular audio quality. */
    fun canTestLink(): Boolean {
        val w = writer ?: return false
        return connected && helloReceived && peerProtocol == Protocol.VERSION &&
            w.peerSupportsLinkProbe && !w.linkHealth.testing()
    }

    fun linkTestStatus(): String {
        val w = writer
        return when {
            !connected || w == null -> "Not connected"
            !helloReceived -> "Waiting for peer"
            !w.peerSupportsLinkProbe -> "Update both phones to test the link"
            else -> w.linkHealth.description()
        }
    }

    fun testLink() {
        val w = writer ?: return
        if (!canTestLink() || writer !== w) return
        val id = w.linkHealth.begin(SystemClock.elapsedRealtime()) ?: return
        sendFor(w, "LINK_PING", id.toString())
        trafficHandler.postDelayed({
            if (writer === w && w.linkHealth.expire(id, SystemClock.elapsedRealtime())) Hub.notifyUi()
        }, 5_000L)
        Hub.notifyUi()
    }

    /** Ask the Gateway to refresh the Remote's offline contact cache. */
    fun syncContacts() {
        if (role == ROLE_GATEWAY) {
            sendContacts()
        } else if (!connected || !helloReceived || peerProtocol != Protocol.VERSION) {
            Hub.log("Contact sync unavailable: Bluetooth handshake is incomplete")
        } else {
            val w = writer ?: return
            // A manual retry is still possible if a previous request never completed.
            w.contactRequestGate.claim(w)
            sendFor(w, "SYNC_CONTACTS")
            Hub.log("Requested contact sync from Gateway")
        }
    }

    private fun requestGateway(command: String, argument: String = "", selectedSlot: Int? = null, displayName: String = ""): Boolean {
        if (!connected || !helloReceived || peerProtocol != Protocol.VERSION) {
            callControlError = "FAILED: Connect two phones running the same PCL version"
            Hub.notifyUi()
            return false
        }
        if (callControlsRestricted) {
            callControlError = "FAILED: Concurrent SIM calls must be handled on the Gateway"
            Hub.notifyUi()
            return false
        }
        if (command in setOf("ANSWER", "REJECT", "HANGUP") && activeCallToken == null) {
            callControlError = "FAILED: Gateway call identity is not synchronized"
            Hub.notifyUi()
            return false
        }
        if (command == "DIAL_SIM" && selectedSlot == null) {
            callControlError = "FAILED: No SIM selected"
            Hub.notifyUi()
            return false
        }
        // No duplicate requests. Allow Reject/Hangup to supersede a pending
        // Answer/Dial so the caller can still stop an unwanted call.
        if (pendingCallCommand != null) {
            if (pendingCallCommand == command || command !in setOf("REJECT", "HANGUP")) {
                Hub.log("Call-control request already pending")
                return false
            }
            clearPendingCall()
        }
        val request = ++callControlRequest
        pendingCallCommand = command
        pendingCallToken = if (command in setOf("ANSWER", "REJECT", "HANGUP")) activeCallToken else null
        pendingCallAccepted = false
        // Set ownership before sending: the Bluetooth reader can receive OFFHOOK/IDLE
        // before answer()/reject() returns on the UI thread.
        pendingAnswer = command == "ANSWER"
        pendingReject = command == "REJECT"
        if (command in setOf("DIAL", "DIAL_SIM")) {
            CallHistory.onDialRequested(argument, displayName)
            simDialAt = SystemClock.elapsedRealtime()
        }
        callControlError = "PENDING: Waiting for Gateway confirmation"
        when (command) {
            "DIAL" -> send(command, argument, request.toString())
            "DIAL_SIM" -> send(command, argument, selectedSlot.toString(), request.toString())
            else -> send(command, request.toString(), pendingCallToken?.toString().orEmpty())
        }
        trafficHandler.postDelayed({
            if (request == callControlRequest && callControlError?.startsWith("PENDING:") == true) {
                callControlError = "FAILED: Gateway did not confirm the call state"
                clearPendingCall()
                Hub.log("Call control timed out: $command")
                Hub.notifyUi()
            }
        }, CALL_CONTROL_TIMEOUT_MS)
        Hub.notifyUi()
        return true
    }

    private fun clearPendingCall() {
        if (pendingCallCommand in setOf("DIAL", "DIAL_SIM")) {
            CallHistory.onDialFailed()
            simDialAt = 0L
        }
        pendingCallCommand = null
        pendingCallToken = null
        pendingCallAccepted = false
        pendingDeclineRecord = null
        pendingAnswer = false
        pendingReject = false
    }

    /** Prevent the Remote from claiming calls before its correlated ACK and OFFHOOK. */
    private fun remoteOwnsPendingCall(): Boolean = RemoteCallOwnershipPolicy.claims(
        pendingAnswer, pendingCallCommand, pendingCallAccepted, callState,
        simDialAt, SystemClock.elapsedRealtime(), DIAL_WINDOW_MS
    )

    /** A protocol acknowledgement is not proof that the telephone changed state. */
    private fun confirmCallState() {
        val confirmed = CallControlProtocol.stateConfirmed(pendingCallCommand, callState)
        if (confirmed && pendingCallAccepted) {
            if (pendingCallCommand in setOf("DIAL", "DIAL_SIM")) simDialAt = 0L
            pendingCallCommand = null
            pendingCallToken = null
            pendingCallAccepted = false
            pendingDeclineRecord = null
            pendingAnswer = false
            pendingReject = false
            callControlError = null
        }
    }

    // ---------------------------------------------------------------- connection

    private fun startWorker() {
        val gen = ++generation
        worker = Thread({ workerLoop(gen) }, "pcl-link").also { it.start() }
    }

    private val retryWait = LinkRetryWait()

    private fun alive(gen: Int) = running && gen == generation

    private fun workerLoop(gen: Int) {
        // Failed client connection attempts back off exponentially to reduce wakeups
        // and log churn when the peer is out of range or Bluetooth is unavailable.
        // A healthy session resets the delay so ordinary reconnects remain quick.
        var retryDelayMs = 3_000L
        while (alive(gen)) {
            var s: BluetoothSocket? = null
            var sessionStartedAt = 0L
            try {
                s = if (role == ROLE_GATEWAY) acceptOne(gen) else connectOnce(gen)
                if (s != null && alive(gen)) {
                    sessionStartedAt = SystemClock.elapsedRealtime()
                    runSession(s, gen)
                }
            } catch (e: Exception) {
                if (alive(gen)) Hub.log("Link: ${e.message}")
            } finally {
                try {
                    s?.close()
                } catch (e: Exception) {
                }
            }
            if (!alive(gen)) break
            if (sessionStartedAt != 0L && SystemClock.elapsedRealtime() - sessionStartedAt >= 15_000L) {
                retryDelayMs = 3_000L
            }
            val waitMs = retryDelayMs
            setConn(false, if (role == ROLE_GATEWAY) "Disconnected – waiting again…"
                else "Disconnected – retrying in ${waitMs / 1000}s…")
            try {
                // Bluetooth coming back, or the other phone in reach, ends the wait at once.
                retryDelayMs = linkPolicy.nextDelay(retryDelayMs, retryWait.await(waitMs))
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun adapter(): BluetoothAdapter {
        val a = getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("This phone has no Bluetooth")
        if (!a.isEnabled) throw IOException("Bluetooth is OFF – turn it on")
        return a
    }

    @SuppressLint("MissingPermission")
    private fun deviceName(a: BluetoothAdapter, address: String): String =
        try { a.getRemoteDevice(address).name } catch (_: Exception) { null } ?: address

    /** Gateway: waits for the selected Remote. Connections from any other paired device are refused. */
    @SuppressLint("MissingPermission")
    private fun acceptOne(gen: Int): BluetoothSocket? {
        val a = adapter()
        val allowed = deviceAddress
            ?: throw IOException("No Remote phone selected – choose it on the Home screen")
        setConn(false, "Waiting for ${deviceName(a, allowed)}…")
        val ss = a.listenUsingRfcommWithServiceRecord(Protocol.SERVICE_NAME, Protocol.SERVICE_UUID)
        serverSocket = ss
        try {
            while (alive(gen)) {
                val s = ss.accept()
                if (!alive(gen)) {
                    s.close()
                    return null
                }
                val from = s.remoteDevice.address
                if (from.equals(allowed, ignoreCase = true)) return s
                Hub.log("Refused Bluetooth connection from ${deviceName(a, from)}: it isn't the selected Remote")
                try {
                    s.close()
                } catch (e: Exception) {
                }
            }
            return null
        } finally {
            try {
                ss.close()
            } catch (e: Exception) {
            }
            if (serverSocket === ss) serverSocket = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectOnce(gen: Int): BluetoothSocket {
        val a = adapter()
        val addr = deviceAddress ?: throw IOException("No gateway phone selected")
        val dev = a.getRemoteDevice(addr)
        setConn(false, "Connecting to ${dev.name ?: addr}…")
        val s = dev.createRfcommSocketToServiceRecord(Protocol.SERVICE_UUID)
        if (!alive(gen)) {
            s.close()
            throw IOException("Bluetooth session replaced")
        }
        socket = s
        try {
            s.connect()
        } catch (e: IOException) {
            throw IOException("Can't reach gateway (is PCL started there?)")
        }
        return s
    }

    @SuppressLint("MissingPermission")
    private fun runSession(s: BluetoothSocket, gen: Int) {
        if (!alive(gen)) {
            s.close()
            return
        }
        socket = s
        var secure: SecureStreams? = null
        var rawInput: java.io.InputStream? = null
        try {
        withFrameWriter(openOutput = {
            val peerAddress = deviceAddress ?: throw IOException("No paired phone selected")
            val key = SecurePairingStore.load(this, peerAddress)
            if (key == null) s.outputStream else {
                val done = AtomicBoolean(false)
                val deadline = Runnable { if (done.compareAndSet(false, true)) runCatching { s.close() } }
                trafficHandler.postDelayed(deadline, 8_000L)
                try {
                    secure = SecureStreams.establish(s.inputStream, s.outputStream, key, role == ROLE_REMOTE)
                    if (!done.compareAndSet(false, true) || !alive(gen) || socket !== s)
                        throw IOException("Secure link handshake expired")
                    rawInput = secure!!.input
                    secure!!.output
                } finally {
                    key.fill(0)
                    done.set(true)
                    trafficHandler.removeCallbacks(deadline)
                }
            }
        }, run = { w ->
            // Opening the stream may outlive a replaced or stopped session.
            if (!alive(gen) || socket !== s) return@withFrameWriter
            // Reset peer authorization before publishing the writer to other threads.
            helloReceived = false
            peerProtocol = null
            peerAppVersion = ""
            peerRefreshesCallState = false
            peerSupportsQueryIds = false
            w.secure = secure != null
            writer = w
            val peer = try {
                s.remoteDevice.name ?: s.remoteDevice.address
            } catch (e: Exception) {
                "peer"
            }
            setConn(true, "Connected to $peer")
            clearPendingCall()
            // The Gateway's first CALL after a fresh Remote session is a snapshot,
            // not evidence of a newly started ringing or outgoing call. This also
            // protects process recreation where no disconnect callback ran.
            if (role == ROLE_REMOTE) CallHistory.onLinkLost()
            send("HELLO", role, Protocol.VERSION.toString(), appVersion,
                Protocol.CALL_STATE_REFRESH, Protocol.CALL_STATE_REFRESH_ID, Protocol.LINK_PROBE, Protocol.ADVANCED_CALLS, Protocol.LIVE_VOICE)
            // Wait for a compatible HELLO before sending any call/contact information.
            val input = FrameReader(DataInputStream(BufferedInputStream(rawInput ?: s.inputStream, 16384)))
            val contactSnapshot = ContactReceiveSnapshot()
            while (alive(gen) && connected && socket === s) {
                input.read()
                if (!alive(gen) || !connected || socket !== s) break
                rxTotal.addAndGet(input.length.toLong() + 5L)
                when (input.type) {
                    Protocol.TYPE_CMD -> handleCommand(input.command(), w, gen, contactSnapshot)
                }
            }
        }) { w ->
            // Only the owner of the *current* session may clear live state.
            // An old reader can terminate after a new generation has connected.
            // Output setup can fail before a writer exists, so use socket ownership then.
            if (ownsFrameSession(socket, s, writer, w, alive(gen))) {
                writer = null
                w?.let { old -> trafficHandler.post { GatewayInCallService.instance?.cancelRemote(old); liveVoice.disconnected(old) } }
                if (socket === s) socket = null
                connected = false
                clearPendingAudioRequests()
                gatewayAudioError = null
                cancelRouteVerification()
                if (role == ROLE_GATEWAY) releaseGatewayAudioRoute()
                gatewayAvailableAudioRoutes = emptySet()
                gatewayAudioRoute = "UNKNOWN"
                w?.let {
                    it.contactSendGate.clear(it)
                    it.contactRequestGate.clear(it)
                }
                helloReceived = false
                peerSupportsQueryIds = false
                if (role == ROLE_REMOTE) {
                    if (callControlError?.startsWith("PENDING:") == true) callControlError = "FAILED: Connection lost before Gateway confirmation"
                    clearPendingCall()
                    clearRemoteIncomingAlert()
                    CallHistory.onLinkLost()
                    callState = CALL_IDLE
                    activeCallToken = null
                    callControlsRestricted = false
                    callNumber = ""
                    callName = ""
                    callDirection = ""
                    callSimIdentity = null
                    availableSimSlots = emptySet()
                    simCallHere = false
                    simCallOnGateway = false
                    simDialAt = 0L
                }
            }
        }
        } finally {
            secure?.close()
        }
    }

    private val bluetoothDisconnectReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            if (running && !connected && LinkRetryWait.shouldRetryNow(
                    bluetoothOn = intent.action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                        intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) ==
                        BluetoothAdapter.STATE_ON,
                    connectedAddress = if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED)
                        intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.address
                        else null,
                    peerAddress = deviceAddress)) {
                retryWait.wake()
                return
            }
            val session = socket ?: return
            if (!running || role != ROLE_REMOTE || !connected) return
            val lost = when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> intent.getIntExtra(
                    BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
                ) in setOf(BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    // RFCOMM uses classic Bluetooth; a separate LE link may disconnect first.
                    val isLe = Build.VERSION.SDK_INT >= 33 && intent.getIntExtra(
                        BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO
                    ) == BluetoothDevice.TRANSPORT_LE
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    !isLe && device == session.remoteDevice
                }
                else -> false
            }
            if (!lost || socket !== session) return
            connected = false
            clearRemoteIncomingAlert()
            Hub.log("Selected Bluetooth link disconnected")
            runCatching { session.close() }
        }
    }

    private fun registerBluetoothDisconnectReceiver() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(bluetoothDisconnectReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(bluetoothDisconnectReceiver, filter)
            }
            bluetoothReceiverRegistered = true
        } catch (e: RuntimeException) {
            Hub.log("Bluetooth disconnect broadcasts unavailable: ${e.javaClass.simpleName}")
        }
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (e: Exception) {
        }
        socket = null
    }

    private fun shutdown() {
        if (!running && worker == null) return
        running = false
        if (role == ROLE_REMOTE) {
            clearRemoteIncomingAlert()
            CallHistory.onLinkLost()
        }
        if (bluetoothReceiverRegistered) {
            runCatching { unregisterReceiver(bluetoothDisconnectReceiver) }
            bluetoothReceiverRegistered = false
        }
        pendingCallLogTasks.forEach(trafficHandler::removeCallbacks)
        pendingCallLogTasks.clear()
        callLogExecutor.queue.clear()
        trafficHandler.removeCallbacks(trafficSampler)
        trafficHandler.removeCallbacks(gatewayPhoneStateRecheck)
        gatewayRecheckInFlight.set(false)
        downloadBytesPerSecond = 0L; uploadBytesPerSecond = 0L
        generation++
        try {
            serverSocket?.close()
        } catch (e: Exception) {
        }
        liveVoice.stop("Link stopped")
        val oldWriter = writer
        closeSocket()
        oldWriter?.let { old -> trafficHandler.post { GatewayInCallService.instance?.cancelRemote(old) } }
        worker?.interrupt()
        worker = null
        writer = null
        connected = false
        clearPendingCall()
        clearPendingAudioRequests()
        gatewayAudioError = null
        cancelRouteVerification()
        releaseGatewayAudioRoute()
        gatewayAvailableAudioRoutes = emptySet()
        gatewayAudioRoute = "UNKNOWN"
        stopRinging()
        verifiedSimSlots = emptySet()
        if (receiverRegistered) {
            try {
                unregisterReceiver(phoneReceiver)
            } catch (e: Exception) {
            }
            receiverRegistered = false
        }
        unregisterGatewayCallStateCallback()
        nm.cancel(ID_INCOMING)
        stopForeground(STOP_FOREGROUND_REMOVE)
        connectionState = "Stopped"
        callState = CALL_IDLE
        activeCallToken = null
        simCallStartedMs = 0L
        callNumber = ""
        callName = ""
        callDirection = ""
        callSimIdentity = null
        callWaitingSeen = false
        multipleActiveSimCalls = false
        callControlsRestricted = false
        simCallHere = false
        simCallOnGateway = false
        simDialAt = 0L
        Hub.log("Stopped")
    }

    private fun send(vararg parts: String) = sendFor(null, *parts)

    private fun sendFor(expectedWriter: FrameWriter?, vararg parts: String) {
        val w = writer
        if (expectedWriter != null && w !== expectedWriter) return
        if (w == null) {
            Hub.log("Not connected – command not sent")
            return
        }
        val sessionSocket = socket
        val isHello = parts.firstOrNull() == "HELLO"
        if (!isHello && (!helloReceived || peerProtocol != Protocol.VERSION)) return
        val msg = parts.joinToString("|") { it.replace('|', '/') }
        val payload = WireFrame.encode(msg)
        if (payload == null) {
            // The peer would drop the whole link on an oversized frame.
            Hub.log("Not sent: ${parts.firstOrNull()} message is too large")
            return
        }
        try {
            io.execute {
                // Never write commands to a replaced session's old socket.
                if (writer !== w || !connected && !isHello ||
                    !isHello && (!helloReceived || peerProtocol != Protocol.VERSION)) return@execute
                try {
                    txTotal.addAndGet(w.writeCmd(payload))
                } catch (e: Exception) {
                    Hub.log("Send failed: ${e.javaClass.simpleName}")
                    // An old writer must not close the new Bluetooth session.
                    if (writer === w) closeSocket()
                }
            }
        } catch (_: RejectedExecutionException) {
            // Never silently drop a call command or write to the replacement socket.
            // A saturated queue means this session cannot deliver ordered commands.
            if (running && writer === w && socket === sessionSocket) {
                Hub.log("Link write queue full; reconnecting")
                runCatching { sessionSocket?.close() }
            }
        }
    }

    /** One queued audio frame per socket, never block or fill the ordered call-control queue. */
    private fun sendVoiceFrame(w: FrameWriter, lease: Long, packet: ByteArray) {
        if (!liveVoice.owns(w, lease) || io.queue.isNotEmpty() || !w.voiceQueued.compareAndSet(false,true)) return
        val payload = WireFrame.encode("VOICE_FRAME|$lease|" + Base64.encodeToString(packet, Base64.NO_WRAP))
        if (payload == null) { w.voiceQueued.set(false); return }
        try {
            io.execute {
                try {
                    if (writer === w && connected && liveVoice.owns(w, lease)) txTotal.addAndGet(w.writeCmd(payload))
                } catch (_: Exception) {
                    if (writer === w) closeSocket()
                } finally { w.voiceQueued.set(false) }
            }
        } catch (_: RejectedExecutionException) { w.voiceQueued.set(false) }
    }

    private fun handleCommand(msg: String, sessionWriter: FrameWriter, sessionGeneration: Int, contactSnapshot: ContactReceiveSnapshot) {
        // A previously blocked reader must never mutate the newly connected session.
        if (!running || !connected || writer !== sessionWriter || generation != sessionGeneration) return
        val p = WireFrame.commandParts(msg)
        val cmd = p[0]
        val arg1 = p.getOrElse(1) { "" }
        // Strict SIM-only allowlist; reject unsupported and wrong-role commands.
        if (cmd != "HELLO" && !((role == ROLE_GATEWAY && cmd in Commands.GATEWAY_HANDLES) ||
            (role == ROLE_REMOTE && cmd in Commands.REMOTE_HANDLES))) {
            Hub.log("Ignored $cmd: the ${if (role == ROLE_GATEWAY) "Gateway" else "Remote"} doesn't handle it")
            return
        }
        if (cmd != "HELLO" && (!helloReceived || peerProtocol != Protocol.VERSION)) {
            Hub.log("Ignored $cmd: peer protocol handshake is incomplete or incompatible")
            return
        }
        when (cmd) {
            "HELLO" -> {
                peerProtocol = p.getOrNull(2)?.toIntOrNull()
                peerAppVersion = p.getOrNull(3).orEmpty().take(20)
                peerRefreshesCallState = p.getOrNull(4) == Protocol.CALL_STATE_REFRESH
                peerSupportsQueryIds = peerRefreshesCallState &&
                    p.getOrNull(5) == Protocol.CALL_STATE_REFRESH_ID
                helloReceived = CallControlProtocol.peerRoleMatches(role, arg1)
                Hub.log("Peer is the $arg1 phone (PCL ${peerAppVersion.ifEmpty { "older version" }})")
                versionWarning?.let { Hub.log("Version mismatch: $it") }
                if (!helloReceived) {
                    Hub.log("Unexpected Bluetooth peer role; closing connection")
                    closeSocket()
                    return
                }
                if (peerProtocol != Protocol.VERSION) {
                    Hub.log("Incompatible protocol; call commands disabled until both phones update")
                    return
                }
                sessionWriter.peerSupportsLinkProbe = p.getOrNull(6) == Protocol.LINK_PROBE
                sessionWriter.peerSupportsAdvancedCalls = p.getOrNull(7) == Protocol.ADVANCED_CALLS
                sessionWriter.peerSupportsLiveVoice = p.getOrNull(8) == Protocol.LIVE_VOICE
                if (role == ROLE_GATEWAY) {
                    sendCallState()
                    sendContactsFingerprint()
                    publishAdvancedCalls()
                    sendPendingSimEnrichment()
                    gatewayAudioStatus()
                }
            }
            "VOICE_FRAME" -> {
                if (sessionWriter.secure && sessionWriter.peerSupportsLiveVoice) liveVoice.receive(sessionWriter, p)
            }
            "VOICE_OFFER", "VOICE_READY", "VOICE_GO", "VOICE_ACTIVE", "VOICE_STOP" -> {
                if (!sessionWriter.secure || !sessionWriter.peerSupportsLiveVoice) return
                trafficHandler.post {
                    if (writer === sessionWriter && generation == sessionGeneration && hasSecureLink())
                        liveVoice.onControl(sessionWriter, p)
                }
            }
            "ADV_STATE" -> {
                if (!sessionWriter.secure || !sessionWriter.peerSupportsAdvancedCalls || p.size != 3) return
                val state = AdvancedSnapshot.parse(arg1, p[2]) ?: return
                if (sessionWriter.advanced.update(state)) { Hub.notifyUi(); trafficHandler.post { liveVoice.validate() } }
            }
            "ADV_RESULT" -> {
                if (!sessionWriter.secure || !sessionWriter.peerSupportsAdvancedCalls || p.size != 3) return
                val seq = arg1.toLongOrNull() ?: return
                val outcome = p[2].take(80)
                if (sessionWriter.advanced.finish(seq,outcome)) Hub.notifyUi()
            }
            "ADV_REQUEST" -> {
                if (!sessionWriter.secure || !sessionWriter.peerSupportsAdvancedCalls || p.size != 6) return
                val seq = arg1.toLongOrNull()?.takeIf { it > 0 } ?: return
                val revision = p[2].toLongOrNull()?.takeIf { it > 0 } ?: return
                val id = p[3].toLongOrNull()?.takeIf { it > 0 } ?: return
                val action = p[4].toIntOrNull()?.takeIf { it in setOf(1,2,4,8,16,32,64) } ?: return
                val digit = p[5]
                if (if (action == AdvancedCallPolicy.DTMF) !AdvancedCallPolicy.digit(digit) else digit.isNotEmpty()) return
                if (!sessionWriter.advanced.accept(seq)) return
                trafficHandler.post {
                    if (!running || writer !== sessionWriter || generation != sessionGeneration || !hasSecureLink()) return@post
                    val bridge = GatewayInCallService.instance
                    if (bridge == null || !GatewayInCallService.isDefault(this)) {
                        sendFor(sessionWriter,"ADV_RESULT",seq.toString(),"Gateway dialer authorization required")
                    } else bridge.executeRemote(sessionWriter,revision,id,action,digit) { outcome ->
                        sendFor(sessionWriter,"ADV_RESULT",seq.toString(),outcome)
                    }
                }
            }
            "LINK_PING" -> {
                if (!sessionWriter.peerSupportsLinkProbe || p.size != 2) return
                val id = arg1.toLongOrNull() ?: return
                if (sessionWriter.linkHealth.allowReply(id, SystemClock.elapsedRealtime()))
                    sendFor(sessionWriter, "LINK_PONG", id.toString())
            }
            "LINK_PONG" -> {
                if (!sessionWriter.peerSupportsLinkProbe || p.size != 2) return
                val id = arg1.toLongOrNull() ?: return
                if (sessionWriter.linkHealth.complete(id, SystemClock.elapsedRealtime())) Hub.notifyUi()
            }
            // gateway -> remote
            "CALL" -> {
                val previousState = callState
                val nextState = arg1.takeIf { it in setOf(CALL_IDLE, CALL_RINGING, CALL_OFFHOOK) } ?: return
                val nextToken = p.getOrNull(9)?.toLongOrNull()?.takeIf { it > 0L }
                val restricted = p.getOrNull(10) == "1"
                val refresh = p.getOrNull(11) == "1"
                if (refresh && previousState == CALL_RINGING && nextState == CALL_RINGING &&
                    nextToken == activeCallToken && restricted == callControlsRestricted) {
                    val responseId = p.getOrNull(12)?.toLongOrNull()
                    synchronized(ringingLock) {
                        if (peerSupportsQueryIds) {
                            ringDeadline?.confirmQuery(responseId, pendingRingQueryId,
                                SystemClock.elapsedRealtime())
                        }
                    }
                    return
                }
                val newRing = nextState == CALL_RINGING &&
                    (previousState != CALL_RINGING || nextToken != activeCallToken)
                if (newRing) {
                    stopSimRinging()
                    remoteAlertExpired = false
                }
                if (nextState != CALL_IDLE && activeCallToken != null && nextToken != null &&
                    activeCallToken != nextToken && pendingCallToken != null) {
                    callControlError = "FAILED: Call changed before Gateway confirmation"
                    Hub.log("Canceled call control for superseded SIM call")
                    clearPendingCall()
                }
                callState = nextState
                activeCallToken = if (nextState == CALL_IDLE) null else nextToken
                val wasRestricted = callControlsRestricted
                callControlsRestricted = restricted
                // Stop the ringtone before potentially slow synchronous call-history I/O.
                if (callState != CALL_RINGING || callControlsRestricted) stopSimRinging()
                // Under SIM ambiguity, discard the uncertain tracker timeline.
                if (callControlsRestricted && !wasRestricted) CallHistory.onLinkLost()
                if (callState == CALL_RINGING && pendingCallCommand == null) callControlError = null
                callNumber = CallerId.asDialable(p.getOrElse(2) { "" })
                val receivedName = p.getOrElse(3) { "" }.trim()
                // Generic dialer placeholders are not contact names. When the
                // Gateway supplied a number, display that number on the Remote.
                callName = CallerId.asName(receivedName).ifEmpty {
                    if (callNumber.isBlank() && CallerId.isPrivate(receivedName))
                        CallerId.PRIVATE else ""
                }
                // Don't read the entire contacts provider on the Bluetooth socket
                // reader or infer a dialable number from a name-only CALL packet.
                // The Gateway can supply verified numbers asynchronously.
                callDirection = p.getOrElse(4) { "" }
                val slot = p.getOrNull(5)?.toIntOrNull()?.takeIf { it in 0..3 }
                callSimIdentity = slot?.let {
                    SimCallIdentity(it, p.getOrNull(6)?.let(::decodeText).orEmpty(),
                        p.getOrNull(7)?.let(::decodeText).orEmpty())
                }
                availableSimSlots = p.getOrNull(8).orEmpty().split(",")
                    .mapNotNull { it.toIntOrNull()?.takeIf { index -> index in 0..1 } }
                    .toSet()
                val savedCall = if (callControlsRestricted) null else
                    CallHistory.onSimState(callState, callNumber, callName, callSimIdentity,
                        p.getOrNull(9)?.toLongOrNull()?.takeIf { it > 0L })
                // The Gateway's IDLE may arrive before the Reject ACK. Keep the
                // saved Missed candidate for a verified, exactly-matched correction.
                if (pendingReject && !pendingCallAccepted &&
                    previousState == CALL_RINGING && callState == CALL_IDLE &&
                    savedCall?.type == CallHistory.Type.MISSED) {
                    pendingDeclineRecord = savedCall
                }

                onRemoteCallUpdate(previousState, newRing)
                confirmCallState()
            }
            "CALL_LOGGED" -> {
                val started = arg1.toLongOrNull() ?: return
                val direction = p.getOrNull(8).orEmpty()
                val id = p.getOrNull(9).orEmpty()
                if (direction !in setOf("INCOMING", "OUTGOING") ||
                    id != "${started}_${direction}") return
                val number = CallerId.asDialable(p.getOrNull(2)?.let(::decodeText))
                val name = p.getOrNull(3)?.let(::decodeText).orEmpty()
                val withheld = p.getOrNull(4) == "1"
                val slot = p.getOrNull(5)?.toIntOrNull()?.takeIf { it in 0..3 }
                val sim = slot?.let {
                    SimCallIdentity(it, p.getOrNull(6)?.let(::decodeText).orEmpty(),
                        p.getOrNull(7)?.let(::decodeText).orEmpty())
                }
                if (CallHistory.amendSim(started, number, name, withheld, sim, direction) != null) {
                    send("CALL_LOG_ACK", id)
                    Hub.log("Verified SIM call history updated")
                }
                Hub.notifyUi()
            }
            "CALL_LOG_ACK" -> {
                if (role == ROLE_GATEWAY) PendingSimEnrichment.acknowledge(this, arg1)
            }
            // remote -> gateway
            "ANSWER" -> {
                callControlError = null
                if (gatewayTokenMatches(p.getOrNull(2))) gatewayAnswer()
                else callControlError = "FAILED: Incoming call changed before Answer arrived"
                sendCallResult(p.getOrNull(1).orEmpty())
            }
            "REJECT", "HANGUP" -> {
                callControlError = null
                if (gatewayTokenMatches(p.getOrNull(2))) gatewayEnd(rejectRinging = cmd == "REJECT")
                else callControlError = "FAILED: SIM call changed before $cmd arrived"
                sendCallResult(p.getOrNull(1).orEmpty())
            }
            "DIAL" -> { callControlError = null; gatewayDial(arg1); sendCallResult(p.getOrNull(2).orEmpty()) }
            "DIAL_SIM" -> {
                callControlError = null
                val slot = p.getOrNull(2)?.toIntOrNull()?.takeIf { it in 0..1 }
                if (slot == null) callControlError = "FAILED: Invalid SIM slot"
                else gatewayDial(arg1, slot)
                sendCallResult(p.getOrNull(3).orEmpty())
            }
            "SYNC_CONTACTS" -> sendContacts()
            "AUDIO_QUERY" -> gatewayAudioStatus()
            "CALL_STATE_QUERY" -> {
                if (!peerRefreshesCallState) return
                val requestId = arg1.toLongOrNull()?.takeIf { it > 0L }
                val session = writer
                val sessionGeneration = generation
                try {
                    callStateExecutor.execute {
                        val observed = currentGatewayPhoneState()
                        trafficHandler.post {
                            if (!running || !connected || session == null ||
                                writer !== session || generation != sessionGeneration ||
                                observed == null) return@post
                            when {
                                observed == callState -> sendCallState(refresh = true,
                                    queryId = if (peerSupportsQueryIds) requestId else null)
                                callState != CALL_IDLE || observed == CALL_RINGING ->
                                    applyGatewayPhoneState(observed, null)
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    Hub.log("Gateway call-state query unavailable during shutdown")
                }
            }
            "AUDIO_MODE" -> if (gatewayAudioCommandAllowed(p.getOrNull(3), "MODE",
                    p.getOrNull(2).orEmpty())) gatewaySetVolumeMode(arg1, p.getOrNull(2).orEmpty())
            "AUDIO_VOLUME" -> if (gatewayAudioCommandAllowed(p.getOrNull(3), "VOLUME",
                    p.getOrNull(2).orEmpty())) gatewaySetAudioVolume(arg1, p.getOrNull(2).orEmpty())
            "AUDIO_STEP" -> if (gatewayAudioCommandAllowed(p.getOrNull(3), "STEP",
                    p.getOrNull(2).orEmpty())) gatewayAudioStep(arg1, p.getOrNull(2).orEmpty())
            "AUDIO_ROUTE" -> if (gatewayAudioCommandAllowed(p.getOrNull(3), "ROUTE",
                    p.getOrNull(2).orEmpty())) gatewaySetAudioRoute(arg1, p.getOrNull(2).orEmpty())
            "AUDIO_RESULT" -> {
                val id = p.getOrNull(3).orEmpty()
                val outcome = p.getOrNull(2).orEmpty()
                if (arg1 == "ROUTE" && outcome == "PENDING") {
                    Hub.log("Gateway audio route pending verification")
                    return
                }
                val timeout = pendingAudioRequests.remove(id)
                if (timeout != null) {
                    audioTimeoutHandler.removeCallbacks(timeout)
                    if (id == latestAudioRequestId) {
                        gatewayAudioError = if (outcome == "APPLIED") null
                            else "Gateway $arg1: $outcome"
                    }
                    Hub.log("Gateway audio result: ${arg1} — $outcome")
                } else {
                    Hub.log("Ignoring stale audio acknowledgement")
                }
            }
            "AUDIO_STATUS" -> {
                gatewayVolume = (arg1.toIntOrNull() ?: 0).coerceAtLeast(0)
                gatewayMaxVolume = (p.getOrNull(2)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                gatewayAudioRoute = p.getOrNull(3).orEmpty().takeIf { it in setOf("SPEAKER", "EARPIECE", "BLUETOOTH", "WIRED_HEADSET") } ?: "UNKNOWN"
                gatewayVolumeMode = p.getOrNull(4).orEmpty().takeIf { it in volumeModes } ?: "AUTO"
                gatewayAvailableAudioRoutes = p.getOrNull(5).orEmpty().split(",")
                    .filter(GatewayAudioRoutePolicy::valid).toSet()
            }
            "CALL_RESULT" -> {
                val request = p.getOrNull(2)?.toIntOrNull()
                if (!CallControlProtocol.matchesResult(callControlRequest,
                        pendingCallCommand, p.getOrNull(2))) {
                    Hub.log("Ignored stale or uncorrelated call-control acknowledgement")
                    return
                }
                val detail = p.drop(3).joinToString("|")
                if (arg1 == "FAILED") {
                    callControlError = "FAILED: $detail"
                    clearPendingCall()
                    Hub.log("Gateway call control failed: $detail")
                } else {
                    pendingCallAccepted = true
                    // The CALL state may reach the Remote before its correlated ACK.
                    // Claim ownership only once both conditions are true.
                    if (remoteOwnsPendingCall()) {
                        simCallHere = true
                        simCallOnGateway = false
                        showOngoingCall()
                    }
                    if (pendingReject) {
                        if (callState == CALL_RINGING) CallHistory.onDeclinedHere()
                        else pendingDeclineRecord?.let { CallHistory.confirmDeclined(it) }
                    }
                    Hub.log("Gateway accepted call-control request #$request; awaiting call state")
                    callControlError = "PENDING: Waiting for confirmed phone state"
                    confirmCallState()
                }
            }
            // contacts: gateway -> remote
            "CONTACTS_HASH" -> {
                if (!contactSnapshot.offer(arg1)) return
                val have = Prefs.of(this).getString(Prefs.CONTACTS_HASH, null)
                if (have.equals(arg1, ignoreCase = true)) {
                    Hub.log("Contacts are up to date with the Gateway")
                } else if (sessionWriter.contactRequestGate.claim(sessionWriter) != null) {
                    sendFor(sessionWriter, "SYNC_CONTACTS")
                    Hub.log("Gateway contacts changed; syncing ${p.getOrElse(2) { "" }} contacts")
                }
            }
            "CONTACTS_BEGIN" -> {
                sessionWriter.contactRequestGate.claim(sessionWriter)
                contactSnapshot.begin()
            }
            "CONTACTS" -> {
                val chunk = if (p.size > 1) arg1 else msg
                if (!contactSnapshot.append(chunk)) Hub.log("Contact sync stopped: the list is too large")
            }
            "CONTACTS_END" -> {
                val (data, expectedHash) = contactSnapshot.end()
                sessionWriter.contactRequestGate.clear(sessionWriter)
                if (data == null) {
                    Hub.log("Contact synchronization incomplete; existing contacts retained")
                } else if (expectedHash == null) {
                    Hub.log("Contact synchronization missing a verified checksum; existing contacts retained")
                } else {
                    val session = generation
                    // Hash verification and fsync may be expensive for large address
                    // books. Never block the socket reader while persisting contacts.
                    try {
                        contactsExecutor.execute {
                            if (!running || generation != session || role != ROLE_REMOTE || writer !== sessionWriter || !connected) return@execute
                            val hash = ContactStore.fingerprint(data)
                            if (!hash.equals(expectedHash, ignoreCase = true)) {
                                Hub.log("Contact synchronization checksum mismatch; existing contacts retained")
                            } else if (ContactStore.saveSynced(this, data)) {
                                // Commit the fingerprint only after the full contact file.
                                if (Prefs.of(this).edit().putString(Prefs.CONTACTS_HASH, hash).commit()) {
                                    Hub.contactsVersion++
                                    Hub.log("Received ${ContactPayload.count(data)} contacts from gateway")
                                } else {
                                    Hub.log("Contact snapshot saved; fingerprint update deferred")
                                }
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        Hub.log("Contact synchronization canceled during shutdown")
                    }
                }
            }
            "CONTACTS_RESULT" -> {
                val detail = p.drop(2).joinToString("|")
                if (arg1 == "OK") Hub.log("Gateway contact sync completed: $detail contacts sent")
                else {
                    sessionWriter.contactRequestGate.clear(sessionWriter)
                    Hub.log("Contact sync failed: $detail")
                }
            }
            else -> Hub.log("Unknown command: $cmd")
        }
        Hub.notifyUi()
    }

    private fun gatewayTokenMatches(raw: String?): Boolean =
        SimCallTokenPolicy.matches(simCallStartedMs, raw)

    private fun sendCallResult(requestId: String) {
        val error = callControlError
        send("CALL_RESULT", if (error == null) "OK" else "FAILED", requestId,
            error?.removePrefix("FAILED: ") ?: "Android accepted the request")
    }

    private fun setConn(isConnected: Boolean, text: String) {
        val changed = connected != isConnected
        connected = isConnected
        connectionState = text
        Hub.log(text)
        updateStatus()
        if (changed && running) {
            // This service often waits for a Bluetooth peer while disconnected.
            // Stop waking every 5s during that wait; on reconnection immediately
            // reset the byte baseline and restore the original 5s sampling rate.
            trafficHandler.removeCallbacks(trafficSampler)
            trafficHandler.post {
                lastRxSample = rxTotal.get()
                lastTxSample = txTotal.get()
                trafficHandler.removeCallbacks(trafficSampler)
                if (running) trafficHandler.postDelayed(
                    trafficSampler, LinkTrafficPolicy.nextIntervalMs(isConnected))
            }
        }
    }

    // ---------------------------------------------------------------- gateway: SIM calls

    @Volatile private var simCallStartedMs = 0L

    fun simCallStartedAt(): Long = simCallStartedMs

    private fun sendPendingSimEnrichment() {
        if (!connected || writer == null || role != ROLE_GATEWAY ||
            peerProtocol == null || peerProtocol!! < 9) return
        PendingSimEnrichment.snapshot(this).forEach { entry ->
            send("CALL_LOGGED", entry.startedAt.toString(),
                encodeText(entry.number), encodeText(entry.name),
                if (entry.privateCaller) "1" else "0",
                entry.simSlot?.toString().orEmpty(),
                encodeText(entry.simName), encodeText(entry.carrier),
                entry.direction, entry.id)
        }
    }

    /** One bounded lookup with one retry; the phone's CallLog provider must
     *  never block the Bluetooth writer/receiver, even if it hangs for seconds.
     */
    private fun enrichCompletedSimCall(
        startedAt: Long, direction: String, number: String, sim: SimCallIdentity?,
    ) {
        if (!running || role != ROLE_GATEWAY || !OptionalSimCallLog.canRead(this) ||
            startedAt <= 0L || direction !in setOf("INCOMING", "OUTGOING")) return
        val currentGeneration = generation
        fun schedule(delayMs: Long, retry: Boolean) {
            lateinit var task: Runnable
            task = Runnable {
                pendingCallLogTasks.remove(task)
                if (!running || generation != currentGeneration ||
                    role != ROLE_GATEWAY || !OptionalSimCallLog.canRead(this)) return@Runnable
                try {
                    callLogExecutor.execute {
                        if (!running || generation != currentGeneration) return@execute
                        val match = OptionalSimCallLog.read(this, startedAt, direction, number, sim)
                        trafficHandler.post {
                            if (!running || generation != currentGeneration) return@post
                            if (match == null) {
                                if (retry) schedule(10_000L, false)
                                return@post
                            }
                            val entry = PendingSimEnrichment.Entry(
                                startedAt, direction, match.number, match.name,
                                match.privateCaller, match.sim?.slotIndex,
                                match.sim?.displayName.orEmpty(),
                                match.sim?.carrier.orEmpty(), System.currentTimeMillis())
                            PendingSimEnrichment.add(this, entry)
                            sendPendingSimEnrichment()
                            Hub.log("SIM call history details queued for reliable Remote sync")
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    Hub.log("Optional call history queue full; active call controls unaffected")
                }
            }
            pendingCallLogTasks.add(task)
            trafficHandler.postDelayed(task, delayMs)
        }
        schedule(2_500L, true)
    }



    /** A direct phone-state read supplements missing or delayed OEM broadcasts. */
    @SuppressLint("MissingPermission")
    private fun currentGatewayPhoneState(): String? {
        if (!has(Manifest.permission.READ_PHONE_STATE)) return null
        return try {
            @Suppress("DEPRECATION")
            when (getSystemService(TelephonyManager::class.java)?.callState) {
                TelephonyManager.CALL_STATE_RINGING -> CALL_RINGING
                TelephonyManager.CALL_STATE_OFFHOOK -> CALL_OFFHOOK
                TelephonyManager.CALL_STATE_IDLE -> CALL_IDLE
                else -> null
            }
        } catch (_: Exception) { null }
    }

    private val phoneReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val st = i.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            @Suppress("DEPRECATION")
            val num = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            val next = when (st) {
                TelephonyManager.EXTRA_STATE_RINGING -> CALL_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> CALL_OFFHOOK
                TelephonyManager.EXTRA_STATE_IDLE -> CALL_IDLE
                else -> return
            }
            // A delayed RINGING broadcast must not restart ringing after a confirmed answer.
            if (next == CALL_RINGING &&
                GatewayRingStateSync.isStaleRingingAfterAnswer(callState, currentGatewayPhoneState())) {
                Hub.log("Ignored stale ringing broadcast after SIM call connected")
                return
            }
            applyGatewayPhoneState(next, num)
        }
    }

    /** One state-transition path for both Android broadcasts and the ringing watchdog. */
    private fun applyGatewayPhoneState(newState: String, num: String?) {
        val previousState = callState
        if (SimCallConcurrencyPolicy.isWaiting(previousState, newState)) {
            if (!callWaitingSeen) {
                callWaitingSeen = true
                updateControlRestriction()
                Hub.log("SIM call waiting detected; Remote call controls disabled until idle")
                sendCallState()
            }
            scheduleGatewayPhoneStateRecheck()
            return
        }
        if (newState == CALL_IDLE) {
            releaseGatewayAudioRoute()
            cancelRouteVerification("NO_CALL")
            callWaitingSeen = false
            multipleActiveSimCalls = false
            updateControlRestriction()
        }
        val priorStart = simCallStartedMs
        val priorDirection = callDirection
        val priorNumber = callNumber
        val priorSim = callSimIdentity
        if (newState == CALL_RINGING && previousState == CALL_IDLE) {
            simCallStartedMs = System.currentTimeMillis()
            callDirection = "INCOMING"
            callNumber = ""
            callName = ""
        } else if (newState == CALL_OFFHOOK && previousState == CALL_IDLE) {
            simCallStartedMs = System.currentTimeMillis()
            callDirection = "OUTGOING"
            // The number belongs to this call only if PCL asked for it moments ago.
            if (!GatewayDialCarryover.belongsToNewCall(gatewayDialAt, SystemClock.elapsedRealtime())) {
                callNumber = ""
                callName = ""
            }
            gatewayDialAt = 0L
        } else if (newState == CALL_IDLE) {
            simCallStartedMs = 0L
            callDirection = ""
        }
        val gotNumber = !num.isNullOrEmpty() && CallerId.asDialable(num) != callNumber
        if (!num.isNullOrEmpty()) callNumber = CallerId.asDialable(num)
        val changed = newState != previousState
        if (changed || callSimIdentity == null) refreshPhoneDetails(newState, callNumber)
        if (changed && newState == CALL_RINGING) callControlError = null
        callState = newState
        scheduleGatewayPhoneStateRecheck()
        if (changed || gotNumber) {
            // Queue the authoritative call transition ahead of disk logging,
            // UI updates and metadata enrichment. The Remote stops its ringtone
            // immediately upon receiving OFFHOOK/IDLE.
            sendCallState(if (newState == CALL_IDLE) priorStart else null)
            Hub.log("Phone call: $newState (${logCaller()})")
        }
        if (newState == CALL_IDLE) {
            if (changed && priorStart > 0L) {
                enrichCompletedSimCall(priorStart, priorDirection, priorNumber, priorSim)
            }
            callNumber = ""
            callName = ""
            callSimIdentity = null
        }
        Hub.notifyUi()
    }

    /** Android may omit EXTRA_INCOMING_NUMBER; use only the matching SIM call-log row. */
    @SuppressLint("MissingPermission")
    private fun recoverRecentSimNumber(started: Long, ended: Long, direction: String) {
        if (!has(Manifest.permission.READ_CALL_LOG) || started <= 0L) return
        val expectedType = if (direction == "OUTGOING") CallLog.Calls.OUTGOING_TYPE else null
        try {
            contentResolver.query(CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE),
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} <= ?",
                arrayOf((started - 3000L).toString(), (ended + 3000L).toString()),
                "${CallLog.Calls.DATE} DESC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    val type = cursor.getInt(1)
                    if (expectedType != null && type != expectedType) continue
                    if (expectedType == null && type !in setOf(CallLog.Calls.INCOMING_TYPE,
                            CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE)) continue
                    val number = cursor.getString(0).orEmpty()
                    if (!RecentCallNumber.isDialable(number)) continue
                    callNumber = number
                    callName = lookupName(number)
                    Hub.log("Recovered SIM caller number from matching call log")
                    return
                }
            }
        } catch (e: Exception) {
            Hub.log("SIM call-log recovery unavailable: ${e.javaClass.simpleName}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerGatewayCallStateCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            !has(Manifest.permission.READ_PHONE_STATE)) return
        val subscriptions = getSystemService(SubscriptionManager::class.java)
        if (gatewaySubscriptionsListener == null && subscriptions != null) {
            val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                override fun onSubscriptionsChanged() {
                    if (running && role == ROLE_GATEWAY && gatewaySubscriptionsListener === this) {
                        refreshGatewayCallCallbacks()
                    }
                }
            }
            try {
                subscriptions.addOnSubscriptionsChangedListener(mainExecutor, listener)
                gatewaySubscriptionsListener = listener
            } catch (e: RuntimeException) {
                Hub.log("SIM subscription monitoring unavailable: ${e.javaClass.simpleName}")
            }
        }
        refreshGatewayCallCallbacks()
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun refreshGatewayCallCallbacks() {
        val telephony = getSystemService(TelephonyManager::class.java) ?: return
        val subscriptionIds = runCatching {
            getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
                .map { it.subscriptionId }.toSet()
        }.getOrDefault(emptySet()).ifEmpty { setOf(SubscriptionManager.INVALID_SUBSCRIPTION_ID) }
        for (id in gatewayCallCallbacks.keys.toList()) {
            if (id !in subscriptionIds) {
                val (manager, callback) = gatewayCallCallbacks.remove(id) ?: continue
                runCatching { manager.unregisterTelephonyCallback(callback) }
            }
        }
        for (id in subscriptionIds - gatewayCallCallbacks.keys) {
            val manager = if (id == SubscriptionManager.INVALID_SUBSCRIPTION_ID) telephony
                else telephony.createForSubscriptionId(id)
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    if (!running || role != ROLE_GATEWAY || gatewayCallCallbacks[id]?.second !== this) return
                    val observed = when (state) {
                        TelephonyManager.CALL_STATE_RINGING -> CALL_RINGING
                        TelephonyManager.CALL_STATE_OFFHOOK -> CALL_OFFHOOK
                        TelephonyManager.CALL_STATE_IDLE -> CALL_IDLE
                        else -> return
                    }
                    // A callback from one SIM must never end or answer a call on another SIM.
                    val aggregate = currentGatewayPhoneState()
                    if (GatewayRingStateSync.acceptsSubscriptionState(observed, aggregate)) {
                        applyGatewayPhoneState(observed, null)
                    }
                }
            }
            try {
                manager.registerTelephonyCallback(mainExecutor, callback)
                gatewayCallCallbacks[id] = manager to callback
            } catch (e: RuntimeException) {
                Hub.log("Direct SIM state callback unavailable: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun unregisterGatewayCallStateCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        gatewaySubscriptionsListener?.let { listener ->
            runCatching {
                getSystemService(SubscriptionManager::class.java)
                    ?.removeOnSubscriptionsChangedListener(listener)
            }
        }
        gatewaySubscriptionsListener = null
        val callbacks = gatewayCallCallbacks.values.toList()
        gatewayCallCallbacks.clear()
        for ((manager, callback) in callbacks) {
            runCatching { manager.unregisterTelephonyCallback(callback) }
        }
    }

    private fun registerPhoneReceiver() {
        // TelephonyCallback (Android 12+) can deliver OFFHOOK sooner than
        // ACTION_PHONE_STATE_CHANGED. Keep the receiver as an OEM fallback.
        registerGatewayCallStateCallback()
        if (receiverRegistered) return
        val f = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(phoneReceiver, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(phoneReceiver, f)
            receiverRegistered = true
            // Some devices do not redeliver the current phone state on registration.
            syncCurrentPhoneState()
        } catch (e: SecurityException) {
            Hub.log("Phone-state monitoring blocked by Android: ${e.message ?: "permission denied"}")
        } catch (e: RuntimeException) {
            Hub.log("Could not register phone-state monitoring: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun syncCurrentPhoneState() {
        try {
            val tm = getSystemService(TelephonyManager::class.java) ?: return
            @Suppress("DEPRECATION")
            val current = when (tm.callState) {
                TelephonyManager.CALL_STATE_RINGING -> CALL_RINGING
                TelephonyManager.CALL_STATE_OFFHOOK -> CALL_OFFHOOK
                else -> CALL_IDLE
            }
            refreshPhoneDetails(current)
            if (current != callState) {
                if (current != CALL_IDLE && simCallStartedMs <= 0L)
                    simCallStartedMs = System.currentTimeMillis()
                callState = current
                // A snapshot cannot reliably identify call direction or caller number.
                callDirection = ""
                if (current == CALL_IDLE) { callNumber = ""; callName = "" }
                Hub.log("Initial phone state: $current (details may be unavailable)")
                sendCallState()
            }
            scheduleGatewayPhoneStateRecheck()
        } catch (e: Exception) {
            Hub.log("Initial phone-state query unavailable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** Read potentially slow telecom and contact providers off the broadcast thread. */
    private fun refreshPhoneDetails(state: String, number: String = callNumber) {
        if (role != ROLE_GATEWAY || !running) return
        val gen = generation
        try {
            phoneDataExecutor.execute {
                val sim = SimCallDetector.identify(this, state)
                val concurrent = SimCallDetector.hasMultipleBusySubscriptions(this)
                val name = if (number.isNotBlank()) lookupName(number) else ""
                val slots = SimDialAccounts.availableSlots(this)
                trafficHandler.post {
                    if (!running || generation != gen || role != ROLE_GATEWAY) return@post
                    verifiedSimSlots = slots
                    if (callState == state) {
                        var changed = false
                        if (multipleActiveSimCalls != concurrent) {
                            multipleActiveSimCalls = concurrent
                            updateControlRestriction()
                            changed = true
                        }
                        if (state != CALL_IDLE && callNumber == number) {
                            if (sim != null && callSimIdentity != sim) {
                                callSimIdentity = sim
                                changed = true
                            }
                            if (name.isNotBlank() && callName != name) {
                                callName = name
                                changed = true
                            }
                        }
                        // Send verified available SIMs after the provider query completes.
                        if (changed || writer != null) sendCallState()
                    }
                }
            }
        } catch (_: RejectedExecutionException) { /* Service is shutting down. */ }
    }

    /** Gateway: enrich an active SIM call using metadata from the default dialer's notification. */
    private fun numbersMatch(first: String, second: String): Boolean {
        val a = ContactStore.digits(first)
        val b = ContactStore.digits(second)
        return a.isNotBlank() && b.isNotBlank() &&
            (a == b || (a.length >= 10 && b.length >= 10 &&
                (a.endsWith(b) || b.endsWith(a))))
    }

    fun updateCallerFromNotification(number: String, name: String) {
        if (role != ROLE_GATEWAY || callState == CALL_IDLE) return
        val safeNumber = number.trim().take(80)
        val safeName = name.trim().take(120)
        if (safeNumber.isEmpty() && safeName.isEmpty()) return
        if (safeNumber.isNotEmpty() && callNumber.isNotEmpty() &&
            !numbersMatch(callNumber, safeNumber)) return
        var changed = false
        if (callNumber.isEmpty() && safeNumber.isNotEmpty()) {
            callNumber = safeNumber
            changed = true
        }
        if (callName.isEmpty() && safeName.isNotEmpty() &&
            safeName.lowercase() !in setOf("unknown", "unknown number", "incoming call",
                "ongoing call", "phone", "private number", "no caller id")) {
            callName = safeName
            changed = true
        }
        if (callNumber.isEmpty() && callName.isNotBlank()) {
            val matched = resolveUniqueContactNumber(callName)
            if (matched.isNotBlank()) {
                callNumber = matched
                changed = true
                Hub.log("Caller number inferred from a unique contact match")
            }
        }
        if (changed) {
            Hub.log("Caller details recovered from phone notification")
            sendCallState()
            Hub.notifyUi()
        }
    }

    /**
     * Resolve a caller label from the default dialer's notification.
     * Prefer an exact full-name match, then a uniquely matching normalized label.
     * Never infer a number from a partial name or an ambiguous set of contacts.
     */
    private fun resolveUniqueContactNumber(name: String): String {
        if (name.isBlank() || !has(Manifest.permission.READ_CONTACTS)) return ""
        fun normalize(value: String): String = java.text.Normalizer
            .normalize(value, java.text.Normalizer.Form.NFKC)
            .trim().replace(Regex("\\s+"), " ")
            .lowercase(java.util.Locale.ROOT)
        val target = normalize(name)
        if (target.length < 2 || target in setOf("unknown", "unknown number",
                "private number", "incoming call", "ongoing call", "phone",
                "restricted", "withheld", "no caller id")) return ""
        val contacts = ContactStore.readDevice(this)
        val exact = contacts.filter { it.name.trim().equals(name.trim(), ignoreCase = true) }
        val matches = if (exact.isNotEmpty()) exact else contacts.filter {
            normalize(it.name) == target
        }
        val numbers = matches.map { ContactStore.digits(it.number) }
            .filter { it.isNotBlank() }.distinct()
        if (numbers.size > 1) Hub.log("Caller label matches multiple contact numbers; leaving number unknown")
        return if (numbers.size == 1) matches.first().number else ""
    }

    // Encode optional SIM labels as URL-safe Base64 to avoid protocol field delimiters.
    private fun encodeText(value: String): String =
        android.util.Base64.encodeToString(value.toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)

    private fun decodeText(value: String): String = try {
        String(android.util.Base64.decode(value,
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE), Charsets.UTF_8)
    } catch (_: Exception) { "" }

    private fun sendCallState(completedStart: Long? = null, refresh: Boolean = false,
                              queryId: Long? = null) {
        if (writer != null) {
            val sim = callSimIdentity
            send("CALL", callState, callNumber, callName, callDirection,
                sim?.slotIndex?.toString().orEmpty(), encodeText(sim?.displayName.orEmpty()),
                encodeText(sim?.carrier.orEmpty()),
                verifiedSimSlots.sorted().joinToString(","),
                (completedStart ?: simCallStartedMs).takeIf { it > 0L }?.toString().orEmpty(),
                if (callControlsRestricted) "1" else "0", if (refresh) "1" else "",
                if (refresh) queryId?.toString().orEmpty() else "")
        }
    }

    @SuppressLint("MissingPermission")
    private fun gatewayDial(number: String, selectedSlot: Int? = null) {
        if (callControlsRestricted) {
            callControlError = "FAILED: Concurrent SIM calls must be handled on the Gateway"
            return
        }
        val n = CallerId.asDialable(number)
        if (n.isEmpty()) { callControlError = "FAILED: Invalid SIM phone number"; return }
        if (isEmergencyNumber(n)) {
            // Android opens the dialer instead of calling, so the Remote would wait for nothing.
            callControlError = "FAILED: Dial emergency numbers on the Gateway phone itself"
            return
        }
        if (!has(Manifest.permission.CALL_PHONE)) {
            callControlError = "FAILED: Phone permission missing on Gateway"
            return
        }
        try {
            // Default and selected-SIM dial requests share the same call-state guard.
            // A delayed Bluetooth request must not start a second call unexpectedly.
            if (!GatewayCallCommandPolicy.allows("DIAL", currentGatewayPhoneState() ?: callState)) {
                callControlError = "FAILED: A SIM call is already active"
                return
            }
            val extras = Bundle()
            if (selectedSlot != null) {
                val selection = SimDialAccounts.select(this, selectedSlot)
                val handle = selection.handle
                if (handle == null) {
                    callControlError = "FAILED: SIM ${selectedSlot + 1} cannot be verified (${selection.reason})"
                    Hub.log("SIM selection rejected: ${selection.reason}")
                    return
                }
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            }
            val previousNumber = callNumber
            val previousName = callName
            val previousDirection = callDirection
            callNumber = n
            gatewayDialAt = SystemClock.elapsedRealtime()
            // Contact and SIM provider lookups must not block the Bluetooth reader.
            // Once the call starts, refreshPhoneDetails() fills in the contact name.
            callName = ""
            callDirection = "OUTGOING"
            try {
                getSystemService(TelecomManager::class.java)!!
                    .placeCall(Uri.fromParts("tel", n, null), extras)
            } catch (e: Exception) {
                gatewayDialAt = 0L
                callNumber = previousNumber
                callName = previousName
                callDirection = previousDirection
                throw e
            }
            callControlError = null
            Hub.log("Dialing ${logCaller(n)}")
        } catch (e: Exception) {
            callControlError = "FAILED: Android rejected the dial request"
            Hub.log("SIM dial failed: ${e.javaClass.simpleName}")
        }
    }

    /** When this Gateway last asked Android to dial for the Remote. */
    @Volatile private var gatewayDialAt = 0L

    private fun isEmergencyNumber(number: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 29)
            getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number) == true
        else @Suppress("DEPRECATION") android.telephony.PhoneNumberUtils.isEmergencyNumber(number)
    }.getOrDefault(false)

    private fun lookupName(number: String): String {
        if (!has(Manifest.permission.READ_CONTACTS)) return ""
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)
            )
            contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun gatewayAnswer() {
        if (callControlsRestricted) {
            callControlError = "FAILED: Concurrent SIM calls must be handled on the Gateway"
            return
        }
        if (!GatewayCallCommandPolicy.allows("ANSWER", currentGatewayPhoneState() ?: callState)) {
            callControlError = "FAILED: No ringing SIM call to answer"
            return
        }
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) {
            callControlError = "FAILED: Phone permission missing on Gateway"
            return
        }
        try {
            getSystemService(TelecomManager::class.java)!!.acceptRingingCall()
            callControlError = null
            Hub.log("SIM answer requested through Android Telecom")
        } catch (e: Exception) {
            callControlError = "FAILED: ${e.message ?: "Android rejected the answer request"}"
            Hub.log("SIM answer failed: ${e.javaClass.simpleName}")
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun gatewayEnd(rejectRinging: Boolean = false) {
        if (callControlsRestricted) {
            callControlError = "FAILED: Concurrent SIM calls must be handled on the Gateway"
            return
        }
        val observed = currentGatewayPhoneState() ?: callState
        if (rejectRinging && !GatewayCallCommandPolicy.allows("REJECT", observed)) {
            callControlError = "FAILED: No ringing SIM call to reject"
            return
        }
        if (!rejectRinging && !GatewayCallCommandPolicy.allows("HANGUP", observed)) {
            callControlError = "FAILED: No connected SIM call to hang up"
            return
        }
        if (Build.VERSION.SDK_INT < 28) {
            callControlError = "FAILED: Ending SIM calls requires Android 9 or newer"
            return
        }
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) {
            callControlError = "FAILED: Phone permission missing on Gateway"
            return
        }
        try {
            val ok = getSystemService(TelecomManager::class.java)!!.endCall()
            callControlError = if (ok) null else "FAILED: Android did not end the SIM call"
            Hub.log(if (ok) "SIM call end requested" else "Android rejected SIM call end")
        } catch (e: Exception) {
            callControlError = "FAILED: ${e.message ?: "Android rejected the end-call request"}"
            Hub.log("SIM call end failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * How a caller appears in logs: never the full number or the contact name, because the
     * activity log can be copied and shared, and Logcat is readable over USB debugging.
     */
    private fun logCaller(number: String = callNumber): String {
        val digits = number.filter { it.isDigit() }
        return when {
            digits.length >= 2 -> "number ending ${digits.takeLast(2)}"
            callName.isNotEmpty() -> "a saved contact"
            else -> "unknown number"
        }
    }

    fun display(): String = when {
        callName.isNotEmpty() && callNumber.isNotEmpty() -> "$callName ($callNumber)"
        callName.isNotEmpty() -> callName
        callNumber.isNotEmpty() -> callNumber
        else -> "Unknown number"
    }

    // ---------------------------------------------------------------- remote: ringing

    /**
     * Remote: the Gateway's SIM call changed. This phone rings for every incoming call, but
     * once connected it keeps the call controls visible even if the Gateway answered,
     * so volume adjustments remain accessible from the Remote.
     */
    private fun onRemoteCallUpdate(previous: String, newRing: Boolean) {
        when (callState) {
            CALL_RINGING -> {
                if (newRing) {
                    simCallHere = false
                    simCallOnGateway = false
                    simDialAt = 0L
                    Hub.log("Incoming call (${logCaller()})")
                    if (!callControlsRestricted) startRinging()
                }
                if (callControlsRestricted) stopSimRinging()
                synchronized(ringingLock) { showIncoming() }
            }
            CALL_OFFHOOK -> {
                stopSimRinging()
                if (remoteOwnsPendingCall()) simCallHere = true
                // The dial marker is cleared by confirmed ACK+OFFHOOK, failure,
                // call end or disconnect; not by an unrelated OFFHOOK event.
                if (simCallHere) {
                    simCallOnGateway = false
                    showOngoingCall()
                    if (previous != CALL_OFFHOOK) Hub.log("Call in progress on gateway (${logCaller()})")
                } else {
                    simCallOnGateway = true
                    showOngoingCall()
                    if (previous != CALL_OFFHOOK) {
                        Hub.log(if (previous == CALL_RINGING) "Call answered on the Gateway" else "Call placed on the Gateway")
                    }
                }
            }
            else -> {
                simCallHere = false
                simCallOnGateway = false
                simDialAt = 0L
                stopSimRinging()
                nm.cancel(ID_INCOMING)
                if (previous != CALL_IDLE) Hub.log("Call ended")
            }
        }
        updateStatus()
    }

    private fun showOngoingCall() {
        // Reuse the incoming-call notification ID so the Remote has one call notification,
        // updated in place when the Gateway call is answered or connects.
        val connectedAt = CallHistory.connectedSince
        val n = Notification.Builder(this, CH_CALLS)
            .setSmallIcon(com.pcl.app.R.drawable.ic_stat_app)
            .setContentTitle("Call in progress")
            .setContentText(display())
            .setSubText("on the Gateway")
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setUsesChronometer(connectedAt > 0L)
            .setWhen(if (connectedAt > 0L) System.currentTimeMillis() -
                (SystemClock.elapsedRealtime() - connectedAt).coerceAtLeast(0L)
                else System.currentTimeMillis())
            .setContentIntent(openCallsPi())
            .addAction(action(android.R.drawable.ic_media_previous, "Volume −", actionPi(ACTION_AUDIO_DOWN, 31)))
            .addAction(action(android.R.drawable.ic_media_next, "Volume +", actionPi(ACTION_AUDIO_UP, 32)))
            .addAction(action(android.R.drawable.ic_lock_silent_mode_off, "Change audio output", actionPi(ACTION_AUDIO_SPEAKER, 33)))
            .apply {
                if (!callControlsRestricted) addAction(action(android.R.drawable.ic_menu_close_clear_cancel,
                    "End call", actionPi(ACTION_HANGUP, 13)))
            }
            .build()
        try {
            nm.notify(ID_INCOMING, n)
        } catch (e: Exception) {
            Hub.log("Could not show ongoing-call notification: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun startRinging() = synchronized(ringingLock) {
        if (!running || !connected || remoteAlertExpired || ringDeadline != null) return@synchronized
        val now = SystemClock.elapsedRealtime()
        val deadline = RemoteRingDeadline(now, peerRefreshesCallState)
        ringDeadline = deadline
        pendingRingQueryId = 0L
        // Keep the RFCOMM reader and the expiry timer runnable with the display off.
        runCatching {
            ringWakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PCL:IncomingCall")
                ?.apply { acquire(RemoteRingDeadline.MAX_RING_MS + 1_000L) }
        }.onFailure { Hub.log("Could not keep Remote alert handling awake") }
        trafficHandler.postDelayed(remoteRingCheck, deadline.nextCheckIn(now))
        val ringerMode = getSystemService(AudioManager::class.java)?.ringerMode
            ?: AudioManager.RINGER_MODE_NORMAL
        try {
            if (ringtone == null) {
                val r = if (!RemoteAlertPolicy.rings(ringerMode)) null else RingtoneManager.getRingtone(
                    this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                )
                if (r != null && Build.VERSION.SDK_INT >= 28) r.isLooping = true
                r?.play()
                ringtone = r
            }
        } catch (e: Exception) {
            Hub.log("Ringtone error: ${e.message}")
        }
        try {
            if (RemoteAlertPolicy.vibrates(ringerMode)) vibrateLikeACall()
        } catch (e: Exception) {
        }
    }

    /** Marked as a ringtone, so Do Not Disturb and the phone's vibration settings apply. */
    @Suppress("DEPRECATION")
    private fun vibrateLikeACall() {
        val pattern = VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0)
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator()?.vibrate(pattern, android.os.VibrationAttributes.createForUsage(
                android.os.VibrationAttributes.USAGE_RINGTONE))
        } else {
            vibrator()?.vibrate(pattern, android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
        }
    }

    private fun stopSimRinging() = stopRinging()

    private fun clearRemoteIncomingAlert() {
        synchronized(ringingLock) {
            remoteAlertExpired = true
            stopRinging()
            runCatching { nm.cancel(ID_INCOMING) }
        }
    }

    private fun stopRinging() = synchronized(ringingLock) {
        trafficHandler.removeCallbacks(remoteRingCheck)
        ringDeadline = null
        pendingRingQueryId = 0L
        try {
            ringtone?.stop()
        } catch (e: Exception) {
        }
        ringtone = null
        try {
            vibrator()?.cancel()
        } catch (e: Exception) {
        }
        runCatching { ringWakeLock?.let { if (it.isHeld) it.release() } }
        ringWakeLock = null
    }

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator? = getSystemService(Vibrator::class.java)

    // ---------------------------------------------------------------- contacts sync

    /**
     * Gateway, on connect: send only a fingerprint of the contact list. The Remote asks for
     * the full list only when it differs from its saved copy, instead of on every reconnect.
     */
    private fun sendContactsFingerprint() {
        if (!has(Manifest.permission.READ_CONTACTS)) {
            Hub.log("Contacts permission missing – Remote keeps its saved contacts")
            return
        }
        val gen = generation
        val w = writer ?: return
        try {
            contactsExecutor.execute {
                val list = ContactStore.readDevice(this)
                val chunks = ContactStore.toChunks(list)
                if (running && gen == generation && writer === w && !w.contactSendGate.busy(w)) {
                    if (chunks == null) sendFor(w, "CONTACTS_RESULT", "FAILED", "Contact snapshot exceeds protocol limit")
                    else sendFor(w, "CONTACTS_HASH", ContactPayload.fingerprint(chunks), list.size.toString())
                }
            }
        } catch (_: RejectedExecutionException) { /* Quitting. */ }
    }

    /** Gateway: send the full contact list (on request from the Remote). */
    private fun sendContacts() {
        val w = writer
        if (w == null || !connected || !helloReceived || peerProtocol != Protocol.VERSION) {
            Hub.log("Contact sync unavailable: Bluetooth handshake is incomplete")
            return
        }
        if (!has(Manifest.permission.READ_CONTACTS)) {
            sendFor(w, "CONTACTS_RESULT", "FAILED", "Contacts permission is not granted on Gateway")
            return
        }
        val gen = generation
        val lease = w.contactSendGate.claim(w) ?: return
        try {
            contactsExecutor.execute {
                val list = ContactStore.readDevice(this)
                val frames = ContactStore.toChunks(list)?.let { ContactPayload.frames(it, list.size) }
                if (!running || gen != generation || writer !== w || !w.contactSendGate.owns(lease)) {
                    w.contactSendGate.finish(lease)
                    return@execute
                }
                if (frames == null) {
                    w.contactSendGate.finish(lease)
                    sendFor(w, "CONTACTS_RESULT", "FAILED", "Contact snapshot exceeds protocol limit")
                    return@execute
                }
                // Yield the serial writer after two frames; urgent ANSWER, REJECT,
                // HANGUP and DIAL requests can be queued between contact batches.
                val cursor = ContactFrameCursor(frames)
                val sender = object : Runnable {
                    override fun run() {
                        if (!running || gen != generation || writer !== w || !w.contactSendGate.owns(lease)) {
                            w.contactSendGate.finish(lease)
                            return
                        }
                        try {
                            cursor.writeBatch(linkPolicy.batchSize(io.queue.size)) { frame -> txTotal.addAndGet(w.writeCmd(frame)) }
                            if (cursor.hasNext()) io.execute(this)
                            else {
                                w.contactSendGate.finish(lease)
                                Hub.log("Sent ${list.size} contacts to Remote")
                            }
                        } catch (e: Exception) {
                            w.contactSendGate.finish(lease)
                            Hub.log("Contact sync failed: ${e.javaClass.simpleName}")
                            if (writer === w) closeSocket()
                        }
                    }
                }
                try { io.execute(sender) }
                catch (_: RejectedExecutionException) {
                    w.contactSendGate.finish(lease)
                    sendFor(w, "CONTACTS_RESULT", "FAILED", "Link busy; retry contact sync")
                }
            }
        } catch (_: RejectedExecutionException) { w.contactSendGate.finish(lease) /* Quitting. */ }
    }

    // ---------------------------------------------------------------- notifications

    private fun createChannels() {
        // Channels from before the rename; Android keeps them until deleted.
        LEGACY_CHANNELS.forEach { runCatching { nm.deleteNotificationChannel(it) } }
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Connection status", NotificationManager.IMPORTANCE_LOW)
        )
        val calls = NotificationChannel(CH_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
        calls.setSound(null, null)
        calls.enableVibration(false)
        nm.createNotificationChannel(calls)
    }

    /** Opens PCL on the Calls tab, where the live call has its buttons. */
    private fun incomingCallPi(): PendingIntent = PendingIntent.getActivity(
        this, 24,
        Intent(this, IncomingCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun openCallsPi(): PendingIntent = PendingIntent.getActivity(
        this, 23,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_TAB, "calls"),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun openAppPi(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun actionPi(action: String, req: Int): PendingIntent = PendingIntent.getService(
        this, req,
        Intent(this, LinkService::class.java).setAction(action)
            // Make each call's PendingIntent distinct. A stale notification must not
            // inherit the next call's updated extras through FLAG_UPDATE_CURRENT.
            .setData(Uri.parse("pcl-sim-call:${activeCallToken ?: 0L}/$action"))
            .putExtra(EXTRA_CALL_TOKEN, activeCallToken ?: 0L),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun action(icon: Int, title: String, pi: PendingIntent): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), title, pi).build()

    private fun formatTrafficRate(bytesPerSecond: Long): String = when {
        bytesPerSecond >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
        bytesPerSecond >= 1024L -> String.format(java.util.Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
        else -> "$bytesPerSecond B/s"
    }

    private fun statusNotification(): Notification {
        val text = if (connected) "$connectionState · Down ${formatTrafficRate(downloadBytesPerSecond)} / Up ${formatTrafficRate(uploadBytesPerSecond)}" else "$connectionState · Down/Up rates unavailable while disconnected"
        return Notification.Builder(this, CH_STATUS)
            .setSmallIcon(com.pcl.app.R.drawable.ic_stat_app)
            .setContentTitle(if (role == ROLE_GATEWAY) "PCL · Gateway" else "PCL · Remote")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPi())
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Quit", actionPi(ACTION_STOP, 10)))
            .build()
    }

    private fun goForeground() {
        val n = statusNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID_STATUS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(ID_STATUS, n)
        }
    }

    private fun updateStatus() {
        if (running) {
            try {
                nm.notify(ID_STATUS, statusNotification())
            } catch (e: Exception) {
            }
        }
        Hub.notifyUi()
    }

    /** Remote SIM call notification. */
    private fun showIncoming() {
        if (!running || !connected || remoteAlertExpired || callControlsRestricted) {
            nm.cancel(ID_INCOMING)
            return
        }
        val builder = Notification.Builder(this, CH_CALLS)
            .setSmallIcon(com.pcl.app.R.drawable.ic_stat_app)
            .setContentTitle("Incoming call")
            .setContentText(display())
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(openCallsPi())
            .setFullScreenIntent(incomingCallPi(), true)
        val reject = actionPi(ACTION_REJECT, 11)
        val answer = actionPi(ACTION_ANSWER, 12)
        if (Build.VERSION.SDK_INT >= 31) {
            // Android's own call layout: a large Decline and Answer that never collapse.
            builder.setContentText("Incoming call on the Gateway").setStyle(Notification.CallStyle.forIncomingCall(
                android.app.Person.Builder().setName(display().ifBlank { "Incoming call" }).setImportant(true).build(),
                reject, answer))
        } else {
            builder.addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Reject", reject))
                .addAction(action(android.R.drawable.sym_action_call, "Answer", answer))
        }
        val n = builder.build()
        try {
            nm.notify(ID_INCOMING, n)
        } catch (e: Exception) {
        }
    }

    private fun has(perm: String) =
        checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
}
