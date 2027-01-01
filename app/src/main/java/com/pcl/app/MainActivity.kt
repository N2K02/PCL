package com.pcl.app

import android.Manifest
import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import dev.n2k02.updater.hasPendingUpdate
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Article
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import dev.n2k02.theme.N2K02Theme
import dev.n2k02.theme.N2K02DashboardTheme
import dev.n2k02.theme.N2K02DashboardPanel
import dev.n2k02.theme.N2K02DashboardSectionHeader
import dev.n2k02.theme.N2K02DashboardStatusChip
import dev.n2k02.theme.N2K02DashboardTone
import dev.n2k02.theme.N2K02DashboardMetricGrid
import dev.n2k02.theme.N2K02DashboardMetricItem
import dev.n2k02.theme.N2K02SettingsGroup
import dev.n2k02.theme.N2K02SettingsRow
import dev.n2k02.theme.N2K02SettingsDivider
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Upload
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class MainTab { HOME, CALLS, UPDATE, SETTINGS }

class MainActivity : ComponentActivity() {
    private companion object {
        const val REQUEST_SETUP = 1
        const val REQUEST_START = 2
        const val REQUEST_AUDIO_TEST = 92
    }
    private lateinit var prefs: SharedPreferences
    private var revision by mutableIntStateOf(0)
    private var role by mutableStateOf(LinkService.ROLE_GATEWAY)
    private var roleSelected by mutableStateOf(false)
    private var devices by mutableStateOf<List<Pair<String, String>>>(emptyList())
    private var selectedDevice by mutableStateOf<String?>(null)
    private data class ContactSnapshot(val contacts: List<Contact>, val nameBook: NameBook)
    private var contactSnapshot by mutableStateOf(ContactSnapshot(emptyList(), NameBook(emptyList())))
    private val contactLoads = ContactLoadGeneration()
    private var loadedContactsVersion = -1
    private var audioTest: LocalAudioTest? = null
    private var audioTesting by mutableStateOf(false)
    private var audioTestStatus by mutableStateOf("Not tested")
    private var audioTestGeneration = 0L

    private fun startAudioTest(microphone: Boolean) {
        if (audioTesting) return
        if (microphone && !granted(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_TEST)
            return
        }
        val id = ++audioTestGeneration
        audioTesting = true
        audioTestStatus = if (microphone) "Speak normally for two seconds…" else "Playing a short test tone…"
        val test = LocalAudioTest(applicationContext, microphone) { message ->
            runOnUiThread {
                if (id == audioTestGeneration && !isDestroyed) {
                    audioTest = null
                    audioTesting = false
                    audioTestStatus = message
                }
            }
        }
        audioTest = test
        test.start()
    }
    /** A tab asked for by a notification (the missed-call one opens Calls). */
    private var requestedTab by mutableStateOf<MainTab?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Immersive full-screen: hide both system bars and allow Compose to use the display.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        prefs = Prefs.of(this)
        role = prefs.getString(Prefs.ROLE, LinkService.ROLE_GATEWAY) ?: LinkService.ROLE_GATEWAY
        // Do not silently assign the SIM-carrying Gateway role on first launch.
        roleSelected = prefs.contains(Prefs.ROLE)
        selectedDevice = prefs.getString(Prefs.PEER_DEVICE, null)
        CallLogger.init(this)
        CallHistory.init(this)
        Favourites.init(this)
        LiveUpdater.init(this)
        if (savedInstanceState == null) handleOpenTab(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            SideEffect {
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            PCLTheme { AppScreen(); PermissionsBlockedDialog() }
        }
        loadDevices()
        refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOpenTab(intent)
    }

    private fun handleOpenTab(intent: Intent?) {
        if (intent?.getStringExtra(LinkService.EXTRA_OPEN_TAB) == "calls") requestedTab = MainTab.CALLS
    }

    override fun onResume() {
        super.onResume()
        LiveVoiceVisibility.remote = true
        Hub.listener = { refresh() }
        LiveUpdater.onResume(this)
        refresh()
    }

    override fun onPause() {
        audioTest?.cancel()
        LiveVoiceVisibility.remote = false
        Hub.service?.liveVoice?.validate()
        Hub.listener = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 96) { refresh(); return }
        if (requestCode == REQUEST_AUDIO_TEST) {
            audioTestStatus = if (granted(Manifest.permission.RECORD_AUDIO)) "Microphone permission granted. Tap Test microphone."
                else "Optional microphone permission not granted."
            return
        }
        loadDevices()
        if (role == LinkService.ROLE_REMOTE) loadContacts()
        refresh()
        val refused = permissions.filterNot { granted(it) }
        when (PermissionOutcome.next(grantResults.isNotEmpty(),
            refused.map { shouldShowRequestPermissionRationale(it) })) {
            // Start was pressed: carry on without a second press.
            PermissionOutcome.Next.CONTINUE -> if (requestCode == REQUEST_START) startLink()
            PermissionOutcome.Next.OPEN_SETTINGS -> permissionsBlocked = true
            PermissionOutcome.Next.ASK_AGAIN -> if (requestCode == REQUEST_START)
                toast("PCL needs these permissions to connect. Press Start to try again")
        }
    }

    /** Android no longer shows its dialog: only the app's settings page can grant them now. */
    private var permissionsBlocked by mutableStateOf(false)

    @Composable
    private fun PermissionsBlockedDialog() {
        if (!permissionsBlocked) return
        AlertDialog(
            onDismissRequest = { permissionsBlocked = false },
            title = { Text("Permission needed") },
            text = { Text("Android won't ask again. Open PCL's settings, tap Permissions and allow what PCL needs, then come back.") },
            confirmButton = {
                TextButton(onClick = {
                    permissionsBlocked = false
                    runCatching {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", packageName, null)))
                    }
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { permissionsBlocked = false }) { Text("Not now") } },
        )
    }

    private fun corePerms(): List<String> {
        // PCL relays call control and status; Android manages cellular-call audio.
        val l = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) l.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.POST_NOTIFICATIONS)
        return l
    }

    private fun gatewayPerms(): List<String> = listOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.CALL_PHONE
    )

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun requestMissingPermissions() {
        val needed = corePerms() + if (role == LinkService.ROLE_GATEWAY) gatewayPerms() else emptyList()
        val missing = needed.distinct().filterNot { granted(it) }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQUEST_SETUP) else refresh()
    }

    private fun currentRole(): String = Hub.service?.takeIf { it.isActive }?.role ?: role

    private fun startLink() {
        val chosenRole = role
        val needed = if (chosenRole == LinkService.ROLE_GATEWAY) corePerms() + gatewayPerms() else corePerms()
        val missing = needed.filter { !granted(it) }
        if (missing.isNotEmpty()) {
            requestPermissions(
                missing.distinct().filter { !granted(it) }.toTypedArray(), REQUEST_START
            )
            return
        }
        // Both roles need the other phone: the Remote connects to it, and the Gateway
        // accepts only it.
        val addr = selectedDevice
        if (addr == null || devices.none { it.second == addr }) {
            toast(
                if (chosenRole == LinkService.ROLE_REMOTE) "Select the paired Gateway phone on Home first"
                else "Select the paired Remote phone on Home first"
            )
            return
        }
        prefs.edit().putString(Prefs.ROLE, chosenRole).putString(Prefs.PEER_DEVICE, addr).apply()
        val i = Intent(this, LinkService::class.java)
            .setAction(LinkService.ACTION_START)
            .putExtra(LinkService.EXTRA_ROLE, chosenRole)
            .putExtra(LinkService.EXTRA_DEVICE, addr)
        startForegroundService(i)
        refresh()
    }

    private fun stopLink() {
        startService(Intent(this, LinkService::class.java).setAction(LinkService.ACTION_STOP))
        refresh()
    }

    private fun quitApp() {
        // Quitting also stops PCL from restarting itself after a reboot or update.
        prefs.edit().putBoolean(Prefs.LINK_ENABLED, false).apply()
        stopService(Intent(this, LinkService::class.java))
        CallLogger.clear()
        finishAndRemoveTask()
    }

    @SuppressLint("MissingPermission")
    private fun loadDevices() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        devices = if (adapter == null ||
            (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT))
        ) emptyList() else try {
            (adapter.bondedDevices ?: emptySet()).map { (it.name?.takeIf(String::isNotBlank) ?: "Unnamed Bluetooth device") to it.address }.sortedBy { it.first.lowercase() }
        } catch (_: SecurityException) { emptyList() }
        // Never pick a device automatically: on a Gateway the choice decides which phone may connect.
        val saved = prefs.getString(Prefs.PEER_DEVICE, null)
        selectedDevice = saved?.takeIf { address -> devices.any { it.second == address } }
        revision++
    }

    private fun loadContacts() {
        loadedContactsVersion = Hub.contactsVersion
        val generation = contactLoads.start()
        Thread {
            val list = ContactStore.all(applicationContext)
            // Normalize and build the bounded native index off the UI thread.
            val snapshot = ContactSnapshot(list, NameBook(list))
            runOnUiThread {
                if (contactLoads.accepts(generation) && !isDestroyed) contactSnapshot = snapshot
            }
        }.start()
    }

    private fun refresh() {
        revision++
        if (currentRole() == LinkService.ROLE_REMOTE && loadedContactsVersion != Hub.contactsVersion) loadContacts()
    }

    private fun formatTrafficRate(bytesPerSecond: Long): String = when {
        bytesPerSecond >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
        bytesPerSecond >= 1024L -> String.format(java.util.Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
        else -> "$bytesPerSecond B/s"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AppScreen() {
        val ignored = revision
        val service = Hub.service
        val running = service?.isActive == true
        val activeRole = if (running) service!!.role else role
        val remote = activeRole == LinkService.ROLE_REMOTE
        val connected = running && service?.connected == true
        val callState = service?.callState ?: LinkService.CALL_IDLE
        val setupReady = remember(revision, role, roleSelected) {
            val required = corePerms() + if (role == LinkService.ROLE_GATEWAY) gatewayPerms() else emptyList()
            roleSelected && required.distinct().all { granted(it) }
        }
        var screen by rememberSaveable { mutableStateOf(if (setupReady) MainTab.HOME else MainTab.SETTINGS) }
        var showingPermissions by rememberSaveable { mutableStateOf(false) }
        val pageScroll = key(screen, showingPermissions) { rememberScrollState() }
        BackHandler(enabled = showingPermissions && screen == MainTab.SETTINGS) { showingPermissions = false }
        BackHandler(enabled = screen == MainTab.UPDATE || screen == MainTab.CALLS) {
            screen = if (screen == MainTab.CALLS) MainTab.HOME else MainTab.SETTINGS
        }
        val updateStatus by LiveUpdater.controller.status.collectAsState()
        val unseenMissed by CallHistory.unseenMissed.collectAsState()
        // Calls is the Remote's tab; a notification may ask for it.
        LaunchedEffect(requestedTab, remote, setupReady) {
            requestedTab?.let { tab ->
                if (tab != MainTab.CALLS || (remote && setupReady)) screen = tab
                requestedTab = null
            }
        }
        LaunchedEffect(remote) { if (!remote && screen == MainTab.CALLS) screen = MainTab.HOME }

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(
                                when (screen) {
                                    MainTab.HOME -> Icons.Default.Hub
                                    MainTab.CALLS -> Icons.Default.Call
                                    MainTab.UPDATE -> Icons.Default.Download
                                    MainTab.SETTINGS -> if (showingPermissions) Icons.Default.CheckCircle else Icons.Default.Settings
                                },
                                contentDescription = null, tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Text(when (screen) {
                                MainTab.HOME -> "Home"
                                MainTab.CALLS -> "Calls"
                                MainTab.UPDATE -> "About & updates"
                                MainTab.SETTINGS -> if (showingPermissions) "Permissions" else "Settings"
                            }, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                        }
                    },
                    actions = {
                        dev.n2k02.updater.N2K02AppIcon(Modifier.size(28.dp))
                        Text("PCL", fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(start = 6.dp, end = 12.dp))
                    },
                    
                )
            },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                    NavigationBarItem(selected = screen == MainTab.HOME, onClick = { screen = MainTab.HOME; showingPermissions = false }, icon = { Icon(Icons.Default.Hub, null) }, label = { Text("Home") })
                    NavigationBarItem(selected = screen != MainTab.HOME, onClick = { screen = MainTab.SETTINGS; showingPermissions = false }, icon = { dev.n2k02.updater.N2K02UpdateBadgedIcon(updateStatus) { Icon(Icons.Default.Settings, "Settings") } }, label = { Text("Settings") })
                    NavigationBarItem(
                        selected = false,
                        onClick = { quitApp() },
                        icon = { Icon(Icons.Default.PowerSettingsNew, contentDescription = "Quit") },
                        label = { Text("Quit") },
                        alwaysShowLabel = true,
                    )
                }
            }
        ) { insets ->
            if (screen == MainTab.CALLS && remote && setupReady) {
                CallsScreen(
                    ui = CallsUi(
                        connected = connected,
                        callState = callState,
                        callDisplay = service?.display().orEmpty(),
                        simStatus = service?.callControlError,
                        simOnGateway = service?.simCallOnGateway == true,
                        controlsRestricted = service?.callControlsRestricted == true,
                        contacts = contactSnapshot.contacts,
                        nameBook = contactSnapshot.nameBook,
                        gatewayVolume = service?.gatewayVolume ?: 0,
                        gatewayMaxVolume = service?.gatewayMaxVolume ?: 1,
                        gatewayAudioRoute = service?.gatewayAudioRoute ?: "UNKNOWN",
                        gatewayAudioError = service?.gatewayAudioError,
                        gatewayVolumeMode = service?.gatewayVolumeMode ?: "AUTO",
                        gatewayAvailableAudioRoutes = service?.gatewayAvailableAudioRoutes.orEmpty(),
                        availableSimSlots = service?.availableSimSlots.orEmpty(),
                        advanced = service?.advancedSnapshot() ?: AdvancedSnapshot(0,emptyList()),
                        advancedStatus = service?.advancedStatus().orEmpty(),
                        advancedBusy = service?.advancedBusy() == true,
                        liveVoiceAvailable = service?.liveVoice?.canStart() == true,
                        liveVoiceBusy = service?.liveVoice?.busy() == true,
                        liveVoiceStatus = service?.liveVoice?.status?.value.orEmpty(),
                    ),
                    actions = CallsActions(
                        simCall = { number, name -> service?.dial(number, name) },
                        simCallFromSlot = { number, name, slot -> service?.dialWithSim(number, name, slot) },
                        advancedAction = { id,action,digit -> service?.requestAdvanced(id,action,digit) },
                        startLiveVoice = {
                            if (granted(Manifest.permission.RECORD_AUDIO)) { audioTest?.cancel(); service?.liveVoice?.requestRemote() }
                            else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 96)
                        },
                        stopLiveVoice = { service?.liveVoice?.stop() },
                        answer = { service?.answer() },
                        reject = { service?.reject() },
                        hangUp = { service?.hangUp() },
                        syncContacts = { service?.syncContacts(); refresh() },
                        setGatewayVolume = { service?.requestGatewayVolume(it) },
                        setGatewayVolumeMode = { service?.requestGatewayVolumeMode(it) },
                        setGatewayRoute = { service?.requestGatewayRoute(it) },
                        refreshGatewayAudio = { service?.refreshGatewayAudio() },
                    ),
                    modifier = Modifier.padding(insets),
                )
            } else Column(
                Modifier.fillMaxSize().padding(insets).verticalScroll(pageScroll)
                    .padding(
                        horizontal = if (screen == MainTab.SETTINGS) 12.dp else 18.dp,
                        vertical = if (screen == MainTab.SETTINGS) 8.dp else 12.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (screen == MainTab.HOME && setupReady) N2K02DashboardPanel(Modifier.fillMaxWidth()) {
                    val state = if (running) service?.connectionState ?: "Starting" else "Ready to connect"
                    val tone = if (connected) N2K02DashboardTone.GOOD
                        else if (running) N2K02DashboardTone.INFO else N2K02DashboardTone.NEUTRAL
                    N2K02DashboardSectionHeader(
                        title = "Connection",
                        icon = Icons.Default.Bluetooth,
                        tone = tone,
                        subtitle = if (!running) "Press Start to connect" else if (connected) "Link active" else "Connecting to paired phone",
                    )
                    N2K02DashboardStatusChip(state, tone,
                        icon = if (connected) Icons.Default.CheckCircle else Icons.Default.PhoneAndroid)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(onClick = { startLink() }, enabled = !running, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Icon(Icons.Default.Call, contentDescription = null)
                            Spacer(Modifier.width(8.dp)); Text("Start")
                        }
                        OutlinedButton(onClick = { stopLink() }, enabled = running, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Spacer(Modifier.width(8.dp)); Text("Stop")
                        }
                    }
                    Text(
                        devices.firstOrNull { it.second == selectedDevice }?.let { peer ->
                            if (remote) "Gateway: ${peer.first}" else "Gateway · SIM calls use this phone · Remote: ${peer.first}"
                        } ?: if (remote) "Select the paired Gateway below." else "Select the paired Remote below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // The phones update separately; say so when they no longer match.
                    service?.versionWarning?.let { warning ->
                        Text(warning, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                }

                if (screen == MainTab.HOME && setupReady) {
                    SectionCard(
                        title = if (remote) "Gateway phone" else "Remote phone",
                        icon = Icons.Default.Smartphone,
                        subtitle = if (remote) "Select the paired Gateway phone to connect to."
                            else "Select the paired Remote phone. Only this phone can connect to this Gateway."
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            N2K02DashboardStatusChip("${devices.size} paired", N2K02DashboardTone.NEUTRAL, compact = true)
                            Spacer(Modifier.weight(1f))
                            OutlinedButton(onClick = { loadDevices(); refresh() }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Icon(Icons.Default.Refresh, null)
                                Spacer(Modifier.width(5.dp))
                                Text("Refresh")
                            }
                        }
                        if (devices.isEmpty()) {
                            Text("No paired devices. Pair the phones in Bluetooth settings, then refresh.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(
                                onClick = { runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Open Bluetooth settings")
                            }
                        } else {
                            devices.forEach { device ->
                                Card(
                                    onClick = {
                                        if (!running) {
                                            selectedDevice = device.second
                                            prefs.edit().putString(Prefs.PEER_DEVICE, device.second).apply()
                                            refresh()
                                        }
                                    },
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (device.second == selectedDevice)
                                            MaterialTheme.colorScheme.secondaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerLow
                                    )
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.Smartphone, null, tint = MaterialTheme.colorScheme.primary)
                                        Spacer(Modifier.width(12.dp))
                                        Column(
                                            Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Text(device.first, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                device.second,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        if (device.second == selectedDevice) {
                                            Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (screen == MainTab.HOME && setupReady && selectedDevice != null) {
                    SectionCard(title = "Secure Bluetooth", subtitle = "Optional authenticated end-to-end application encryption",
                        icon = Icons.Default.Bluetooth) {
                        SecurePairingControls(this@MainActivity, selectedDevice!!, running, service?.hasSecureLink() == true)
                    }
                }

                if (screen == MainTab.HOME && setupReady) {
                    val traffic = service
                    SectionCard(title = "Link traffic", subtitle = "What PCL sends between the phones over Bluetooth", icon = Icons.Default.Hub) {
                        if (connected && traffic != null) {
                            N2K02DashboardMetricGrid(listOf(
                                N2K02DashboardMetricItem("Download", formatTrafficRate(traffic.downloadBytesPerSecond), Icons.Default.Download),
                                N2K02DashboardMetricItem("Upload", formatTrafficRate(traffic.uploadBytesPerSecond), Icons.Default.Upload),
                            ))
                            Text(traffic.linkTestStatus(), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(onClick = { traffic.testLink(); refresh() },
                                enabled = traffic.canTestLink(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Icon(Icons.Default.Refresh, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Test connection")
                            }
                        } else {
                            Text("Connect to view app traffic rates.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                if (screen == MainTab.HOME && setupReady) {
                    SectionCard(title = "Audio diagnostics", subtitle = "Local microphone, output and Rust voice codec; never captures SIM calls", icon = Icons.Default.Radio) {
                        Text(audioTestStatus, style = MaterialTheme.typography.bodySmall)
                        val idle = (service?.callState ?: LinkService.CALL_IDLE) == LinkService.CALL_IDLE
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { startAudioTest(true) },
                                enabled = !audioTesting && idle && NativeApp.AVAILABLE,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Test microphone") }
                            OutlinedButton(onClick = { startAudioTest(false) },
                                enabled = !audioTesting && idle && NativeApp.AVAILABLE,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Test output") }
                        }
                        if (audioTesting) TextButton(onClick = { audioTest?.cancel() },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel test") }
                    }
                }

                if (screen == MainTab.HOME && setupReady && !remote) {
                    val dialer = GatewayInCallService.isDefault(this@MainActivity)
                    SectionCard(title = "Advanced call controls", subtitle = "Hold, resume, swap, conference and DTMF on the encrypted link", icon = Icons.Default.Call) {
                        Text(if (dialer) "Android phone app authorization granted" else "Optional: make PCL the Gateway's default phone app.")
                        Text("The Gateway still handles cellular audio. Android and your carrier determine which operations are available.", style = MaterialTheme.typography.bodySmall)
                        if (!dialer) {
                            var confirmDialer by remember { mutableStateOf(false) }
                            OutlinedButton(onClick = { confirmDialer = true }, enabled = !running,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Authorize advanced controls") }
                            if (confirmDialer) AlertDialog(onDismissRequest = { confirmDialer = false },
                                title = { Text("Change default phone app?") },
                                text = { Text("PCL will handle local incoming and ongoing call screens, even when the Bluetooth link is stopped. You can switch back in Android default app settings. Advanced remote actions require secure pairing on both phones.") },
                                confirmButton = { TextButton(onClick = { confirmDialer = false; runCatching { GatewayDialerRole.request(this@MainActivity) } }) { Text("Continue") } },
                                dismissButton = { TextButton(onClick = { confirmDialer = false }) { Text("Cancel") } })
                        } else {
                            OutlinedButton(onClick = { startActivity(Intent(this@MainActivity,GatewayDialActivity::class.java)) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Open local dialer") }
                            if (GatewayInCallService.local.value.isNotEmpty()) OutlinedButton(
                                onClick = { startActivity(Intent(this@MainActivity,GatewayInCallActivity::class.java)) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Open ongoing calls") }
                            TextButton(onClick = { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } }) { Text("Android default apps") }
                        }
                    }
                }

                if (screen == MainTab.SETTINGS && !showingPermissions) {
                    N2K02SettingsGroup(title = "Manage your connection") {
                        N2K02SettingsRow(
                            title = "Permissions",
                            subtitle = "Device role, required access, notification sync and setup",
                            icon = Icons.Default.CheckCircle,
                            onClick = { showingPermissions = true },
                        )
                        N2K02SettingsDivider()
                        if (remote) {
                            N2K02SettingsRow(
                                title = "Calls",
                                subtitle = "Keypad, recents and synced contacts",
                                icon = Icons.Default.Call,
                                enabled = setupReady,
                                onClick = { if (setupReady) screen = MainTab.CALLS },
                                trailing = { if (unseenMissed > 0) Badge { Text("$unseenMissed") } },
                            )
                        } else {
                            val callLogGranted = granted(Manifest.permission.READ_CALL_LOG)
                            N2K02SettingsRow(
                                title = "Call history (optional)",
                                subtitle = if (callLogGranted) "Verified SIM call history enrichment enabled" else
                                    "Optional SIM metadata: restricted READ_CALL_LOG requires installer allowlisting; normal calls work without it",
                                icon = Icons.Default.History,
                                onClick = if (callLogGranted) null else {
                                    { requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), 91) }
                                },
                            )
                        }
                        if (Build.VERSION.SDK_INT >= 34 &&
                            !getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()) {
                            N2K02SettingsDivider()
                            N2K02SettingsRow(
                                title = "Incoming call pop-ups",
                                subtitle = "Enable full-screen alerts for calls while the Remote is locked",
                                icon = Icons.Default.Call,
                                onClick = {
                                    runCatching {
                                        startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                            android.net.Uri.parse("package:$packageName")))
                                    }
                                },
                            )
                        }
                    }
                    N2K02SettingsGroup(title = "App information") {
                        N2K02SettingsRow(
                            title = "About & updates",
                            subtitle = if (updateStatus.hasPendingUpdate()) "A new update is available" else "App version and update checks",
                            icon = Icons.Default.Download,
                            onClick = { screen = MainTab.UPDATE },
                            trailing = { dev.n2k02.updater.N2K02UpdateBadge(updateStatus) },
                        )
                    }
                }
                if (screen == MainTab.SETTINGS && showingPermissions) {
                    Text("Choose a role and grant every required permission. Home unlocks when setup is complete.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    N2K02SettingsGroup(title = "Phone role") {
                        RoleChoiceRow("Gateway", "SIM phone and call controller", Icons.Default.Radio,
                            roleSelected && role == LinkService.ROLE_GATEWAY, enabled = !running) {
                            if (!running) { role = LinkService.ROLE_GATEWAY; roleSelected = true; prefs.edit().putString(Prefs.ROLE, role).apply(); refresh() }
                        }
                        N2K02SettingsDivider()
                        RoleChoiceRow("Remote", "Companion phone over Bluetooth", Icons.Default.Smartphone,
                            roleSelected && role == LinkService.ROLE_REMOTE, enabled = !running) {
                            if (!running) { role = LinkService.ROLE_REMOTE; roleSelected = true; prefs.edit().putString(Prefs.ROLE, role).apply(); refresh() }
                        }
                    }
                }

                if (screen == MainTab.HOME && setupReady && running) {
                    SectionCard(title = "Phone call", subtitle = if (remote) "Gateway SIM call status and controls" else "This phone’s SIM call status and controls", icon = Icons.Default.Call) {
                        Text(
                            when (callState) {
                                LinkService.CALL_RINGING -> "Incoming SIM call"
                                LinkService.CALL_OFFHOOK -> if (service?.callDirection == "OUTGOING") "Outgoing SIM call in progress" else "Call in progress"
                                else -> "No active SIM call"
                            },
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold
                        )
                        if (callState == LinkService.CALL_RINGING || callState == LinkService.CALL_OFFHOOK) {
                            Text(service?.display().orEmpty(), style = MaterialTheme.typography.bodyLarge)
                        }
                        if (service?.callControlsRestricted == true) {
                            Text("Call waiting or multiple SIM calls detected. Answer, decline and end calls directly on the Gateway.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        if (remote && service?.simCallOnGateway == true) {
                            Text("Taken on the Gateway, so this phone stays quiet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val callError = service?.callControlError
                        if (callError?.startsWith("FAILED:") == true || callError?.startsWith("PENDING:") == true) {
                            Text(
                                callError.substringAfter(": ").ifBlank { "Call-control request status unavailable." },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (callError.startsWith("FAILED:")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (callState == LinkService.CALL_OFFHOOK && remote) {
                            Text("Call audio stays on the Gateway. Use its earpiece, loudspeaker or connected Bluetooth hands-free device.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            if (callState == LinkService.CALL_RINGING) {
                                Button(onClick = { service?.answer() }, enabled = service?.callControlsRestricted != true,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = CallGreen, contentColor = androidx.compose.ui.graphics.Color.White)) {
                                    Icon(Icons.Default.Call, null); Spacer(Modifier.width(6.dp)); Text("Answer")
                                }
                                OutlinedButton(onClick = { service?.reject() }, enabled = service?.callControlsRestricted != true,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                                    Icon(Icons.Default.Close, null); Spacer(Modifier.width(6.dp)); Text("Reject")
                                }
                            }
                            if (callState == LinkService.CALL_OFFHOOK) {
                                Button(onClick = { service?.hangUp() }, enabled = service?.callControlsRestricted != true,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError)) {
                                    Icon(Icons.Default.CallEnd, null); Spacer(Modifier.width(8.dp)); Text("Hang up")
                                }
                            }
                        }
                    }
                }

                if (screen == MainTab.HOME && setupReady && running && remote) {
                    // Dialing, recent calls and contacts live in the Calls tab.
                    OutlinedButton(onClick = { screen = MainTab.CALLS }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Call, null); Spacer(Modifier.width(8.dp)); Text("Open Calls: keypad, recents, contacts")
                    }
                }

                if (screen == MainTab.HOME && !setupReady) {
                    Text("Complete setup first", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    SectionCard(title = "Home locked", subtitle = "Grant the required permissions in Settings to enable the connection controls.") {
                        Button(onClick = { screen = MainTab.SETTINGS }, modifier = Modifier.fillMaxWidth()) { Text("Open Settings") }
                    }
                }
                if (screen == MainTab.UPDATE) {
                    val experimentalEnabled = LiveUpdater.experimentalEnabled.collectAsState().value
                    dev.n2k02.updater.N2K02UpdateScreen(
                        controller = LiveUpdater.controller,
                        installGuard = LiveUpdater.installGuard,
                        experimentalEnabled = experimentalEnabled,
                        onExperimentalEnabledChange = LiveUpdater::setExperimentalEnabled,
                    )
                }
                if (screen == MainTab.SETTINGS && showingPermissions) {
                    N2K02SettingsGroup(title = "Required access") {
                        val access = buildList {
                            if (roleSelected && role == LinkService.ROLE_GATEWAY) {
                                if (Build.VERSION.SDK_INT >= 33) add(Triple("Notifications", "Show the ongoing PCL status", Manifest.permission.POST_NOTIFICATIONS))
                                add(Triple("Phone state", "Detect incoming and active SIM calls", Manifest.permission.READ_PHONE_STATE))
                                add(Triple("Answer calls", "Allow call answering requests", Manifest.permission.ANSWER_PHONE_CALLS))
                                add(Triple("Place calls", "Place calls through the gateway SIM", Manifest.permission.CALL_PHONE))
                                add(Triple("Contacts (for sync)", "Send Gateway contacts to the Remote and resolve caller names", Manifest.permission.READ_CONTACTS))
                                if (Build.VERSION.SDK_INT >= 31) add(Triple("Bluetooth connection", "Connect to the paired remote phone", Manifest.permission.BLUETOOTH_CONNECT))
                            } else if (roleSelected) {
                                add(Triple("Local contacts (optional)", "Include this phone's contacts in Remote search", Manifest.permission.READ_CONTACTS))
                                if (Build.VERSION.SDK_INT >= 31) add(Triple("Bluetooth connection", "Find and connect to the paired gateway phone", Manifest.permission.BLUETOOTH_CONNECT))
                                if (Build.VERSION.SDK_INT >= 33) add(Triple("Notifications", "Show the ongoing PCL status", Manifest.permission.POST_NOTIFICATIONS))
                            }
                        }
                        if (access.isEmpty()) {
                            N2K02SettingsRow(title = "Choose a role", subtitle = "Choose Gateway or Remote above to load the matching permission checklist.",
                                icon = Icons.Default.Smartphone)
                        } else access.forEachIndexed { index, (title, description, permission) ->
                            if (index > 0) N2K02SettingsDivider()
                            PermissionSetupRow(title, description, granted(permission)) {
                                requestPermissions(arrayOf(permission), 1)
                            }
                        }
                    }
                    if (roleSelected) {
                        N2K02DashboardPanel(Modifier.fillMaxWidth(), compact = true) {
                            N2K02DashboardSectionHeader(
                                title = if (setupReady) "Setup complete" else "Setup incomplete",
                                subtitle = if (setupReady) "All required permissions are granted. Home is enabled." else
                                    "Use Allow beside each item that needs attention. Home remains disabled until required permissions are ready.",
                                icon = Icons.Default.CheckCircle,
                                tone = if (setupReady) N2K02DashboardTone.GOOD else N2K02DashboardTone.WARN,
                                compact = true,
                            )
                            if (setupReady) Button(onClick = { screen = MainTab.HOME },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Open Home") }
                        }
                        N2K02SettingsGroup(title = "Privacy") {
                            N2K02SettingsRow(title = "Permission use",
                                subtitle = "PCL uses permissions for the selected phone role. Grant only the access needed for the features you want to use.",
                                icon = Icons.Default.CheckCircle)
                            N2K02SettingsDivider()
                            N2K02SettingsRow(
                                title = if (running) "Stop the link before resetting the role" else "Reset device role",
                                icon = Icons.Default.Sync,
                                enabled = !running,
                                onClick = { roleSelected = false; prefs.edit().remove(Prefs.ROLE).apply(); screen = MainTab.SETTINGS; refresh() },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoleChoiceRow(title: String, description: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
    chosen: Boolean, enabled: Boolean, onClick: () -> Unit) {
    N2K02SettingsRow(
        title = title, subtitle = description, icon = icon,
        modifier = Modifier.semantics {
            selected = chosen
            if (!enabled) disabled()
        },
        // A running link locks role changes, but the active role remains readable.
        onClick = if (enabled) onClick else null, showChevron = false,
        trailing = { if (chosen) N2K02DashboardStatusChip("Selected", N2K02DashboardTone.GOOD, compact = true) },
    )
}

@Composable
private fun PermissionSetupRow(title: String, description: String, ready: Boolean, action: () -> Unit) {
    N2K02SettingsRow(
        title = title, subtitle = description,
        icon = Icons.Default.CheckCircle, showChevron = false,
        trailing = {
            N2K02DashboardStatusChip(if (ready) "Granted" else "Not granted",
                if (ready) N2K02DashboardTone.GOOD else N2K02DashboardTone.WARN, compact = true)
        },
    )
    // Permission launch is a separate explicit action, never an implicit row tap.
    if (!ready) Row(Modifier.fillMaxWidth().padding(end = 16.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.End) {
        Button(onClick = action, modifier = Modifier.heightIn(min = 48.dp)) { Text("Allow") }
    }
}

@Composable
private fun SectionCard(title: String, subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Default.Settings,
    content: @Composable ColumnScope.() -> Unit) {
    N2K02DashboardPanel(Modifier.fillMaxWidth(), compact = true) {
        N2K02DashboardSectionHeader(title, icon, subtitle = subtitle, compact = true)
        content()
    }
}

@Composable
private fun PCLTheme(content: @Composable () -> Unit) {
    N2K02Theme { N2K02DashboardTheme(content = content) }
}
