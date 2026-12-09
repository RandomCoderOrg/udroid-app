package org.randomcoder.udroid.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.randomcoder.udroid.BuildConfig
import org.randomcoder.udroid.runtime.RootfsExecutionBackend
import org.randomcoder.udroid.runtime.RootfsLaunchOptions
import org.randomcoder.udroid.runtime.RootfsLaunchOptionsStore

@Composable
internal fun RootfsLaunchOptionsPage(
    systemId: String,
    editingEnabled: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { RootfsLaunchOptionsStore(context) }
    val initial = remember(systemId) { store.load(systemId) }
    var saved by remember(systemId) { mutableStateOf(initial) }
    var draft by remember(systemId) { mutableStateOf(initial) }
    var message by remember(systemId) { mutableStateOf<String?>(null) }
    var confirmDiscard by remember(systemId) { mutableStateOf(false) }
    val chrootAvailable = BuildConfig.APPLICATION_ID.endsWith(".dev") && "arm64-v8a" in Build.SUPPORTED_ABIS

    fun back() {
        if (draft != saved) confirmDiscard = true else onBack()
    }

    BackHandler(onBack = ::back)

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::back) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to Linux system")
                }
                Column(modifier = Modifier.padding(start = 6.dp)) {
                    Text("Launch options", style = MaterialTheme.typography.headlineSmall)
                    Text(systemId, color = UdroidMuted)
                }
            }
        }
        item {
            Text(
                if (editingEnabled) "Saved options apply to new terminals, desktops, and apps."
                else "Stop this Linux system before changing its launch options.",
                color = UdroidMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        item {
            Text(
                "Invalid or conflicting arguments may prevent this Linux system from opening.",
                color = UdroidMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (chrootAvailable) {
            item {
                LaunchFlagRow(
                    title = "fake-chroot-ng (experimental)",
                    detail = "Use the ptrace-free backend for this Linux system. PRoot remains the default.",
                    checked = draft.backend == RootfsExecutionBackend.CHROOT_NG,
                    enabled = editingEnabled,
                ) { enabled ->
                    draft = draft.copy(backend = if (enabled) RootfsExecutionBackend.CHROOT_NG else RootfsExecutionBackend.PROOT)
                }
            }
        }
        item {
            Text("PRoot defaults", style = MaterialTheme.typography.titleMedium)
        }
        item {
            LaunchFlagRow("Hardlink compatibility", "--link2symlink", draft.prootLink2Symlink, editingEnabled) {
                draft = draft.copy(prootLink2Symlink = it)
            }
            LaunchFlagRow("Stop children on exit", "--kill-on-exit", draft.prootKillOnExit, editingEnabled) {
                draft = draft.copy(prootKillOnExit = it)
            }
            LaunchFlagRow("Appear as root", "--root-id", draft.prootRootId, editingEnabled) {
                draft = draft.copy(prootRootId = it)
            }
        }
        item {
            OutlinedTextField(
                value = draft.prootArguments,
                onValueChange = { draft = draft.copy(prootArguments = it) },
                enabled = editingEnabled,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Additional PRoot arguments") },
                supportingText = { Text("One argument per line; values go on their own line. Legacy udroid-launch-flags.txt also applies.") },
                minLines = 3,
            )
        }
        if (chrootAvailable) {
            item {
                Text("fake-chroot-ng defaults", style = MaterialTheme.typography.titleMedium)
            }
            item {
                LaunchFlagRow("Appear as root", "-u", draft.chrootFakeId, editingEnabled) {
                    draft = draft.copy(chrootFakeId = it)
                }
                LaunchFlagRow("Hardlink compatibility", "-l", draft.chrootLink2Symlink, editingEnabled) {
                    draft = draft.copy(chrootLink2Symlink = it)
                }
                LaunchFlagRow("Rewrite SVC calls", "-R; useful for compiler-heavy guests", draft.chrootRewrite, editingEnabled) {
                    draft = draft.copy(chrootRewrite = it)
                }
            }
            item {
                OutlinedTextField(
                    value = draft.chrootArguments,
                    onValueChange = { draft = draft.copy(chrootArguments = it) },
                    enabled = editingEnabled,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Additional fake-chroot-ng arguments") },
                    supportingText = { Text("One argument per line, before the rootfs path. For example: --shared-proc") },
                    minLines = 3,
                )
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { draft = RootfsLaunchOptions(); message = null },
                    enabled = editingEnabled && draft != RootfsLaunchOptions(),
                ) { Text("Restore defaults") }
                Button(
                    onClick = {
                        runCatching { store.save(systemId, draft) }
                            .onSuccess { saved = it; draft = it; message = "Saved for new launches" }
                            .onFailure { message = it.message ?: "Could not save launch options" }
                    },
                    enabled = editingEnabled && draft != saved,
                    modifier = Modifier.padding(start = 12.dp),
                ) { Text("Save changes") }
            }
            message?.let { Text(it, color = UdroidMuted, style = MaterialTheme.typography.bodySmall) }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard launch changes?") },
            text = { Text("Unsaved options will not affect Linux launches.") },
            confirmButton = { TextButton(onClick = onBack) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

@Composable
private fun LaunchFlagRow(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, color = UdroidMuted, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}
