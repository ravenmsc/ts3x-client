package com.morsen.ts3xclient

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class AvailableRelease(val tag: String, val isPreview: Boolean = false) {
    val url: String? get() = if (isPreview) null else "https://github.com/ravenmsc/ts3x-client/releases/tag/$tag"

    companion object {
        fun preview(installedVersion: String = BuildConfig.VERSION_NAME): AvailableRelease {
            val parts = installedVersion.removeSuffix("-beta").split(".").mapNotNull { it.toIntOrNull() }
            val nextTag = if (parts.size == 3) "v"+parts[0]+"."+parts[1]+"."+(parts[2]+1) else "v0.0.1"
            return AvailableRelease(nextTag, isPreview = true)
        }
    }
}

internal object ReleaseUpdates {
    private val stableTag = Regex("""^v?(\d{1,6})\.(\d{1,6})\.(\d{1,6})$""", RegexOption.IGNORE_CASE)
    private val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false).build()

    internal fun newerStableTag(candidate: String, installed: String): Boolean {
        fun parts(s: String) = stableTag.matchEntire(s)?.groupValues?.drop(1)?.map { it.toInt() }
        val next = parts(candidate) ?: return false
        val current = parts(installed.removeSuffix("-beta")) ?: return false
        for (i in 0..2) {
            if (next[i] != current[i]) return next[i] > current[i]
        }
        return false
    }

    suspend fun check(context: Context): AvailableRelease? = withContext(Dispatchers.IO) {
        // Only the public release metadata is fetched. No identity, server data,
        // credentials or device identifiers are sent, and no APK is installed automatically.
        runCatching {
            val request = Request.Builder()
                .url("https://api.github.com/repos/ravenmsc/ts3x-client/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "TS3X-Client")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val json = JSONObject(body.string())
                val tag = json.optString("tag_name")
                if (json.optBoolean("draft") || json.optBoolean("prerelease") ||
                    !newerStableTag(tag, BuildConfig.VERSION_NAME)) return@use null
                val dismissed = context.getSharedPreferences("ts3x_release_updates", Context.MODE_PRIVATE)
                    .getString("dismissed_tag", null)
                if (tag == dismissed) null else AvailableRelease(tag)
            }
        }.getOrNull()
    }

    fun dismiss(context: Context, release: AvailableRelease) {
        if (release.isPreview) return
        context.getSharedPreferences("ts3x_release_updates", Context.MODE_PRIVATE)
            .edit().putString("dismissed_tag", release.tag).apply()
    }
}

@Composable
internal fun ReleaseUpdatePanel(release: AvailableRelease, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val previewMessage = stringResource(R.string.update_test_no_download)
    var drag by remember(release.tag, release.isPreview) { mutableFloatStateOf(0f) }
    val offset by animateFloatAsState(drag, label = "Update sheet slide")
    val threshold = with(LocalDensity.current) { 56.dp.toPx() }
    val close by rememberUpdatedState(onDismiss)
    Surface(
        modifier = Modifier.fillMaxWidth().graphicsLayer { translationY = offset }
            .pointerInput(release.tag, release.isPreview, threshold) {
                detectVerticalDragGestures(
                    onVerticalDrag = { change, delta ->
                        change.consume()
                        drag = (drag + delta).coerceAtLeast(0f)
                    },
                    onDragEnd = {
                        if (drag > threshold) close()
                        drag = 0f
                    },
                    onDragCancel = { drag = 0f }
                )
            },
        color = Color(0xFF163A2B),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        tonalElevation = 4.dp,
        shadowElevation = 12.dp
    ) {
        Column(
            Modifier.navigationBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).width(42.dp).height(4.dp)
                .background(Color(0xFFADC8BC), RoundedCornerShape(8.dp)))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.SystemUpdate, null, tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(if (release.isPreview) R.string.update_test_title else R.string.update_available),
                        style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.update_version, release.tag), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.update_later))
                }
                Button(onClick = {
                    val url = release.url
                    if (url == null) {
                        Toast.makeText(context, previewMessage, Toast.LENGTH_SHORT).show()
                    } else {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }
                }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.update_open))
                }
            }
        }
    }
}
