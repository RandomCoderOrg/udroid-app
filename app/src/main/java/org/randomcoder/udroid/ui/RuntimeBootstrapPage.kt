package org.randomcoder.udroid.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.randomcoder.udroid.runtime.RuntimeBootstrapPhase
import org.randomcoder.udroid.runtime.RuntimeBootstrapState

@Composable
internal fun RuntimeBootstrapPage(
    state: RuntimeBootstrapState,
    onRetry: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 40.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            UdroidBrand(modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(28.dp))
            Text(
                when (state.phase) {
                    RuntimeBootstrapPhase.READY -> "Linux runtime ready"
                    RuntimeBootstrapPhase.FAILED -> "Could not prepare Linux runtime"
                    RuntimeBootstrapPhase.UNAVAILABLE -> "Linux runtime unavailable"
                    else -> "Preparing Linux runtime"
                },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = UdroidInk,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                state.error ?: state.message,
                color = UdroidMuted,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(22.dp))
            if (
                state.phase == RuntimeBootstrapPhase.DOWNLOADING ||
                    state.phase == RuntimeBootstrapPhase.VERIFYING ||
                    state.phase == RuntimeBootstrapPhase.EXTRACTING ||
                    state.phase == RuntimeBootstrapPhase.IDLE
            ) {
                val total = state.totalBytes
                val progress =
                    if (state.phase == RuntimeBootstrapPhase.IDLE) {
                        0f
                    } else if (total > 0L) {
                        (state.completedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                if (total > 0L) {
                    Text(
                        buildString {
                            append(formatBytes(state.completedBytes))
                            append(" / ")
                            append(formatBytes(total))
                            append(" · ")
                            append(state.percentage)
                            append('%')
                        },
                        color = UdroidMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (state.phase == RuntimeBootstrapPhase.FAILED) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = onRetry) {
                    Text("Retry")
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    val mib = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mib >= 1.0) "%.1f MiB".format(mib) else "$bytes B"
}
