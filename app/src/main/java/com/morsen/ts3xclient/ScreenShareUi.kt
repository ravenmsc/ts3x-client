package com.morsen.ts3xclient

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.CameraFront
import androidx.compose.material.icons.filled.CameraRear
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.automirrored.filled.StopScreenShare
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.morsen.ts3xclient.protocol.ScreenShareOptions
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

@Composable
internal fun rememberScreenShareAction(controller: ScreenShareController, state: ScreenShareState): () -> Unit {
    val context = LocalContext.current
    var consentTicket by rememberSaveable { mutableStateOf<String?>(null) }
    var showSetup by rememberSaveable { mutableStateOf(false) }
    var source by rememberSaveable { mutableStateOf(ScreenShareOptions.Source.SCREEN) }
    var facing by rememberSaveable { mutableStateOf(ScreenShareOptions.CameraFacing.FRONT) }
    var target by rememberSaveable { mutableStateOf(ScreenShareOptions.ScreenTarget.FULL_SCREEN) }
    var cameraQuality by rememberSaveable { mutableIntStateOf(720) }
    var screenQuality by rememberSaveable { mutableIntStateOf(720) }
    // Audio is always opt-in for each new broadcast, and independent for each source.
    var microphone by rememberSaveable { mutableStateOf(false) }
    var systemAudio by rememberSaveable { mutableStateOf(false) }
    val playbackAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    val appCaptureAvailable = Build.VERSION.SDK_INT >= 34
    val cameraFacings = remember(context) {
        runCatching {
            val manager = context.getSystemService(CameraManager::class.java)
            manager.cameraIdList.mapNotNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)
            }.toSet()
        }.getOrDefault(emptySet())
    }
    val frontAvailable = CameraCharacteristics.LENS_FACING_FRONT in cameraFacings
    val rearAvailable = CameraCharacteristics.LENS_FACING_BACK in cameraFacings
    val cameraAvailable = frontAvailable || rearAvailable

    fun startService(ticket: String, data: Intent? = null) {
        consentTicket = null
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, ScreenShareService::class.java)
                .putExtra(ScreenShareService.TICKET, ticket).apply {
                    if (data != null) putExtra(ScreenShareService.DATA, data)
                })
        }.onFailure { controller.captureFailed(ticket, it) }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val ticket = consentTicket
        consentTicket = null
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && ticket != null) {
            startService(ticket, data)
        } else controller.cancelCapture(ticket)
    }

    fun continueCapture() {
        val ticket = consentTicket ?: return
        val options = controller.captureOptions(ticket)
        if (options == null) {
            consentTicket = null
            controller.cancelCapture(ticket)
            return
        }
        if (options.source == ScreenShareOptions.Source.CAMERA) {
            startService(ticket)
        } else runCatching {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val intent = if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(
                    if (options.screenTarget == ScreenShareOptions.ScreenTarget.FULL_SCREEN)
                        MediaProjectionConfig.createConfigForDefaultDisplay()
                    else MediaProjectionConfig.createConfigForUserChoice()
                )
            } else manager.createScreenCaptureIntent()
            launcher.launch(intent)
        }.onFailure { consentTicket = null; controller.captureFailed(ticket, it) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (consentTicket != null) {
            if (grants.isNotEmpty() && grants.values.all { it }) continueCapture()
            else {
                controller.cancelCapture(consentTicket)
                consentTicket = null
                Toast.makeText(context, R.string.stream_permissions, Toast.LENGTH_LONG).show()
            }
        }
    }

    LaunchedEffect(state.supported, state.publishing, state.starting) {
        if (!state.supported || state.publishing || state.starting) showSetup = false
    }
    if (showSetup && state.supported && !state.publishing && !state.starting) {
        AlertDialog(
            onDismissRequest = { showSetup = false },
            title = { Text(stringResource(R.string.screen_share_setup)) },
            text = {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    StreamToggle(
                        listOf(
                            StreamChoice(ScreenShareOptions.Source.CAMERA, stringResource(R.string.stream_camera), Icons.Filled.Videocam, enabled = cameraAvailable),
                            StreamChoice(ScreenShareOptions.Source.SCREEN, stringResource(R.string.stream_screen), Icons.AutoMirrored.Filled.ScreenShare)
                        ), source, { source = it }
                    )
                    AnimatedContent(targetState = source, label = "stream source",
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(100)) }) { mode ->
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            if (mode == ScreenShareOptions.Source.CAMERA) {
                                StreamToggle(
                                    listOf(
                                        StreamChoice(ScreenShareOptions.CameraFacing.FRONT, stringResource(R.string.stream_front_camera),
                                            Icons.Filled.CameraFront, enabled = frontAvailable),
                                        StreamChoice(ScreenShareOptions.CameraFacing.BACK, stringResource(R.string.stream_rear_camera),
                                            Icons.Filled.CameraRear, enabled = rearAvailable)
                                    ), facing, { facing = it }, stringResource(R.string.stream_camera)
                                )
                                StreamToggle(listOf(480, 720, 1080).map { StreamChoice(it, "${it}p") },
                                    cameraQuality, { cameraQuality = it }, stringResource(R.string.stream_quality))
                                StreamAudioSwitch(stringResource(R.string.stream_microphone),
                                    stringResource(R.string.stream_microphone_hint), microphone, true) { microphone = it }
                            } else {
                                StreamToggle(listOf(
                                    StreamChoice(ScreenShareOptions.ScreenTarget.APPLICATION, stringResource(R.string.stream_application),
                                        enabled = appCaptureAvailable),
                                    StreamChoice(ScreenShareOptions.ScreenTarget.FULL_SCREEN, stringResource(R.string.stream_full_screen))
                                ), target, { target = it }, stringResource(R.string.stream_capture_area))
                                if (!appCaptureAvailable || target == ScreenShareOptions.ScreenTarget.APPLICATION) {
                                    Text(stringResource(if (appCaptureAvailable) R.string.stream_app_picker_hint
                                        else R.string.stream_app_unavailable),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                StreamToggle(listOf(480 to 128, 720 to 256, 1080 to 320).map { (quality, bitrate) ->
                                    StreamChoice(quality, "${quality}p", subtitle = stringResource(R.string.stream_preset_audio_rate, bitrate))
                                }, screenQuality, { screenQuality = it }, stringResource(R.string.stream_quality))
                                StreamAudioSwitch(stringResource(R.string.screen_share_system_audio),
                                    stringResource(if (playbackAvailable) R.string.screen_share_audio_hint
                                        else R.string.screen_share_audio_unavailable),
                                    systemAudio && playbackAvailable, playbackAvailable) { systemAudio = it }
                            }
                        }
                    }
                    Text(stringResource(R.string.screen_share_quality_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(enabled = source == ScreenShareOptions.Source.SCREEN ||
                    (if (facing == ScreenShareOptions.CameraFacing.FRONT) frontAvailable else rearAvailable), onClick = {
                    val camera = source == ScreenShareOptions.Source.CAMERA
                    val options = ScreenShareOptions.preset(source, target, facing,
                        if (camera) cameraQuality else screenQuality,
                        if (camera) microphone else systemAudio && playbackAvailable)
                    val ticket = controller.prepareCapture(options)
                    if (ticket != null) {
                        showSetup = false
                        consentTicket = ticket
                        runCatching {
                            val permissions = buildList {
                                if (camera) add(Manifest.permission.CAMERA)
                                if (options.captureAudio) add(Manifest.permission.RECORD_AUDIO)
                            }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
                            if (permissions.isNotEmpty()) permissionLauncher.launch(permissions.toTypedArray())
                            else continueCapture()
                        }.onFailure { consentTicket = null; controller.captureFailed(ticket, it) }
                    }
                }) { Text(stringResource(R.string.screen_share_start)) }
            },
            dismissButton = { TextButton(onClick = { showSetup = false }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }
    return {
        if (state.publishing || state.starting) controller.stopPublishing()
        else if (!state.supported) Toast.makeText(context, R.string.screen_share_unsupported, Toast.LENGTH_LONG).show()
        else if (consentTicket == null) {
            microphone = false
            systemAudio = false
            if (!cameraAvailable) source = ScreenShareOptions.Source.SCREEN
            if (facing == ScreenShareOptions.CameraFacing.FRONT && !frontAvailable && rearAvailable)
                facing = ScreenShareOptions.CameraFacing.BACK
            if (facing == ScreenShareOptions.CameraFacing.BACK && !rearAvailable && frontAvailable)
                facing = ScreenShareOptions.CameraFacing.FRONT
            if (!appCaptureAvailable) target = ScreenShareOptions.ScreenTarget.FULL_SCREEN
            showSetup = true
        }
    }
}

private data class StreamChoice<T>(
    val value: T, val label: String, val icon: ImageVector? = null,
    val subtitle: String? = null, val enabled: Boolean = true
)

/** A single-selection pill: equal touch targets and a distinct animated active segment. */
@Composable
private fun <T> StreamToggle(choices: List<StreamChoice<T>>, selected: T, onSelect: (T) -> Unit, label: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (label != null) Text(label, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth().clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(4.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            choices.forEach { choice ->
                val active = choice.value == selected && choice.enabled
                val fill by animateColorAsState(if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                    tween(180), label = "segment background")
                val foreground by animateColorAsState(
                    if (active) MaterialTheme.colorScheme.onPrimary else if (choice.enabled)
                        MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f),
                    tween(180), label = "segment text")
                Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(CircleShape).background(fill)
                    .selectable(selected = active, enabled = choice.enabled, role = Role.RadioButton,
                        onClick = { onSelect(choice.value) }).padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    choice.icon?.let { Icon(it, null, Modifier.size(21.dp), tint = foreground) }
                    Text(choice.label, color = foreground, style = MaterialTheme.typography.labelLarge,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    choice.subtitle?.let {
                        Text(it, color = foreground, style = MaterialTheme.typography.labelSmall,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamAudioSwitch(label: String, hint: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
internal fun ScreenShareDockButton(active: Boolean, supported: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(36.dp)) {
        Icon(if (active) Icons.AutoMirrored.Filled.StopScreenShare else Icons.AutoMirrored.Filled.ScreenShare,
            stringResource(if (active) R.string.screen_share_stop else R.string.screen_share),
            tint = if (active) Color(0xFFEA7B84) else if (supported) Color(0xFFBBC0C9) else Color(0xFF686B72))
    }
}

private val LiveRed = Color(0xFFE05260)

private fun viewerCountLabel(count: Int): String = if (count >= 0) count.toString() else "–"

@Composable
private fun viewerCountDescription(count: Int): String =
    if (count >= 0) stringResource(R.string.screen_share_viewers, count)
    else stringResource(R.string.screen_share_viewers_unknown)

@Composable
internal fun StreamMemberButton(viewers: Int, onWatch: () -> Unit) {
    val description = stringResource(R.string.screen_share_watch) + ". " + viewerCountDescription(viewers)
    // IconButton clips its contents to the circular state layer. Reserve space for
    // the badge instead and keep its full bounds inside this clickable rectangle.
    Box(
        Modifier.sizeIn(minWidth = 32.dp, minHeight = 32.dp)
            .clickable(role = Role.Button, onClick = onWatch)
            .semantics { contentDescription = description }
    ) {
        Icon(Icons.AutoMirrored.Filled.ScreenShare, contentDescription = null,
            modifier = if (viewers > 0) Modifier.align(Alignment.BottomStart).padding(4.dp).size(19.dp)
                else Modifier.align(Alignment.Center).size(19.dp),
            tint = Color(0xFF84D6AC))
        CountBubble(viewers, Modifier.align(Alignment.TopEnd).padding(start = 14.dp, bottom = 12.dp))
    }
}

@Composable
internal fun CountBubble(
    count: Int,
    modifier: Modifier = Modifier,
    description: String? = null,
    animated: Boolean = true
) {
    if (count <= 0) return
    val label = if (count > 99) "99+" else count.toString()
    val pulse = if (animated) {
        val transition = rememberInfiniteTransition(label = "Count badge")
        transition.animateFloat(initialValue = .8f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "Badge pulse")
    } else remember { mutableFloatStateOf(1f) }
    Box(
        modifier.defaultMinSize(minWidth = 17.dp, minHeight = 17.dp)
            .drawBehind {
                drawRoundRect(LiveRed.copy(alpha = pulse.value),
                    cornerRadius = CornerRadius(size.height / 2f))
            }
            .padding(horizontal = 4.dp, vertical = 1.dp)
            .clearAndSetSemantics { if (description != null) contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color.White, fontSize = 10.sp,
            style = MaterialTheme.typography.labelSmall.copy(
                lineHeight = TextUnit.Unspecified, platformStyle = PlatformTextStyle(includeFontPadding = true)),
            fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun LiveViewerIndicator(viewers: Int, modifier: Modifier = Modifier) {
    val description = viewerCountDescription(viewers)
    val transition = rememberInfiniteTransition(label = "Live stream")
    val pulse = transition.animateFloat(initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1050), RepeatMode.Restart), label = "Live ring")
    Row(
        modifier.background(Color(0xFF22252C).copy(alpha = .88f), RoundedCornerShape(5.dp))
            .semantics { contentDescription = description }
            .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Canvas(Modifier.size(13.dp)) {
            // Draw-only animation: no remeasure of the video, text or channel rows.
            val progress = pulse.value
            val dot = 3.3.dp.toPx()
            drawCircle(LiveRed, radius = dot)
            drawCircle(LiveRed.copy(alpha = .85f * (1f - progress)),
                radius = dot + (1f + progress * 1.7f).dp.toPx(), style = Stroke(0.9.dp.toPx()))
        }
        Text(viewerCountLabel(viewers), color = Color(0xFFD2D5DB), fontSize = 12.sp,
            style = MaterialTheme.typography.labelMedium.copy(
                lineHeight = TextUnit.Unspecified, platformStyle = PlatformTextStyle(includeFontPadding = true)),
            maxLines = 1, softWrap = false, modifier = Modifier.clearAndSetSemantics { })
    }
}

@Composable
internal fun ScreenShareError(controller: ScreenShareController, state: ScreenShareState) {
    state.error?.let { error ->
        AlertDialog(onDismissRequest = controller::dismissError,
            title = { Text(stringResource(R.string.screen_share_error)) }, text = { Text(error) },
            confirmButton = { TextButton(onClick = controller::dismissError) { Text(stringResource(android.R.string.ok)) } })
    }
}

private tailrec fun Context.findScreenShareActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext === this) null else baseContext.findScreenShareActivity()
    else -> null
}

@Composable
internal fun ScreenShareViewer(controller: ScreenShareController, state: ScreenShareState, controls: @Composable () -> Unit) {
    val stream = state.watching ?: return
    var visible by rememberSaveable(stream.id) { mutableStateOf(true) }
    val onTap by rememberUpdatedState(newValue = { visible = !visible })
    val view = LocalView.current
    val window = LocalContext.current.findScreenShareActivity()?.window
    BackHandler(onBack = controller::leave)

    // Use the activity's content instead of a second, inset-sensitive Dialog window.
    // Keep the original system UI settings when the viewer is closed.
    DisposableEffect(window, view) {
        val insets = window?.let { WindowCompat.getInsetsController(it, view) }
        val previousBehavior = insets?.systemBarsBehavior
        val previousInsets = ViewCompat.getRootWindowInsets(view)
        val statusWasVisible = previousInsets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
        val navigationWasVisible = previousInsets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true
        val wasKeepingScreenOn = (window?.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            if (!wasKeepingScreenOn) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            previousBehavior?.let { insets?.systemBarsBehavior = it }
            if (statusWasVisible) insets?.show(WindowInsetsCompat.Type.statusBars())
            else insets?.hide(WindowInsetsCompat.Type.statusBars())
            if (navigationWasVisible) insets?.show(WindowInsetsCompat.Type.navigationBars())
            else insets?.hide(WindowInsetsCompat.Type.navigationBars())
        }
    }
    LaunchedEffect(window, view) {
        window?.let { WindowCompat.getInsetsController(it, view) }?.apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            // Keep fullscreen geometry independent of the controls. System bars
            // can still be revealed with the standard Android edge swipe.
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // This layer is always measured against the same fullscreen viewport.
        // Only the overlays consume system insets and change their own sizes.
        Box(Modifier.matchParentSize()) {
            key(stream.id) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        // The viewport fills its slot, but the actual renderer receives AT_MOST
                        // specs on both axes. EXACTLY on both axes overrides WebRTC's SCALE_ASPECT_FIT.
                        FrameLayout(context).apply {
                            setOnClickListener { onTap() }
                            val renderer = SurfaceViewRenderer(context).apply {
                                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                                setEnableHardwareScaler(false)
                                setOnClickListener { onTap() }
                            }
                            addView(renderer, FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                Gravity.CENTER
                            ))
                            controller.attachRenderer(renderer)
                        }
                    },
                    onRelease = { viewport ->
                        (viewport.getChildAt(0) as? SurfaceViewRenderer)?.let(controller::detachRenderer)
                    }
                )
            }
            if (!state.receiving) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color(0xFF84D6AC))
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.screen_share_connecting), color = Color.White)
                }
            }
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = expandVertically(expandFrom = Alignment.Top),
            exit = shrinkVertically(shrinkTowards = Alignment.Top)
        ) {
            Row(
                Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .55f))
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stream.name, color = Color.White, modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = controller::leave) {
                    Icon(Icons.Filled.Close, stringResource(R.string.screen_share_close), tint = Color.White)
                }
            }
        }
        // Measure the indicator and dock in one bottom-aligned overlay: the
        // counter stays outside the dock and follows its animated height.
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
            horizontalAlignment = Alignment.End
        ) {
            LiveViewerIndicator(stream.viewers, Modifier.padding(end = 12.dp, bottom = 10.dp))
            AnimatedVisibility(
                visible = visible,
                enter = expandVertically(expandFrom = Alignment.Bottom),
                exit = shrinkVertically(shrinkTowards = Alignment.Bottom)
            ) { controls() }
        }
    }
}
