package com.morsen.ts3xclient

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun inviteQrMatrix(link: String) = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 1024, 1024,
    mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4))

internal fun encodeInviteQr(link: String): Bitmap {
    val matrix = inviteQrMatrix(link)
    val pixels = IntArray(matrix.width * matrix.height)
    for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
        pixels[y * matrix.width + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

@Composable
internal fun InviteQrDialog(
    profile: SavedServerProfile,
    linkFor: (SavedServerProfile) -> String,
    onShareLink: (SavedServerProfile) -> Unit,
    onDismiss: () -> Unit
) {
    // A saved password is a reusable credential: sharing it is an explicit opt-in.
    var includePassword by remember(profile.id) { mutableStateOf(false) }
    val sharedProfile = remember(profile, includePassword) {
        if (includePassword) profile else profile.copy(password = "")
    }
    val link = remember(sharedProfile) { linkFor(sharedProfile) }
    var bitmap by remember(link) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(link) { mutableStateOf(false) }
    LaunchedEffect(link) {
        val result = withContext(Dispatchers.Default) { runCatching { encodeInviteQr(link) } }
        bitmap = result.getOrNull()
        failed = result.isFailure
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.invite_qr_title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(profile.displayName, style = MaterialTheme.typography.titleMedium)
                Text("${profile.host}:${profile.port}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f)
                    .background(Color.White, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    val qr = bitmap
                    when {
                        qr != null -> Image(qr.asImageBitmap(), stringResource(R.string.invite_qr_title),
                            Modifier.fillMaxSize().padding(8.dp), contentScale = ContentScale.Fit)
                        failed -> Text(stringResource(R.string.invite_qr_failed), color = Color.DarkGray,
                            modifier = Modifier.padding(16.dp))
                        else -> CircularProgressIndicator(color = Color(0xFF187649))
                    }
                }
                if (profile.password.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.invite_include_password))
                            Text(stringResource(R.string.invite_password_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = includePassword, onCheckedChange = { includePassword = it })
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onShareLink(sharedProfile) }) { Text(stringResource(R.string.invite_share_link)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_009)) } }
    )
}
