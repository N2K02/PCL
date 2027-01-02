package com.pcl.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.n2k02.theme.N2K02Theme
import dev.n2k02.theme.N2K02DashboardTheme

/** Minimal call-only lock-screen surface. Never exposes Recents, Contacts or Settings. */
class IncomingCallActivity : ComponentActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private var caller by mutableStateOf("")
    private var submitted by mutableStateOf(false)
    private var presentedToken: Long? = null
    private val refresh = object : Runnable {
        override fun run() {
            val service = Hub.service
            if (service?.role != LinkService.ROLE_REMOTE || !service.isActive ||
                presentedToken == null || service.currentIncomingToken() != presentedToken) {
                finish()
                return
            }
            caller = service.display()
            if (submitted && service.callControlError?.startsWith("PENDING:") != true) submitted = false
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        enableEdgeToEdge()
        presentedToken = Hub.service?.currentIncomingToken()
        caller = Hub.service?.display().orEmpty()
        setContent {
            N2K02Theme {
                N2K02DashboardTheme {
                    IncomingCallScreen(caller, enabled = !submitted,
                        onDecline = { submit { Hub.service?.rejectForCall(presentedToken) } },
                        onAnswer = { submit { Hub.service?.answerForCall(presentedToken) } })
                }
            }
        }
    }

    /** One request per tap; the buttons come back if the Gateway refuses. */
    private fun submit(request: () -> Unit) {
        if (!submitted) {
            submitted = true
            request()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        presentedToken = Hub.service?.currentIncomingToken()
        submitted = false
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }
}

@Composable
internal fun IncomingCallScreen(caller: String, enabled: Boolean, onDecline: () -> Unit, onAnswer: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(96.dp)) {
                    Icon(Icons.Default.PhoneInTalk, contentDescription = null, modifier = Modifier.padding(26.dp))
                }
                Spacer(Modifier.height(24.dp))
                Text("Incoming SIM call", style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(caller, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                Text("On the Gateway phone", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                CallButton("Decline", Icons.Default.CallEnd, MaterialTheme.colorScheme.error,
                    MaterialTheme.colorScheme.onError, enabled, onDecline)
                CallButton("Answer", Icons.Default.Call, CallGreen, Color.White, enabled, onAnswer)
            }
        }
    }
}

@Composable
private fun CallButton(label: String, icon: ImageVector, container: Color, content: Color,
                       enabled: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(80.dp),
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = container, contentColor = content)) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}
