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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic
import kotlinx.coroutines.*
import java.io.File

private val colors = darkColorScheme(
    primary = TactilePalette.orangeGlow, onPrimary = TactilePalette.bodyBg,
    background = TactilePalette.bodyBg, onBackground = TactilePalette.paper,
    surface = TactilePalette.bodyBg, onSurface = TactilePalette.paper, onSurfaceVariant = Color(0xFFB5B2AE),
    surfaceContainerHigh = Color(0xFF1F2123),
    outline = Color(0xFF8A8783), outlineVariant = Color(0xFF626468),
)

private const val IN_DARKROOM = "inDarkroom"
private const val IMPORT_HINT = "You can still import a DNG from this phone. The darkroom doesn't need the camera."

/** How long the finder stays dark for a photo, and how long the darkroom key says that it was saved. */
private const val BLACKOUT_MILLIS = 110L
private const val SAVED_MILLIS = 2_200L

/** What a tap on the preview does, or null if this camera ignores taps. */
private val CameraProfile.tapAction: String?
    get() = tap?.let {
        when {
            it.focus && it.expose -> "focus and meter"
            it.focus -> "focus"
            else -> "meter"
        }
    }

/** What AF-L can hold on this camera, or null if that is nothing. */
private val CameraProfile.lockable: String?
    get() = listOfNotNull("focus".takeIf { autofocus }, "exposure".takeIf { locksExposure })
        .joinToString(" and ").ifEmpty { null }

class MainActivity : ComponentActivity() {
    private var resumed by mutableStateOf(false)
    private var allowed by mutableStateOf(false)

    /** How the phone is held, in degrees clockwise from upright. The screen doesn't have to follow. */
    private var quadrant by mutableIntStateOf(0)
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
        quadrant = screenQuadrant(window.decorView.display?.rotation)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = TactilePalette.bodyBg) {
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
        var sheet by rememberSaveable { mutableStateOf<KitSheet?>(null) }
        var grid by rememberSaveable { mutableStateOf(false) }
        /** The original of the last photo, for as long as the darkroom key says that it was saved. */
        var saved by remember { mutableStateOf<File?>(null) }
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
        var refusal by remember(active, attempt) { mutableStateOf<String?>(null) }
        var reading by remember(active, attempt) { mutableStateOf<ExposureReading?>(null) }
        var locked by remember(active, attempt) { mutableStateOf(false) }
        var ev by remember(active, attempt) { mutableIntStateOf(0) }
        val connection = remember(active, attempt) { CameraConnection() }
        val shooting = status == CameraStatus.Capturing || status == CameraStatus.Writing
        // Corrects what was set ahead of this without knowing of the hold. This isn't whether it is active, or
        // the queue would only hear of the camera after the activity has resumed.
        SideEffect { darkroom.setCameraOpen(wanted) }
        LaunchedEffect(saved) {
            if (saved == null) return@LaunchedEffect
            delay(SAVED_MILLIS)
            saved = null
        }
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
        val camera = profile
        val newLook = darkroom.newPhotoLook
        val kit = darkroom.cameraKit
        val ready = active && camera?.raw != null && newLook != null && status == CameraStatus.Streaming && phone.canUseCamera
        val openDarkroom = {
            sheet = null
            inDarkroom = true
        }
        var peeking by remember { mutableStateOf(false) }
        var shut by remember { mutableStateOf(false) }
        LaunchedEffect(shut) {
            if (!shut) return@LaunchedEffect
            delay(BLACKOUT_MILLIS)
            shut = false
        }
        LaunchedEffect(ev, connection, status) {
            if (ready) connection.exposure(ev)
        }
        BackHandler(enabled = sheet != null) { sheet = null }

        val wide = LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE
        // The photo turns with the phone, even while the screen doesn't.
        val landscape = camera?.let { captureRotation(it.orientation, quadrant) % 180 == 0 } ?: wide
        val turned = (quadrant - screenQuadrant(LocalView.current.display?.rotation)) % 180 != 0
        val sensorAspect = camera?.sensorAspect ?: CameraKit.SENSOR_ASPECT
        val framing = Framing.of(kit, landscape, turned, sensorAspect)
        val optics = opticMix(if (peeking) Optic.Standard else kit.optic)

        val nextNumber by darkroom.nextFrameNumber.collectAsState()
        val steps = camera?.exposureRange?.takeIf { camera.exposureStep > 0 && it.first < it.last } ?: 0..0
        val stops = camera?.exposureStep ?: 0f
        val view = LocalView.current
        val controls = CameraControls(
            counter = { FrameCounter(counterReading(nextNumber ?: 1L), it) },
            shutter = {
                ShutterButton(ready, it) {
                    // Another may be chosen before the photo is saved.
                    val look = darkroom.newPhotoLook ?: return@ShutterButton
                    val recipe = Recipe.starting(look, darkroom.cameraKit)
                    shut = true
                    connection.shoot(quadrant, recipe,
                        onAccepted = darkroom::dismissCaptureProblems, // They were on this screen until now.
                        onSaved = { photo ->
                            darkroom.registerCapture(photo.file, recipe, photo.noted)
                            runOnUiThread { saved = photo.file }
                        },
                        onProblem = darkroom::reportCaptureProblem)
                }
            },
            readout = { ExposureReadout(ev * stops, enabled = ready && steps != 0..0, it) { ev = 0 } },
            wheel = {
                ExposureWheel(ev, steps, stops, enabled = ready && steps != 0..0, it) { step ->
                    if (step == ev) return@ExposureWheel
                    ev = step
                    view.tick()
                }
            },
            lock = {
                LockKey(locked, camera?.lockable, enabled = ready, it) { on ->
                    locked = on
                    connection.setLocked(on)
                }
            },
            grid = { GridKey(grid, it) { on -> grid = on } },
            darkroom = {
                val number = frames?.find { frame -> frame.original == saved }?.number
                val note = darkroomNote(shooting, saved != null, number, frames?.size)
                SafelightKey(note, lit = saved != null && !shooting, enabled = !shooting, it, openDarkroom)
            },
        )

        Column(Modifier.fillMaxSize().background(TactilePalette.bodyBg).safeDrawingPadding()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // A screen reader mustn't find what the sheet covers.
                val behind = if (sheet == null) Modifier else Modifier.clearAndSetSemantics {}
                CameraBody(wide, controls, Modifier.fillMaxSize().then(behind)) { modifier ->
                    Column(modifier) {
                        Notices(buildList {
                            darkroom.newPhotoLookProblem?.let { add(it) }
                            captureProblems.forEach { add(Notice(it.text, failed = true)) }
                            refusal?.let { add(Notice(it, failed = true)) }
                            if (allowed && camera != null && camera.raw == null) {
                                add(Notice("No supported Bayer RAW size on this camera. $IMPORT_HINT", failed = false))
                            }
                        })
                        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().background(Color.Black), Alignment.Center) {
                            val failure = unreadable ?: (status as? CameraStatus.Error)?.message
                            when {
                                !allowed -> CameraPrompt(denied,
                                    { permission.launch(CAMERA) },
                                    { startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        "package:$packageName".toUri())) },
                                    openDarkroom)
                                hold == CameraHold.Cooling -> CameraNotice("Camera cooling down.",
                                    "You can reopen it once your phone has cooled. Your photos are still in the darkroom.",
                                    reopen = null, darkroom = openDarkroom)
                                hold == CameraHold.ReadyToReopen -> CameraNotice("Camera cooled down.",
                                    "You can take photos again.",
                                    reopen = { hold = hold.reopen() }, darkroom = openDarkroom)
                                failure != null -> CameraNotice(failure, IMPORT_HINT,
                                    reopen = { attempt++ }, darkroom = openDarkroom,
                                    report = { info = true }.takeIf { camera != null })
                                active && camera != null -> {
                                    key(camera, attempt) {
                                        LivePreview(camera, connection, darkroom.negatives, framing, optics,
                                            onStatus = {
                                                status = it
                                                if (it == CameraStatus.Capturing) refusal = null
                                            },
                                            onReading = { reading = it },
                                            onRefusal = { refusal = it })
                                    }
                                    val readout = FinderReadout(camera.lockable.takeIf { locked }, grid, peeking, kit.focalMm, kit.aspect, reading,
                                        "Opening camera…".takeIf { status == CameraStatus.Opening })
                                    FinderOverlay(framing, optics, readout, shut,
                                        chooseFocal = { darkroom.chooseCameraKit(kit.copy(focalMm = it)) },
                                        chooseAspect = { darkroom.chooseCameraKit(kit.copy(aspect = it)) },
                                        showReport = { info = true })
                                }
                            }
                        }
                    }
                }
                sheet?.let { KitSheets(it, kit, newLook, wide, landscape, sensorAspect, close = { sheet = null }) }
            }
            // It works without the camera too, as imports start with this film.
            EquipmentRail(kit.body, kit.aspect, kit.optic, newLook ?: factoryLook, sheet, printMode = false, landscape,
                sensorAspect,
                enabled = newLook != null,
                onSelectSheet = {
                    peeking = false
                    sheet = if (sheet == it) null else it
                },
                peeking, onPeekChange = { peeking = it })
        }
        if (info) SensorDialog(profile) { info = false }
    }

    /**
     * The open [sheet] of the camera. A choice only counts for photos from then on, and closes it, but
     * for that of an aspect.
     */
    @Composable
    private fun KitSheets(
        sheet: KitSheet,
        kit: CameraKit,
        look: Look?,
        wide: Boolean,
        landscape: Boolean,
        sensorAspect: Float,
        close: () -> Unit,
    ) {
        when (sheet) {
            KitSheet.Body -> BodyChooserSheet(kit.body, kit.aspect, "Grain scale and frame", landscape, sensorAspect,
                onChooseBody = {
                    darkroom.chooseCameraKit(kit.copy(body = it))
                    close()
                },
                onChooseAspect = { darkroom.chooseCameraKit(kit.copy(aspect = it)) },
                onClose = close)
            KitSheet.Lens -> LensChooserSheet(kit.optic, "How the glass draws light", landscape, {
                darkroom.chooseCameraKit(kit.copy(optic = it))
                close()
            }, close)
            KitSheet.Film -> if (look != null) FilmChooserSheet(look,
                if (wide) "Revealed in the darkroom. Imports start with it too." else "Revealed in the darkroom",
                requireReferenceConfirm = true, landscape, {
                    darkroom.chooseNewPhotoLook(it)
                    close()
                }, close)
        }
    }
}

/** What [quadrant][stableQuadrant] the screen is turned for, by the rotation of its display. */
private fun screenQuadrant(rotation: Int?) = (360 - (rotation ?: 0) * 90) % 360

/** What the [camera] sees, for as long as this is on screen. The callbacks come on the UI thread. */
@Composable
private fun LivePreview(
    camera: CameraProfile,
    connection: CameraConnection,
    negatives: Negatives,
    framing: Framing,
    optics: OpticMix,
    onStatus: (CameraStatus) -> Unit,
    onReading: (ExposureReading) -> Unit,
    onRefusal: (String) -> Unit,
) = AndroidView(factory = { context ->
    Viewfinder(context, camera, { texture ->
        connection.attach(context, camera, texture, negatives, onStatus, onReading, onRefusal)
    }, connection::detach, connection::meter).apply {
        // Some cameras can do only one of the two at a point.
        camera.tapAction?.let { contentDescription = "Viewfinder. Activate to $it at the centre." }
    }
}, Modifier.fillMaxSize(), update = { it.show(framing, optics) })

/** What went wrong, above the finder instead of over it. With large text it scrolls, so that the finder keeps its place. */
@Composable
private fun Notices(notices: List<Notice>) {
    if (notices.isEmpty()) return
    val tallest = LocalConfiguration.current.screenHeightDp.dp * .2f
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF1A1413)).heightIn(max = tallest)
            .verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        Arrangement.spacedBy(6.dp),
    ) { for (notice in notices) StatusText(notice.text, notice.failed, MaterialTheme.typography.bodySmall) }
}

/** Why there is no picture. The darkroom is always there, but [reopen] only once that can work. */
@Composable
private fun CameraNotice(
    title: String,
    detail: String,
    reopen: (() -> Unit)?,
    darkroom: () -> Unit,
    report: (() -> Unit)? = null,
) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontSize = 20.sp,
            textAlign = TextAlign.Center)
        Text(detail, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center)
        if (reopen != null) Button(reopen, Modifier.padding(top = 16.dp)) { Text("Reopen camera") }
        OutlinedButton(darkroom, Modifier.padding(top = 8.dp)) { Text("Open darkroom") }
        if (report != null) TextButton(report) { Text("Camera report") }
    }
}

@Composable
private fun CameraPrompt(denied: Boolean, request: () -> Unit, settings: () -> Unit, darkroom: () -> Unit) {
    Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState())) {
        Text("RAW CAMERA", color = TactilePalette.orangeGlow, fontFamily = FontFamily.Monospace)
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
