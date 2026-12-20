package com.morsen.ts3xclient

import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun AudioProcessingCard(settings: AudioProcessingSettings, onChange: (AudioProcessingSettings) -> Unit) {
    val noise = remember { runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false) }
    val echo = remember { runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false) }
    val gain = remember { runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false) }
    Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.audio_processing), style = MaterialTheme.typography.titleMedium)
            AudioProcessingToggle(R.string.audio_noise, R.string.audio_noise_hint, settings.noiseSuppression, noise) {
                onChange(settings.copy(noiseSuppression = it))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .22f))
            AudioProcessingToggle(R.string.audio_echo, R.string.audio_echo_hint, settings.echoCancellation, echo) {
                onChange(settings.copy(echoCancellation = it))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .22f))
            AudioProcessingToggle(R.string.audio_gain, R.string.audio_gain_hint, settings.automaticGain, gain) {
                onChange(settings.copy(automaticGain = it))
            }
            Text(stringResource(R.string.audio_device_effects_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AudioProcessingToggle(@StringRes label: Int, @StringRes hint: Int, checked: Boolean,
                                  available: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(if (available) hint else R.string.audio_effect_unavailable),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = available && checked, enabled = available, onCheckedChange = onCheckedChange)
    }
}
