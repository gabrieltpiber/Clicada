package com.camapp.probe

import android.Manifest.permission.CAMERA
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import com.camapp.probe.render.Look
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

private const val IN_DARKROOM = "inDarkroom"
private const val NEW_PHOTOS_HINT = "Preview is approximate. You can change the look in the darkroom."
private const val IMPORT_HINT = "You can still import a DNG from this phone. The darkroom doesn't need the camera."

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

    /** Kept here rather than in the composition, so that [onStart] knows which screen comes back. */
    private var darkroomShown by mutableStateOf(false)
    private var inDarkroom: Boolean
        get() = darkroomShown
        set(shown) {
            darkroomShown = shown
            // Before the queue can start another photo. The other way, the camera first has to leave the screen.
            if (!shown) darkroom.setCameraOpen(allowed)
        }

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                quadrant = stableQuadrant(angle, quadrant)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        checkPermission()
        darkroom.setCameraOpen(allowed && !inDarkroom) // First, as the queue carries on once this is visible.
        darkroom.setVisible(true)
    }

    override fun onStop() {
        // A rotation would restart the render, and the wait for the phone to cool.
        if (!isChangingConfigurations) {
            darkroom.setVisible(false)
            darkroom.setCameraOpen(false)
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(IN_DARKROOM, inDarkroom)
    }

    private fun checkPermission() {
        allowed = checkSelfPermission(CAMERA) == PERMISSION_GRANTED
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        thumbnails.clear()
        darkroom.onMemoryPressure()
    }

    override fun onResume() {
        super.onResume()
        checkPermission()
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
        darkroomShown = savedInstanceState?.getBoolean(IN_DARKROOM) ?: false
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
        var info by rememberSaveable { mutableStateOf(false) }
        var choosingLook by rememberSaveable { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        val phone by darkroom.resources.collectAsState()
        val frames by darkroom.queueFrames.collectAsState()
        val captureProblems by darkroom.captureProblems.collectAsState()
        val developing by darkroom.developing.collectAsState()
        var hold by rememberSaveable { mutableStateOf(CameraHold.Open.next(phone, shooting = false)) }
        val wanted = allowed && !inDarkroom && hold == CameraHold.Open
        val active = resumed && wanted
        var status by remember(active, attempt) { mutableStateOf<CameraStatus>(CameraStatus.Opening) }
        var profile by remember(allowed, attempt) { mutableStateOf<CameraProfile?>(null) }
        // Unlike the status, this outlasts a visit to the darkroom, as the camera isn't read again after it.
        var unreadable by remember(allowed, attempt) { mutableStateOf<String?>(null) }
        var last by remember(active, attempt) { mutableStateOf<String?>(null) }
        var ev by remember(active, attempt) { mutableIntStateOf(0) }
        val connection = remember(active, attempt) { CameraConnection() }
        val shooting = status == CameraStatus.Capturing || status == CameraStatus.Writing
        // Corrects what was set ahead of this without knowing of the hold. This isn't whether it is active, or
        // the queue would only hear of the camera after the activity has resumed.
        SideEffect { darkroom.setCameraOpen(wanted) }
        LaunchedEffect(phone, shooting) { hold = hold.next(phone, shooting) }
        LaunchedEffect(allowed, attempt) {
            if (!allowed) return@LaunchedEffect
            try {
                profile = withContext(Dispatchers.IO) {
                    getSystemService(CameraManager::class.java).probeRear()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                unreadable = e.message ?: "Cannot read camera capabilities."
            }
        }

        // Before the early return, as both screens need it. Only an active camera counts, and in the darkroom none is.
        KeepScreenOn(window, keepOn = (active && shooting) || developing)
        if (inDarkroom) {
            Darkroom(darkroom) { inDarkroom = false }
            return
        }
        val inUse = allowed && hold == CameraHold.Open
        val raw = profile?.raw
        val newLook = darkroom.newPhotoLook
        val ready = active && raw != null && newLook != null && status == CameraStatus.Streaming && phone.canUseCamera
        CameraLayout(header = {
            ScreenHeader("clicada.") {
                TextButton({ info = true }, enabled = allowed && profile != null) { Text("Sensor") }
                TextButton({ inDarkroom = true }, enabled = !shooting) { Text("Darkroom") }
            }
        }, viewfinder = { modifier ->
            Box(modifier.background(Color.Black), Alignment.Center) {
                val camera = profile
                val failure = unreadable ?: (status as? CameraStatus.Error)?.message
                when {
                    !allowed -> CameraPrompt(denied,
                        { permission.launch(CAMERA) },
                        { startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:$packageName".toUri())) },
                        { inDarkroom = true })
                    hold == CameraHold.Cooling -> CameraNotice("Camera cooling down.",
                        "You can reopen it once your phone has cooled. Your photos are still in the darkroom.",
                        reopen = null, darkroom = { inDarkroom = true })
                    hold == CameraHold.ReadyToReopen -> CameraNotice("Camera cooled down.",
                        "You can take photos again.",
                        reopen = { hold = hold.reopen() }, darkroom = { inDarkroom = true })
                    failure != null -> CameraNotice(failure, IMPORT_HINT,
                        reopen = { attempt++ }, darkroom = { inDarkroom = true })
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
        }, controls = {
            FilmStrip(frames.orEmpty(), enabled = !shooting) {
                darkroom.open(it)
                inDarkroom = true
            }
            // Imports start with this look too, and they don't need the camera.
            NewPhotosButton(newLook, enabled = !shooting) { choosingLook = true }
            darkroom.newPhotoLookProblem?.let {
                StatusText(it.text, it.failed, MaterialTheme.typography.bodySmall)
            }
            captureProblems.forEach { StatusText(it.text, failed = true, MaterialTheme.typography.bodySmall) }
            if (inUse) {
                val message = if (unreadable != null) "Camera unavailable" else when (status) {
                    CameraStatus.Opening -> "Opening camera…"
                    CameraStatus.Capturing -> "Capturing…"
                    CameraStatus.Writing -> "Saving original…"
                    is CameraStatus.Error -> "Camera stopped"
                    CameraStatus.Streaming -> if (raw == null) "No supported Bayer RAW size on this camera"
                        else last ?: "Ready to shoot   ·   ${profile?.tapAction?.let { "Tap to $it" } ?: "DNG"}"
                }
                Text(message, Modifier.padding(6.dp), fontSize = 13.sp)
                val current = profile
                if (current != null && raw == null) {
                    Text(IMPORT_HINT, Modifier.padding(horizontal = 16.dp), fontSize = 13.sp,
                        textAlign = TextAlign.Center)
                    OutlinedButton({ inDarkroom = true }) { Text("Open darkroom") }
                }
                if (current != null && current.exposureStep > 0 && current.exposureRange != 0..0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ ev-- }, enabled = ready && ev > current.exposureRange.first,
                            modifier = Modifier.semantics { contentDescription = "Decrease exposure" }) { Text("−") }
                        val value = "EV %+.1f".format(ev * current.exposureStep)
                        TextButton({ ev = 0 }, enabled = ready, modifier = Modifier.semantics {
                            contentDescription = "Reset exposure"
                            stateDescription = value
                        }) { Text(value) }
                        TextButton({ ev++ }, enabled = ready && ev < current.exposureRange.last,
                            modifier = Modifier.semantics { contentDescription = "Increase exposure" }) { Text("+") }
                    }
                }
                LaunchedEffect(ev, connection, status) {
                    if (ready) connection.exposure(ev)
                }
            }
        }, shutter = {
            if (inUse) {
                Box(Modifier.padding(bottom = 12.dp).size(76.dp).clip(CircleShape)
                    .border(2.dp, if (ready) amber else Color.Gray, CircleShape)
                    .clickable(enabled = ready, role = Role.Button) {
                        // Another may be chosen before the photo is saved.
                        val look = darkroom.newPhotoLook ?: return@clickable
                        connection.shoot(quadrant, Recipe(look),
                            onAccepted = darkroom::dismissCaptureProblems, // They were on this screen until now.
                            onSaved = { darkroom.registerCapture(it.file, look, it.noted) },
                            onProblem = darkroom::reportCaptureProblem)
                    }
                    .semantics { contentDescription = "Capture RAW photo" }
                    .padding(6.dp).background(if (ready) Color.White else Color.DarkGray, CircleShape))
            }
        })
        if (info) SensorDialog(profile) { info = false }
        if (choosingLook && newLook != null) {
            val close = { choosingLook = false }
            LookList(newLook, close, "New photos start as", NEW_PHOTOS_HINT) {
                close()
                darkroom.chooseNewPhotoLook(it)
            }
        }
    }
}

/** Says what new photos start with, once that is known, and leads to the other looks. */
@Composable
private fun NewPhotosButton(look: Look?, enabled: Boolean, open: () -> Unit) = TextButton(
    open,
    Modifier.heightIn(min = 48.dp).semantics { onClick("Choose another look", action = null) },
    enabled && look != null,
) { Text("New photos: ${look?.label ?: "…"}") }

/**
 * The picture above its controls, or beside them where there is little height to share. If that isn't
 * enough, as with large text, the controls scroll instead of squeezing out the picture or the shutter.
 */
@Composable
private fun CameraLayout(
    header: @Composable () -> Unit,
    viewfinder: @Composable (Modifier) -> Unit,
    controls: @Composable ColumnScope.() -> Unit,
    shutter: @Composable () -> Unit,
) = Column(Modifier.fillMaxSize().safeDrawingPadding()) {
    val panel: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, content = controls)
        shutter()
    }
    header()
    if (LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE) {
        Row(Modifier.weight(1f)) {
            viewfinder(Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.width(280.dp).fillMaxHeight(), Arrangement.Center, Alignment.CenterHorizontally, panel)
        }
    } else {
        viewfinder(Modifier.weight(1f).fillMaxWidth())
        val tallest = LocalConfiguration.current.screenHeightDp.dp * .5f
        Column(Modifier.fillMaxWidth().heightIn(max = tallest).padding(top = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally, content = panel)
    }
}

/** Why there is no picture. The darkroom is always there, but [reopen] only once that can work. */
@Composable
private fun CameraNotice(title: String, detail: String, reopen: (() -> Unit)?, darkroom: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = 20.sp,
            textAlign = TextAlign.Center)
        Text(detail, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center)
        if (reopen != null) Button(reopen, Modifier.padding(top = 16.dp)) { Text("Reopen camera") }
        OutlinedButton(darkroom, Modifier.padding(top = 8.dp)) { Text("Open darkroom") }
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
