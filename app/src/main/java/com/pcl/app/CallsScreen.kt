@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.pcl.app

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import android.telephony.PhoneNumberUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PhoneDisabled
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import dev.n2k02.theme.N2K02DashboardPanel
import dev.n2k02.theme.N2K02DashboardSectionHeader
import dev.n2k02.theme.N2K02DashboardTone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import dev.n2k02.theme.N2K02TouchFeedback

/** What the Calls tab shows. Read from [LinkService] by MainActivity on every refresh. */
internal class CallsUi(
    val connected: Boolean,
    val callState: String,
    val callDisplay: String,
    val simStatus: String?,
    /** The SIM call was answered or placed on the Gateway itself. */
    val simOnGateway: Boolean,
    val controlsRestricted: Boolean = false,
    val contacts: List<Contact>,
    val nameBook: NameBook,
    val gatewayVolume: Int,
    val gatewayMaxVolume: Int,
    val gatewayAudioRoute: String,
    val gatewayAudioError: String? = null,
    val gatewayVolumeMode: String,
    val gatewayAvailableAudioRoutes: Set<String> = emptySet(),
    val availableSimSlots: Set<Int> = emptySet(),
    val advanced: AdvancedSnapshot = AdvancedSnapshot(0,emptyList()),
    val advancedStatus: String = "",
    val advancedBusy: Boolean = false,
    val liveVoiceAvailable: Boolean = false,
    val liveVoiceBusy: Boolean = false,
    val liveVoiceStatus: String = "",
)

class CallsActions(
    val simCall: (number: String, name: String) -> Unit,
    val answer: () -> Unit,
    val reject: () -> Unit,
    val hangUp: () -> Unit,
    val syncContacts: () -> Unit,
    val setGatewayVolume: (Int) -> Unit,
    val setGatewayVolumeMode: (String) -> Unit,
    val setGatewayRoute: (String) -> Unit,
    val refreshGatewayAudio: () -> Unit,
    val simCallFromSlot: (number: String, name: String, slot: Int) -> Unit = { _, _, _ -> },
    val advancedAction: (Long,Int,String) -> Unit = { _,_,_ -> },
    val startLiveVoice: () -> Unit = {},
    val stopLiveVoice: () -> Unit = {},
)

private enum class CallsSection(val label: String, val icon: ImageVector) {
    KEYPAD("Keypad", Icons.Default.Dialpad),
    RECENTS("Recents", Icons.Default.History),
    CONTACTS("Contacts", Icons.Default.Contacts),
}

/** Green that reads as "call" in both light and dark themes. */
internal val CallGreen = Color(0xFF0B7139)

/**
 * Remote: the Calls tab. A dial keypad with smart search (type 5-6-2 to find "Joan"),
 * recent calls through the Gateway, contacts with favourites, and the live call on top.
 */
@Composable
internal fun CallsScreen(ui: CallsUi, actions: CallsActions, modifier: Modifier = Modifier) {
    var section by rememberSaveable { mutableStateOf(CallsSection.KEYPAD) }
    var number by rememberSaveable { mutableStateOf("") }
    val unseenMissed by CallHistory.unseenMissed.collectAsState()
    val names = ui.nameBook

    // Opening Recents counts as having seen the missed calls.
    LaunchedEffect(section, unseenMissed) {
        if (section == CallsSection.RECENTS && unseenMissed > 0) CallHistory.markMissedSeen()
    }

    val edit: (String) -> Unit = { n -> number = n; section = CallsSection.KEYPAD }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (ui.callState != LinkService.CALL_IDLE || ui.advanced.calls.isNotEmpty()) {
            // Leave screen space for the dialer and allow the optional controls
            // to scroll independently at large text sizes or in landscape.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val panelLimit = maxHeight * 0.66f
                Column(Modifier.fillMaxWidth().heightIn(max = panelLimit)
                    .verticalScroll(rememberScrollState())) {
                    RemoteAdvancedCalls(ui.advanced,ui.advancedStatus,ui.advancedBusy,actions.advancedAction)
                    if(ui.liveVoiceAvailable || ui.liveVoiceBusy) {
                        Text("Live call audio · experimental", style = MaterialTheme.typography.titleMedium)
                        Text(ui.liveVoiceStatus, style = MaterialTheme.typography.bodySmall)
                        Text("Both call screens must remain open. The Gateway must allow this call first.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = if(ui.liveVoiceBusy) actions.stopLiveVoice else actions.startLiveVoice,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(if(ui.liveVoiceBusy) "Return audio to Gateway" else "Start live audio")
                        }
                    }
                    if (ui.callState != LinkService.CALL_IDLE) ActiveCallCard(ui, actions)
                }
            }
            Spacer(Modifier.height(10.dp))
        } else if (!ui.connected) {
            Text(
                "Not connected to the Gateway. You can browse calls and contacts; calling needs the link.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(vertical = 6.dp),
            )
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            CallsSection.entries.forEachIndexed { i, s ->
                SegmentedButton(
                    selected = section == s,
                    onClick = { section = s },
                    shape = SegmentedButtonDefaults.itemShape(index = i, count = CallsSection.entries.size),
                    icon = {
                        if (s == CallsSection.RECENTS && unseenMissed > 0) {
                            BadgedBox(badge = { Badge { Text("$unseenMissed") } }) {
                                Icon(s.icon, null, Modifier.size(18.dp))
                            }
                        } else {
                            Icon(s.icon, null, Modifier.size(18.dp))
                        }
                    },
                    label = { Text(s.label, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (section) {
                CallsSection.KEYPAD -> KeypadPane(ui, actions, names, number, onNumber = { number = it })
                CallsSection.RECENTS -> RecentsPane(ui, actions, names, onEdit = edit)
                CallsSection.CONTACTS -> ContactsPane(ui, actions, onEdit = edit)
            }
        }
    }
}

// ---------------------------------------------------------------- live call

@Composable
private fun ActiveCallCard(ui: CallsUi, actions: CallsActions) {
    val ringing = ui.callState == LinkService.CALL_RINGING
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(ui.callState) {
        while (ui.callState == LinkService.CALL_OFFHOOK) {
            now = SystemClock.elapsedRealtime()
            delay(1_000)
        }
    }
    val since = CallHistory.connectedSince
    N2K02DashboardPanel(Modifier.fillMaxWidth()) {
        N2K02DashboardSectionHeader(
            title = when {
                ringing -> "Incoming SIM call"
                ui.simOnGateway -> "Taken on the Gateway"
                since > 0 -> "On a call · ${duration((now - since) / 1000)}"
                else -> "Calling…"
            },
            icon = Icons.Default.PhoneInTalk,
            tone = if (ringing) N2K02DashboardTone.WARN else N2K02DashboardTone.INFO,
        )
        Text(ui.callDisplay, style = MaterialTheme.typography.bodyLarge, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        if (ui.controlsRestricted && ui.advanced.calls.isEmpty()) {
            Text("Concurrent SIM calls or call waiting: use the Gateway phone for Answer, Decline or Hangup.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium)
        }
        // Essential call actions precede optional audio routing controls, so
        // the user can reach them immediately even in the scrolled layout.
        if (ui.advanced.calls.isEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            if (ringing) {
                FilledTonalButton(
                    onClick = actions.reject,
                    enabled = !ui.controlsRestricted,
                    colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Icon(Icons.Default.CallEnd, null); Spacer(Modifier.width(6.dp)); Text("Decline") }
                FilledTonalButton(
                    onClick = actions.answer,
                    enabled = !ui.controlsRestricted,
                    colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                        containerColor = CallGreen, contentColor = Color.White,
                    ),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Icon(Icons.Default.Call, null); Spacer(Modifier.width(6.dp)); Text("Answer") }
            } else {
                FilledTonalButton(
                    onClick = actions.hangUp,
                    enabled = !ui.controlsRestricted,
                    colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Icon(Icons.Default.CallEnd, null); Spacer(Modifier.width(6.dp)); Text("Hang up") }
            }
        }
        if (ui.connected) {
            LaunchedEffect(ui.callState) {
                while (true) {
                    actions.refreshGatewayAudio()
                    delay(3000)
                }
            }
            Text("Gateway volume mode")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("AUTO" to "Auto", "CALL" to "Call", "MEDIA" to "Media", "RING" to "Ringtone")
                    .forEach { (mode, label) ->
                        FilterChip(
                            selected = ui.gatewayVolumeMode == mode,
                            onClick = { actions.setGatewayVolumeMode(mode) },
                            label = { Text(label) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
            }
            // Keep the Remote thumb optimistic until the Gateway confirms its
            // real level, fails the request, or the command timeout expires.
            // Intermediate AUDIO_STATUS snapshots must not jerk it backward.
            var localVolume by remember(ui.callState) {
                mutableStateOf(ui.gatewayVolume.toFloat())
            }
            var isDraggingVolume by remember(ui.callState) { mutableStateOf(false) }
            var pendingVolume by remember(ui.callState) { mutableStateOf<Int?>(null) }
            LaunchedEffect(ui.gatewayVolume, pendingVolume) {
                if (pendingVolume == ui.gatewayVolume) pendingVolume = null
            }
            LaunchedEffect(ui.gatewayVolume, ui.gatewayMaxVolume, pendingVolume,
                isDraggingVolume) {
                if (!isDraggingVolume && pendingVolume == null)
                    localVolume = ui.gatewayVolume.toFloat()
            }
            LaunchedEffect(pendingVolume) {
                if (pendingVolume != null) {
                    delay(5_500L)
                    pendingVolume = null
                }
            }
            LaunchedEffect(ui.gatewayAudioError) {
                if (ui.gatewayAudioError != null) pendingVolume = null
            }
            val visibleVolume = localVolume.roundToInt()
                .coerceIn(0, ui.gatewayMaxVolume.coerceAtLeast(1))
            Text("Gateway volume: $visibleVolume / ${ui.gatewayMaxVolume}" +
                if (pendingVolume != null) " · applying…" else "")
            Slider(
                value = localVolume.coerceIn(0f, ui.gatewayMaxVolume.coerceAtLeast(1).toFloat()),
                onValueChange = {
                    pendingVolume = null
                    localVolume = it
                    isDraggingVolume = true
                },
                onValueChangeFinished = {
                    val target = localVolume.roundToInt()
                    pendingVolume = target
                    isDraggingVolume = false
                    actions.setGatewayVolume(target)
                },
                valueRange = 0f..ui.gatewayMaxVolume.coerceAtLeast(1).toFloat(),
                steps = (ui.gatewayMaxVolume - 1).coerceAtLeast(0),
                enabled = !ui.controlsRestricted,
            )
            Text("SIM audio output: " + ui.gatewayAudioRoute)
            ui.gatewayAudioError?.let { error ->
                Text(error, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("EARPIECE" to "Earpiece", "SPEAKER" to "Speaker",
                    "BLUETOOTH" to "Bluetooth").forEach { (route, label) ->
                    OutlinedButton(
                        onClick = { actions.setGatewayRoute(route) },
                        enabled = ui.callState == LinkService.CALL_OFFHOOK &&
                            !ui.controlsRestricted &&
                            route in ui.gatewayAvailableAudioRoutes &&
                            ui.gatewayAudioRoute != route,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(label) }
                }
            }
        }
        Text(
            "Talk through the Gateway or its Bluetooth headset.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

// ---------------------------------------------------------------- keypad

private val KEYS = listOf(
    "1" to "", "2" to "ABC", "3" to "DEF",
    "4" to "GHI", "5" to "JKL", "6" to "MNO",
    "7" to "PQRS", "8" to "TUV", "9" to "WXYZ",
    "*" to "", "0" to "+", "#" to "",
)

@Composable
private fun KeypadPane(
    ui: CallsUi,
    actions: CallsActions,
    names: NameBook,
    number: String,
    onNumber: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val favourites by Favourites.list.collectAsState()
    val history by CallHistory.records.collectAsState()
    // Learned on this phone from the calls it has seen; worked out again when the keypad opens.
    val likely = remember(history, names, favourites) {
        CallPredictor.likelyNext(history, System.currentTimeMillis()).map { guess ->
            Contact(names.exact(guess.number)?.name ?: guess.name, guess.number)
        }
    }

    // Key tones like a phone's dial pad, only when the ringer is on.
    val tones = remember { runCatching { ToneGenerator(AudioManager.STREAM_DTMF, 60) }.getOrNull() }
    DisposableEffect(Unit) { onDispose { tones?.release() } }
    val audio = remember { context.getSystemService(AudioManager::class.java) }

    fun press(key: String) {
        if (audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            toneFor(key)?.let { tone -> runCatching { tones?.startTone(tone, 120) } }
        }
        if (number.length < 32) onNumber(number + key)
    }

    val match = names.exact(number)
    val suggestions = remember(number, names) { if (match != null) emptyList() else names.smartSearch(number, 2) }
    val name = match?.name.orEmpty()

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            // Top area: favourites when nothing is typed, otherwise matching contacts.
            Box(Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.BottomCenter) {
                if (number.isEmpty() && (likely.isNotEmpty() || favourites.isNotEmpty())) {
                    FavouriteStrip(likely, favourites) { c -> onNumber(ContactStore.dialString(c.number)) }
                } else if (suggestions.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth()) {
                        suggestions.forEach { c ->
                            Row(
                                Modifier.fillMaxWidth().clickable { onNumber(ContactStore.dialString(c.number)) }
                                    .padding(horizontal = 4.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Avatar(c.name.ifEmpty { c.number }, 36.dp)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(c.name.ifEmpty { c.number }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                    if (c.name.isNotEmpty()) Text(c.number, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }

            // The number, with the contact it belongs to. Long-press to paste.
            // A plain tap does nothing here, so it stays still.
            N2K02TouchFeedback(enabled = false) {
                Text(
                    if (number.isEmpty()) "Enter a number" else formatNumber(number),
                    style = when {
                        number.isEmpty() -> MaterialTheme.typography.headlineSmall
                        number.length <= 12 -> MaterialTheme.typography.displaySmall
                        number.length <= 16 -> MaterialTheme.typography.headlineLarge
                        else -> MaterialTheme.typography.headlineSmall
                    },
                    color = if (number.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().combinedClickable(
                        onClick = {},
                        onLongClick = {
                            val pasted = clipboard.getText()?.text.orEmpty()
                                .filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
                            if (pasted.isNotEmpty()) onNumber(pasted.take(32))
                        },
                    ).padding(top = 8.dp),
                )
            }
            Text(
                when {
                    name.isNotEmpty() -> name
                    number.isEmpty() -> "Long-press here to paste a number"
                    else -> " "
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
            StatusLine(ui)
            Spacer(Modifier.height(8.dp))

            // Keys fill all the space left, like the Google Dialer: 4 rows of keys + the call row.
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)) {
                val hGap = 14.dp
                val vGap = 8.dp
                val byWidth = (maxWidth - hGap * 2) / 3
                val byHeight = (maxHeight - vGap * 4) / 5
                val key = minOf(byWidth, byHeight, 112.dp).coerceAtLeast(48.dp)

                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(vGap, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    KEYS.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(hGap)) {
                            row.forEach { (digit, letters) ->
                                DialKey(digit, letters, key,
                                    onClick = { press(digit) },
                                    onLongClick = if (digit == "0") ({ press("+") }) else null,
                                )
                            }
                        }
                    }

                    // SIM call · Delete, in the same three columns as the keys.
                    Row(horizontalArrangement = Arrangement.spacedBy(hGap), verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.size(key))
                        FilledTonalIconButton(
                            onClick = { actions.simCall(number, name) },
                            enabled = ui.connected && CallerId.asDialable(number).isNotEmpty() &&
                                ui.callState == LinkService.CALL_IDLE,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = CallGreen, contentColor = Color.White),
                            modifier = Modifier.size(key),
                        ) { Icon(Icons.Default.Call, contentDescription = "Call through the Gateway SIM", Modifier.size(key * 0.4f)) }
                        Box(
                            Modifier.size(key).clip(CircleShape).combinedClickable(
                                enabled = number.isNotEmpty(),
                                onClick = { onNumber(number.dropLast(1)) },
                                onLongClick = { onNumber("") },
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (number.isNotEmpty()) Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Delete (hold to clear)", Modifier.size(key * 0.3f))
                        }
                    }
                }
            }
        }
}

@Composable
private fun DialKey(digit: String, letters: String, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit, onLongClick: (() -> Unit)?) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.size(size).clip(CircleShape).combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(digit, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.Normal, lineHeight = (size.value * 0.46f).sp)
            if (letters.isNotEmpty()) {
                Text(letters, fontSize = (size.value * 0.14f).coerceAtLeast(9f).sp, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun FavouriteStrip(likely: List<Contact>, saved: List<Contact>, onPick: (Contact) -> Unit) {
    val likelyKeys = likely.map { Favourites.key(it.number) }.toSet()
    val favourites = likely + saved.filterNot { Favourites.key(it.number) in likelyKeys }
    Column(Modifier.fillMaxWidth()) {
        Text(when {
            likely.isEmpty() -> "Favourites"
            favourites.size > likely.size -> "Likely now and favourites"
            else -> "Likely now, learned from your calls"
        }, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(favourites, key = { Favourites.key(it.number) }) { c ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.width(64.dp).clip(MaterialTheme.shapes.medium).clickable { onPick(c) }.padding(4.dp),
                ) {
                    Avatar(c.name.ifEmpty { c.number }, 48.dp)
                    Text(
                        c.name.ifEmpty { c.number }.substringBefore(' '),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The last SIM request's result, so a failed call isn't silent. */
@Composable
private fun StatusLine(ui: CallsUi) {
    val sim = ui.simStatus?.takeIf { it.startsWith("FAILED:") || it.startsWith("PENDING:") }
    val status = sim
    AnimatedVisibility(status != null) {
        val s = status.orEmpty()
        Text(
            s.substringAfter(": "),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            color = when {
                s.startsWith("FAILED:") -> MaterialTheme.colorScheme.error
                s.startsWith("OK:") -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
    }
}

// ---------------------------------------------------------------- recents

@Composable
private fun RecentsPane(ui: CallsUi, actions: CallsActions, names: NameBook, onEdit: (String) -> Unit) {
    val records by CallHistory.records.collectAsState()
    val context = LocalContext.current
    var simFilter by rememberSaveable { mutableStateOf(SimRecentsAnalytics.Filter.ALL.name) }
    var expandedRecent by rememberSaveable { mutableStateOf("") }
    val selectedFilter = SimRecentsAnalytics.Filter.entries.firstOrNull { it.name == simFilter }
        ?: SimRecentsAnalytics.Filter.ALL
    val shownRecords = SimRecentsAnalytics.filter(records, selectedFilter)
    var confirmClear by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<CallHistory.Record?>(null) }

    if (records.isEmpty()) {
        EmptyState(Icons.Default.History, "No calls yet", "Calls you make or get through the Gateway show up here.")
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(SimRecentsAnalytics.Filter.entries, key = { it.name }) { choice ->
                    FilterChip(selected = choice == selectedFilter, onClick = { simFilter = choice.name },
                        label = { Text(choice.title, maxLines = 1) })
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("${shownRecords.size} saved SIM calls (latest 100)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                TextButton(onClick = { confirmClear = true }) {
                    Icon(Icons.Default.DeleteSweep, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Clear")
                }
            }
        }
        var lastDay = ""
        shownRecords.forEachIndexed { index, record ->
            val day = dayLabel(record.at)
            if (day != lastDay) {
                lastDay = day
                item(key = "day-$index") {
                    Text(day, style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                }
            }
            item(key = "call-$index-${record.at}") {
                val name = record.name.ifEmpty { names.exact(record.number)?.name.orEmpty() }
                val flags = RecentCallActionsPolicy.availability(
                    record, ui.connected, ui.callState == LinkService.CALL_IDLE, ui.availableSimSlots)
                val key = "$index-${record.at}"
                Column {
                    ListItem(
                        modifier = Modifier.clickable {
                            expandedRecent = if (expandedRecent == key) "" else key
                        },
                        headlineContent = {
                            Text(name.ifEmpty { record.number.ifEmpty { "Unknown number" } },
                                color = if (record.type == CallHistory.Type.MISSED)
                                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        },
                        supportingContent = {
                            Text(buildString {
                                append(typeLabel(record.type))
                                append(" · ").append(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(record.at)))
                                if (record.durationSec > 0) append(" · ").append(duration(record.durationSec))
                                append(" · ").append(record.simIdentity?.description() ?: "SIM")
                                if (name.isNotEmpty() && record.number.isNotEmpty())
                                    append(" · ").append(record.number)
                            })
                        },
                        leadingContent = {
                            Icon(typeIcon(record.type), contentDescription = typeLabel(record.type),
                                tint = if (record.type == CallHistory.Type.MISSED || record.type == CallHistory.Type.DECLINED)
                                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        },
                        trailingContent = {
                            if (flags.quickCall) {
                                IconButton(onClick = { actions.simCall(record.number, name) }) {
                                    Icon(Icons.Default.Call, contentDescription = "Call ${record.number}",
                                        tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        },
                    )
                    AnimatedVisibility(visible = expandedRecent == key) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                TextButton(onClick = { Favourites.toggle(Contact(name, record.number)) },
                                    enabled = flags.contact) {
                                    Text(if (Favourites.isFavourite(record.number)) "Unstar" else "Favourite")
                                }
                                TextButton(onClick = { onEdit(record.number) }, enabled = flags.copy) {
                                    Text("Edit")
                                }
                                TextButton(onClick = {
                                    context.getSystemService(android.content.ClipboardManager::class.java)
                                        ?.setPrimaryClip(android.content.ClipData.newPlainText("Phone number", record.number))
                                }, enabled = flags.copy) { Text("Copy") }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                if (flags.simOne) TextButton(onClick = {
                                    actions.simCallFromSlot(record.number, name, 0)
                                }) { Text("SIM 1") }
                                if (flags.simTwo) TextButton(onClick = {
                                    actions.simCallFromSlot(record.number, name, 1)
                                }) { Text("SIM 2") }
                                TextButton(onClick = {
                                    RecentCallActionsPolicy.share(record, name)?.let { share ->
                                        val intent = android.content.Intent(android.content.Intent.ACTION_SEND)
                                            .setType("text/plain")
                                            .putExtra(android.content.Intent.EXTRA_TEXT, share)
                                        context.startActivity(android.content.Intent.createChooser(intent, "Share call details"))
                                    }
                                }, enabled = flags.share) { Text("Share") }
                                TextButton(onClick = { confirmDelete = record }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear call history?") },
            text = { Text("This removes the list on this phone only. The Gateway's own call log isn't touched.") },
            confirmButton = { TextButton(onClick = { CallHistory.clearSim(); confirmClear = false }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
    confirmDelete?.let { selected ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete recent call?") },
            text = { Text("Only this local history entry will be removed.") },
            confirmButton = { TextButton(onClick = {
                CallHistory.remove(selected)
                confirmDelete = null
            }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

// ---------------------------------------------------------------- contacts

@Composable
private fun ContactsPane(ui: CallsUi, actions: CallsActions, onEdit: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by remember { mutableStateOf<String?>(null) }
    val favourites by Favourites.list.collectAsState()
    val shown = remember(query, ui.contacts) {
        val q = query.trim()
        val qd = ContactStore.digits(q)
        if (q.isEmpty()) ui.contacts else ui.contacts.filter {
            it.name.contains(q, ignoreCase = true) || (qd.isNotEmpty() && ContactStore.digits(it.number).contains(qd))
        }
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search ${ui.contacts.size} contacts") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Clear search") }
                } else {
                    IconButton(onClick = actions.syncContacts, enabled = ui.connected) { Icon(Icons.Default.Sync, "Sync contacts from the Gateway") }
                }
            },
            singleLine = true,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth(),
        )
        if (ui.contacts.isEmpty()) {
            EmptyState(Icons.Default.Contacts, "No contacts yet", "Tap the sync button to copy the Gateway's contacts to this phone.")
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
            if (query.isEmpty() && favourites.isNotEmpty()) {
                item { SectionLabel("Favourites") }
                items(favourites, key = { "fav-" + Favourites.key(it.number) }) { c ->
                    ContactRow(c, expanded, { expanded = it }, ui, actions, onEdit, prefix = "fav-")
                }
                item { SectionLabel("All contacts") }
            }
            items(shown, key = { "all-" + it.number + it.name }) { c ->
                ContactRow(c, expanded, { expanded = it }, ui, actions, onEdit, prefix = "all-")
            }
        }
    }
}

@Composable
private fun ContactRow(
    c: Contact,
    expanded: String?,
    setExpanded: (String?) -> Unit,
    ui: CallsUi,
    actions: CallsActions,
    onEdit: (String) -> Unit,
    prefix: String,
) {
    val id = prefix + c.number + c.name
    PersonRow(
        title = c.name.ifEmpty { c.number },
        subtitle = if (c.name.isEmpty()) "" else c.number,
        leading = { Avatar(c.name.ifEmpty { c.number }, 40.dp) },
        number = c.number,
        name = c.name,
        expanded = expanded == id,
        onToggle = { setExpanded(if (expanded == id) null else id) },
        ui = ui,
        actions = actions,
        onEdit = onEdit,
    )
}

// ---------------------------------------------------------------- shared rows

/** A person or call: tap to show Call / Favourite / Edit; the phone icon calls at once. */
@Composable
private fun PersonRow(
    title: String,
    subtitle: String,
    leading: @Composable () -> Unit,
    number: String,
    name: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    ui: CallsUi,
    actions: CallsActions,
    onEdit: (String) -> Unit,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val canCall = ui.connected && CallerId.asDialable(number).isNotEmpty() &&
        ui.callState == LinkService.CALL_IDLE
    val favourite = Favourites.list.collectAsState().value.any { Favourites.key(it.number) == Favourites.key(number) }
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { leading() }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = titleColor, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f, fill = false))
                    if (favourite) {
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.Default.Star, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (subtitle.isNotEmpty()) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = { actions.simCall(number, name) }, enabled = canCall) {
                Icon(Icons.Default.Call, contentDescription = "Call $title through the Gateway SIM", tint = if (canCall) N2K02DashboardTone.GOOD.uiAccent else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AnimatedVisibility(expanded) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(start = 52.dp, top = 6.dp),
            ) {
                ChipButton(if (favourite) Icons.Default.Star else Icons.Default.StarBorder, if (favourite) "Unstar" else "Favourite", enabled = number.isNotEmpty()) {
                    Favourites.toggle(Contact(name, number))
                }
                ChipButton(Icons.Default.Edit, "Edit", enabled = number.isNotEmpty()) { onEdit(number) }
            }
        }
    }
}

@Composable
private fun ChipButton(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Avatar(name: String, size: androidx.compose.ui.unit.Dp) {
    val colors = listOf(
        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
        MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
        MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
    )
    val (bg, fg) = colors[(name.hashCode() and 0x7fffffff) % colors.size]
    val initial = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
    Surface(shape = CircleShape, color = bg, contentColor = fg, modifier = Modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) {
            Text(initial, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
}

@Composable
private fun EmptyState(icon: ImageVector, title: String, text: String) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

// ---------------------------------------------------------------- helpers

/** Contacts looked up by number (any format) and by keypad letters. */
internal class NameBook(contacts: List<Contact>) {
    private val byNumber = HashMap<String, Contact>()
    private val search = DialSearch(contacts)

    init {
        contacts.forEach { c -> Favourites.key(c.number).takeIf { it.length >= 6 }?.let { byNumber.putIfAbsent(it, c) } }
    }

    fun exact(number: String): Contact? = Favourites.key(number).takeIf { it.length >= 6 }?.let { byNumber[it] }

    /** Typing 5-6-2 finds "Joan" (J=5, O=6, A=2); digits also match inside numbers. */
    fun smartSearch(typed: String, limit: Int): List<Contact> = search.find(typed, limit)
}

private fun toneFor(key: String): Int? = when (key) {
    "0", "+" -> ToneGenerator.TONE_DTMF_0
    "1" -> ToneGenerator.TONE_DTMF_1
    "2" -> ToneGenerator.TONE_DTMF_2
    "3" -> ToneGenerator.TONE_DTMF_3
    "4" -> ToneGenerator.TONE_DTMF_4
    "5" -> ToneGenerator.TONE_DTMF_5
    "6" -> ToneGenerator.TONE_DTMF_6
    "7" -> ToneGenerator.TONE_DTMF_7
    "8" -> ToneGenerator.TONE_DTMF_8
    "9" -> ToneGenerator.TONE_DTMF_9
    "*" -> ToneGenerator.TONE_DTMF_S
    "#" -> ToneGenerator.TONE_DTMF_P
    else -> null
}

private fun formatNumber(number: String): String =
    runCatching { PhoneNumberUtils.formatNumber(number, Locale.getDefault().country) }.getOrNull() ?: number

private fun duration(seconds: Long): String =
    if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, (seconds / 60) % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)

private fun typeLabel(t: CallHistory.Type): String = when (t) {
    CallHistory.Type.INCOMING -> "Incoming"
    CallHistory.Type.OUTGOING -> "Outgoing"
    CallHistory.Type.MISSED -> "Missed"
    CallHistory.Type.DECLINED -> "Declined"
}

private fun typeIcon(t: CallHistory.Type): ImageVector = when (t) {
    CallHistory.Type.INCOMING -> Icons.AutoMirrored.Filled.CallReceived
    CallHistory.Type.OUTGOING -> Icons.AutoMirrored.Filled.CallMade
    CallHistory.Type.MISSED -> Icons.AutoMirrored.Filled.CallMissed
    CallHistory.Type.DECLINED -> Icons.Default.PhoneDisabled
}

private fun dayLabel(at: Long): String {
    val day = Calendar.getInstance().apply { timeInMillis = at }
    val today = Calendar.getInstance()
    fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    if (same(day, today)) return "Today"
    today.add(Calendar.DAY_OF_YEAR, -1)
    if (same(day, today)) return "Yesterday"
    return DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))
}
