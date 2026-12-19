package com.morsen.ts3xclient

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.media.projection.MediaProjectionManager
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.automirrored.filled.StopScreenShare
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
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
    var edge by rememberSaveable { mutableIntStateOf(ScreenShareOptions.DEFAULT.maxLongEdge) }
    var fps by rememberSaveable { mutableIntStateOf(ScreenShareOptions.DEFAULT.framesPerSecond) }
    var videoRate by rememberSaveable { mutableIntStateOf(ScreenShareOptions.DEFAULT.videoBitrateBps) }
    var audioRate by rememberSaveable { mutableIntStateOf(ScreenShareOptions.DEFAULT.audioBitrateBps) }
    // Capturing audio is opt-in for every broadcast.
    var captureAudio by rememberSaveable { mutableStateOf(false) }
    val audioAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val ticket = consentTicket
        consentTicket = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null && ticket != null) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, ScreenShareService::class.java)
                    .putExtra(ScreenShareService.TICKET, ticket).putExtra(ScreenShareService.DATA, result.data))
            }.onFailure { controller.captureFailed(ticket, it) }
        } else controller.cancelCapture(ticket)
    }
    fun launchProjection() {
        val ticket = consentTicket ?: return
        runCatching {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            launcher.launch(manager.createScreenCaptureIntent())
        }.onFailure { consentTicket = null; controller.captureFailed(ticket, it) }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (consentTicket != null) {
            if (granted) launchProjection()
            else {
                controller.cancelCapture(consentTicket)
                consentTicket = null
                Toast.makeText(context, R.string.screen_share_audio_permission, Toast.LENGTH_LONG).show()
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
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StreamOption(stringResource(R.string.screen_share_resolution), edge,
                        listOf(854, 1280, 1920, 2560),
                        { stringResource(R.string.screen_share_long_edge, it) }) { edge = it }
                    StreamOption(stringResource(R.string.screen_share_frame_rate), fps,
                        listOf(15, 20, 30, 60), { stringResource(R.string.screen_share_fps, it) }) { fps = it }
                    StreamOption(stringResource(R.string.screen_share_video_bitrate), videoRate,
                        listOf(500_000, 1_000_000, 1_500_000, 2_500_000, 4_000_000, 6_000_000, 8_000_000),
                        { stringResource(R.string.screen_share_kbps, it / 1000) }) { videoRate = it }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(stringResource(R.string.screen_share_system_audio),
                                style = MaterialTheme.typography.bodyMedium)
                            Text(stringResource(if (audioAvailable) R.string.screen_share_audio_hint
                                else R.string.screen_share_audio_unavailable),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = captureAudio && audioAvailable, onCheckedChange = { captureAudio = it },
                            enabled = audioAvailable)
                    }
                    if (captureAudio && audioAvailable) {
                        StreamOption(stringResource(R.string.screen_share_audio_bitrate), audioRate,
                            listOf(32_000, 64_000, 96_000, 128_000, 192_000),
                            { stringResource(R.string.screen_share_kbps, it / 1000) }) { audioRate = it }
                    }
                    Text(stringResource(R.string.screen_share_quality_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val options = ScreenShareOptions(edge, fps, videoRate, captureAudio && audioAvailable, audioRate)
                    val ticket = controller.prepareCapture(options)
                    if (ticket != null) {
                        showSetup = false
                        consentTicket = ticket
                        runCatching {
                            if (options.captureAudio && ContextCompat.checkSelfPermission(context,
                                    Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else launchProjection()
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
            captureAudio = false
            showSetup = true
        }
    }
}

@Composable
private fun StreamOption(label: String, selected: Int, options: List<Int>,
                         format: @Composable (Int) -> String, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                Text(format(selected), modifier = Modifier.weight(1f))
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(text = {
                        Text(format(option), fontWeight = if (option == selected) FontWeight.Bold else FontWeight.Normal)
                    }, onClick = { onSelect(option); expanded = false })
                }
            }
        }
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
        if (viewers > 0) {
            val label = if (viewers > 99) "99+" else viewers.toString()
            val transition = rememberInfiniteTransition(label = "Stream badge")
            val pulse = transition.animateFloat(initialValue = .8f, targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "Badge pulse")
            Box(
                Modifier.align(Alignment.TopEnd)
                    .padding(start = 14.dp, bottom = 12.dp)
                    .defaultMinSize(minWidth = 17.dp, minHeight = 17.dp)
                    .drawBehind {
                        drawRoundRect(LiveRed.copy(alpha = pulse.value),
                            cornerRadius = CornerRadius(size.height / 2f))
                    }
                    .padding(horizontal = 4.dp, vertical = 1.dp)
                    .clearAndSetSemantics { },
                contentAlignment = Alignment.Center
            ) {
                Text(label, color = Color.White, fontSize = 10.sp,
                    style = MaterialTheme.typography.labelSmall.copy(
                        lineHeight = TextUnit.Unspecified, platformStyle = PlatformTextStyle(includeFontPadding = true)),
                    fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            }
        }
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
