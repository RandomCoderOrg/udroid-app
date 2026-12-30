package org.randomcoder.udroid.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.randomcoder.udroid.R
import org.randomcoder.udroid.runtime.RuntimeBootstrapPhase
import org.randomcoder.udroid.runtime.RuntimeBootstrapState

private fun isRuntimeBusy(phase: RuntimeBootstrapPhase): Boolean =
    phase == RuntimeBootstrapPhase.IDLE ||
        phase == RuntimeBootstrapPhase.DOWNLOADING ||
        phase == RuntimeBootstrapPhase.VERIFYING ||
        phase == RuntimeBootstrapPhase.EXTRACTING

@Composable
internal fun RuntimeBootstrapPage(
    state: RuntimeBootstrapState,
    onRetry: () -> Unit,
) {
    val phase = state.phase
    val busy = isRuntimeBusy(phase)
    val total = state.totalBytes
    val fraction =
        if (total > 0L && phase != RuntimeBootstrapPhase.IDLE) {
            (state.completedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
    val animatedProgress by
        animateFloatAsState(
            targetValue = fraction,
            label = "runtime-bootstrap-progress",
        )
    val indeterminate = phase == RuntimeBootstrapPhase.IDLE ||
        phase == RuntimeBootstrapPhase.EXTRACTING

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .padding(horizontal = 28.dp),
        ) {
            Column(
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .widthIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    painter = painterResource(R.drawable.udroid_logo),
                    contentDescription = "uDroid",
                    modifier =
                        Modifier
                            .size(72.dp)
                            .clip(CircleShape),
                )
                Spacer(Modifier.height(24.dp))
                Text(
                    bootstrapTitle(phase),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = UdroidInk,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    bootstrapTagline(state),
                    style = MaterialTheme.typography.bodyMedium,
                    color = UdroidMuted,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
                if (busy) {
                    BootstrapProgress(
                        state = state,
                        animatedProgress = animatedProgress,
                        indeterminate = indeterminate,
                    )
                    Spacer(Modifier.height(18.dp))
                }
                RuntimeLogsBox(logs = state.logs)
                if (phase == RuntimeBootstrapPhase.FAILED) {
                    Spacer(Modifier.height(18.dp))
                    Button(
                        onClick = onRetry,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Try again")
                    }
                }
            }
        }
    }
}

@Composable
private fun BootstrapProgress(
    state: RuntimeBootstrapState,
    animatedProgress: Float,
    indeterminate: Boolean,
) {
    val progressModifier =
        Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(999.dp))
    if (indeterminate) {
        LinearProgressIndicator(
            modifier = progressModifier,
            color = UdroidForest,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
    } else {
        LinearProgressIndicator(
            progress = { animatedProgress },
            modifier = progressModifier,
            color = UdroidForest,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            when (state.phase) {
                RuntimeBootstrapPhase.IDLE -> "Checking components"
                RuntimeBootstrapPhase.DOWNLOADING -> "Downloading"
                RuntimeBootstrapPhase.VERIFYING -> "Verifying"
                RuntimeBootstrapPhase.EXTRACTING -> "Installing"
                else -> ""
            },
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = UdroidForest,
        )
        Text(
            when {
                state.phase == RuntimeBootstrapPhase.DOWNLOADING ||
                    state.phase == RuntimeBootstrapPhase.VERIFYING ->
                    "${state.percentage}%"
                state.totalBytes > 0L -> formatRuntimeBytes(state.totalBytes)
                else -> ""
            },
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = UdroidInk,
        )
    }
    if (
        state.totalBytes > 0L &&
        state.phase in
        setOf(
            RuntimeBootstrapPhase.DOWNLOADING,
            RuntimeBootstrapPhase.VERIFYING,
        )
    ) {
        Spacer(Modifier.height(4.dp))
        Text(
            "${formatRuntimeBytes(state.completedBytes)} of ${formatRuntimeBytes(state.totalBytes)}",
            style = MaterialTheme.typography.bodySmall,
            color = UdroidMuted,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun RuntimeLogsBox(logs: List<String>) {
    val lines = logs.ifEmpty { listOf("Waiting for runtime setup service…") }
    val scrollState = rememberScrollState()
    val darkTheme = isSystemInDarkTheme()
    val boxColor = if (darkTheme) Color(0xFF2B2F33) else Color(0xFF4A4F54)
    val borderColor = if (darkTheme) Color(0xFF3C4146) else Color(0xFF6B7076)
    LaunchedEffect(lines.size, scrollState.maxValue) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = boxColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 116.dp, max = 176.dp),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                lines.forEach { line ->
                    Text(
                        line,
                        style =
                            MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

private fun bootstrapTitle(phase: RuntimeBootstrapPhase): String =
    when (phase) {
        RuntimeBootstrapPhase.IDLE -> "Preparing Linux runtime"
        RuntimeBootstrapPhase.DOWNLOADING -> "Downloading Linux runtime"
        RuntimeBootstrapPhase.VERIFYING -> "Verifying runtime files"
        RuntimeBootstrapPhase.EXTRACTING -> "Installing runtime components"
        RuntimeBootstrapPhase.READY -> "Linux runtime ready"
        RuntimeBootstrapPhase.FAILED -> "Couldn't finish setup"
        RuntimeBootstrapPhase.UNAVAILABLE -> "Linux runtime unavailable"
    }

private fun bootstrapTagline(state: RuntimeBootstrapState): String =
    when (state.phase) {
        RuntimeBootstrapPhase.IDLE ->
            "Getting the components needed for Linux terminals, desktops, and apps."
        RuntimeBootstrapPhase.DOWNLOADING ->
            "Fetching the runtime for this device. This only downloads once per runtime update."
        RuntimeBootstrapPhase.VERIFYING ->
            "Checking the download against its SHA-256 digest before installing."
        RuntimeBootstrapPhase.EXTRACTING ->
            "Unpacking the verified files into private storage."
        RuntimeBootstrapPhase.READY -> state.message
        RuntimeBootstrapPhase.FAILED ->
            state.error
                ?: "The Linux runtime could not be installed. Tap Try again to resume."
        RuntimeBootstrapPhase.UNAVAILABLE -> state.message
    }

private fun formatRuntimeBytes(bytes: Long): String {
    val mib = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mib >= 1.0) {
        String.format(Locale.US, "%.1f MB", mib)
    } else {
        "$bytes B"
    }
}
