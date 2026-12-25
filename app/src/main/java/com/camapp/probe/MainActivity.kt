package com.camapp.probe

import android.Manifest.permission.CAMERA
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.core.net.toUri
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*

private val amber = Color(0xFFFFB76A)
private val ink = Color(0xFF101112)
private val paper = Color(0xFFE9E7E4)
private val colors = darkColorScheme(
    primary = amber, onPrimary = ink,
    background = ink, onBackground = paper,
    surface = ink, onSurface = paper, onSurfaceVariant = Color(0xFFB5B2AE),
    surfaceContainerHigh = Color(0xFF1F2123),
    outline = Color(0xFF8A8783), outlineVariant = Color(0xFF626468),
)

/** What a tap on the preview does, or null if this camera ignores taps. */
private val CameraProfile.tapAction: String?
    get() = tap?.let {
        when {
            it.focus && it.expose -> "focus and meter"
            it.focus -> "focus"
            else -> "meter"
        }
    }

class MainActivity : ComponentActivity() {
    private var resumed by mutableStateOf(false)
    private var allowed by mutableStateOf(false)
    private var quadrant = 0
    private val darkroom by viewModels<DarkroomModel>()
    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                quadrant = stableQuadrant(angle, quadrant)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        allowed = checkSelfPermission(CAMERA) == PERMISSION_GRANTED
        orientation.enable()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        orientation.disable()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        quadrant = (360 - (window.decorView.display?.rotation ?: 0) * 90) % 360
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = ink) {
                    Probe()
                }
            }
        }
    }

    @Composable
    private fun Probe() {
        var denied by rememberSaveable { mutableStateOf(false) }
        val permission = rememberLauncherForActivityResult(RequestPermission()) {
            allowed = it
            denied = !it
        }
        var inDarkroom by rememberSaveable { mutableStateOf(false) }
        var info by rememberSaveable { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        val active = resumed && allowed && !inDarkroom
        var status by remember(active, attempt) { mutableStateOf<CameraStatus>(CameraStatus.Opening) }
        var profile by remember(allowed, attempt) { mutableStateOf<CameraProfile?>(null) }
        var last by remember(active, attempt) { mutableStateOf<String?>(null) }
        var ev by remember(active, attempt) { mutableIntStateOf(0) }
        val connection = remember(active, attempt) { CameraConnection() }
        LaunchedEffect(allowed, attempt) {
            if (!allowed) return@LaunchedEffect
            try {
                profile = withContext(Dispatchers.IO) {
                    getSystemService(CameraManager::class.java).probeRear()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                status = CameraStatus.Error(e.message ?: "Cannot read camera capabilities.")
            }
        }

        if (inDarkroom) {
            Darkroom(darkroom) { inDarkroom = false }
            return
        }
        Column(Modifier.safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            ScreenHeader("CamApp") {
                TextButton({ info = true }, enabled = allowed && profile != null) { Text("Sensor") }
                TextButton({ inDarkroom = true }, enabled = status != CameraStatus.Capturing && status != CameraStatus.Writing) {
                    Text("Darkroom")
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), Alignment.Center) {
                val camera = profile
                val failure = status as? CameraStatus.Error
                when {
                    !allowed -> CameraPrompt(denied,
                        { permission.launch(CAMERA) },
                        { startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:$packageName".toUri())) },
                        { inDarkroom = true })
                    failure != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(failure.message, Modifier.padding(16.dp))
                        Button({ attempt++ }) { Text("Reopen camera") }
                    }
                    active && camera != null -> key(camera, attempt) {
                        AndroidView(factory = { context ->
                            Viewfinder(context, camera, { texture ->
                                connection.attach(context, camera, texture, darkroom.negatives,
                                    onStatus = { status = it }, onMessage = { last = it })
                            }, connection::detach, connection::meter).apply {
                                // Some cameras can do only one of the two at a point.
                                camera.tapAction?.let {
                                    contentDescription = "Viewfinder. Activate to $it at the centre."
                                }
                            }
                        }, modifier = Modifier.fillMaxSize())
                        Text(camera.raw?.let { "RAW    ${it.width} × ${it.height}" } ?: "PREVIEW ONLY",
                            Modifier.align(Alignment.TopStart).padding(12.dp)
                                .background(Color.Black.copy(alpha = .7f)).padding(8.dp),
                            color = amber, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }
            if (allowed) {
                val raw = profile?.raw
                val message = when (status) {
                    CameraStatus.Opening -> "Opening camera…"
                    CameraStatus.Capturing -> "Capturing…"
                    CameraStatus.Writing -> "Saving original…"
                    is CameraStatus.Error -> "Camera stopped"
                    CameraStatus.Streaming -> if (raw == null) "No supported Bayer RAW size on this camera"
                        else last ?: "Ready to shoot   ·   ${profile?.tapAction?.let { "Tap to $it" } ?: "DNG"}"
                }
                Text(message, Modifier.padding(6.dp), fontSize = 13.sp)
                val enabled = active && raw != null && status == CameraStatus.Streaming
                val current = profile
                if (current != null && current.exposureStep > 0 && current.exposureRange != 0..0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ ev-- }, enabled = enabled && ev > current.exposureRange.first,
                            modifier = Modifier.semantics { contentDescription = "Decrease exposure" }) { Text("−") }
                        TextButton({ ev = 0 }, enabled = enabled,
                            modifier = Modifier.semantics { contentDescription = "Reset exposure" }) {
                            Text("EV %+.1f".format(ev * current.exposureStep))
                        }
                        TextButton({ ev++ }, enabled = enabled && ev < current.exposureRange.last,
                            modifier = Modifier.semantics { contentDescription = "Increase exposure" }) { Text("+") }
                    }
                }
                LaunchedEffect(ev, connection, status) {
                    if (enabled) connection.exposure(ev)
                }
                Box(Modifier.padding(bottom = 12.dp).size(76.dp).clip(CircleShape)
                    .border(2.dp, if (enabled) amber else Color.Gray, CircleShape)
                    .clickable(enabled = enabled, role = Role.Button) { connection.shoot(quadrant) }
                    .semantics { contentDescription = "Capture RAW photo" }
                    .padding(6.dp).background(if (enabled) Color.White else Color.DarkGray, CircleShape))
            }
        }
        if (info) SensorDialog(profile) { info = false }
    }
}

@Composable
private fun CameraPrompt(denied: Boolean, request: () -> Unit, settings: () -> Unit, darkroom: () -> Unit) {
    Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState())) {
        Text("RAW CAMERA", color = amber, fontFamily = FontFamily.Monospace)
        Text("Keep the negative", fontSize = 28.sp, modifier = Modifier.padding(vertical = 12.dp))
        Text(if (denied) "Camera access is off. Allow access to take new photos."
            else "Shoot a DNG on this phone. Originals stay private until you export them. Uninstalling removes private copies.")
        Button(request, Modifier.padding(top = 20.dp)) { Text("Use camera") }
        if (denied) TextButton(settings) { Text("Open settings") }
        Text("You can also import a DNG from this phone. The darkroom doesn't need the camera.",
            Modifier.padding(top = 20.dp))
        OutlinedButton(darkroom, Modifier.padding(top = 8.dp)) { Text("Open darkroom") }
    }
}

@Composable
private fun SensorDialog(camera: CameraProfile?, dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text("Camera report") }, text = {
        Text("${android.os.Build.MODEL}   ·   API ${android.os.Build.VERSION.SDK_INT}\nActive rear ID  ${camera?.id}\n" +
            "Tap on preview  ${camera?.tapAction ?: "not supported"}\n\n${camera?.report.orEmpty()}",
            Modifier.verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace)
    }, confirmButton = { TextButton(dismiss) { Text("Close") } })
}
