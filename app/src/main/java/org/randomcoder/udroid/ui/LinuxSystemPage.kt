package org.randomcoder.udroid.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.randomcoder.udroid.audio.AudioConfiguration
import org.randomcoder.udroid.catalog.DistroVariant
import org.randomcoder.udroid.catalog.LinuxDistribution
import org.randomcoder.udroid.runtime.DesktopCompositorSupport
import org.randomcoder.udroid.runtime.CapabilityResult
import org.randomcoder.udroid.runtime.DesktopConfiguration
import org.randomcoder.udroid.runtime.DesktopEnvironment
import org.randomcoder.udroid.runtime.DesktopGraphicsProfile
import org.randomcoder.udroid.runtime.DesktopSessionPhase
import org.randomcoder.udroid.runtime.GFXSTREAM_PROFILE_ENABLED
import org.randomcoder.udroid.runtime.GraphicsProfileCompatibilityProbe
import org.randomcoder.udroid.runtime.GraphicsProfileSupport
import org.randomcoder.udroid.runtime.InstalledRootfs
import org.randomcoder.udroid.runtime.PROOT_DEFAULT_MOUNTS
import org.randomcoder.udroid.runtime.ProotCompatibilityConfiguration
import org.randomcoder.udroid.runtime.ProotCompatibilityConfigurationStore
import org.randomcoder.udroid.runtime.ProotEnvironmentProfile
import org.randomcoder.udroid.runtime.ProotEnvironmentProfileStore
import org.randomcoder.udroid.runtime.ProotMountProfile
import org.randomcoder.udroid.runtime.ProotMountProfileStore
import org.randomcoder.udroid.runtime.RuntimePhase
import org.randomcoder.udroid.runtime.RuntimeSnapshot
import org.randomcoder.udroid.runtime.SessionDisplayMode
import org.randomcoder.udroid.runtime.SessionDisplayModeStore
import org.randomcoder.udroid.runtime.VirglServerMode
import org.randomcoder.udroid.wayland.WaylandOutputMode
import org.randomcoder.udroid.wayland.WaylandOutputModeStore
import java.text.DateFormat
import java.util.Date

@Composable
internal fun LinuxSystemPage(
    section: LinuxSystemSection,
    onSectionChanged: (LinuxSystemSection) -> Unit,
    rootfsInUse: Boolean?,
    rootfs: InstalledRootfs,
    distro: DistroVariant?,
    active: Boolean,
    snapshot: RuntimeSnapshot,
    environments: List<DesktopEnvironment>,
    configuration: DesktopConfiguration,
    scanLoading: Boolean,
    scanMessage: String?,
    audioConfiguration: AudioConfiguration,
    audioConfigurationMessage: String?,
    childProcessRestriction: CapabilityResult?,
    resetAvailable: Boolean,
    maintenanceInProgress: Boolean,
    maintenanceMessage: String?,
    occupiedBytes: Long?,
    storageLoading: Boolean,
    onBack: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenDisplay: () -> Unit,
    onSelectEnvironment: (String) -> Unit,
    onCompositingChanged: (Boolean) -> Unit,
    onTouchScaleChanged: (Boolean) -> Unit,
    onGraphicsProfileChanged: (DesktopGraphicsProfile) -> Unit,
    onVirglServerModeChanged: (VirglServerMode) -> Unit,
    onAudioOutputChanged: (Boolean) -> Unit,
    onMicrophoneChanged: (Boolean) -> Unit,
    onRefreshCapabilities: () -> Unit,
    onStartDesktop: () -> Unit,
    onStopTerminal: () -> Unit,
    onStopDesktop: () -> Unit,
    onRestartDesktop: () -> Unit,
    onConfigureMounts: () -> Unit,
    onConfigureEnvironment: () -> Unit,
    onConfigureLaunch: () -> Unit,
    onResetFilesystem: () -> Unit,
    onDeleteFilesystem: () -> Unit,
) {
    val navigateBack = {
        if (section == LinuxSystemSection.OVERVIEW) onBack()
        else onSectionChanged(LinuxSystemSection.OVERVIEW)
    }
    BackHandler(onBack = navigateBack)
    val context = androidx.compose.ui.platform.LocalContext.current
    val graphicsProfileSupport =
        remember(rootfs.directory.absolutePath) {
            GraphicsProfileCompatibilityProbe.run(context, rootfs.directory)
        }
    val openDeveloperOptions = rememberDeveloperOptionsAction(onRefreshCapabilities)
    val mountProfileStore = remember(context) { ProotMountProfileStore(context) }
    val environmentProfileStore = remember(context) { ProotEnvironmentProfileStore(context) }
    val compatibilityStore = remember(context) { ProotCompatibilityConfigurationStore(context) }
    var confirmation by remember(rootfs.name) {
        mutableStateOf<FilesystemConfirmation?>(null)
    }
    var stoppingSessions by remember(rootfs.name) { mutableStateOf(false) }
    LaunchedEffect(rootfsInUse) {
        if (rootfsInUse == false) stoppingSessions = false
    }
    val mountProfile = remember(rootfs.name) {
        runCatching { mountProfileStore.load(rootfs.name) }
            .getOrDefault(ProotMountProfile())
    }
    val environmentProfile = remember(rootfs.name) {
        runCatching { environmentProfileStore.load(rootfs.name) }
            .getOrDefault(ProotEnvironmentProfile())
    }
    var compatibility by remember(rootfs.name) {
        mutableStateOf(
            runCatching { compatibilityStore.load(rootfs.name) }
                .getOrDefault(ProotCompatibilityConfiguration()),
        )
    }
    var compatibilityMessage by remember(rootfs.name) { mutableStateOf<String?>(null) }
    val selectedEnvironment =
        environments.firstOrNull { it.id == configuration.environmentId }
            ?: environments.firstOrNull()
    val desktop = snapshot.desktop
    val runtimeOwnsSystem =
        snapshot.rootfsName == rootfs.name &&
            snapshot.phase != RuntimePhase.STOPPED
    val desktopOwnsSystem =
        desktop.rootfsName == rootfs.name &&
            desktop.phase.isDisplayClaimed()
    val desktopBusy =
        desktop.phase == DesktopSessionPhase.STARTING ||
            desktop.phase == DesktopSessionPhase.STOPPING
    val desktopRunning = desktopOwnsSystem && desktop.phase == DesktopSessionPhase.RUNNING
    val runtimeBlocksMaintenance = rootfsInUse == true ||
        snapshot.rootfsName == rootfs.name &&
            snapshot.phase in
            setOf(
                RuntimePhase.STARTING,
                RuntimePhase.RUNNING,
                RuntimePhase.STOPPING,
            )
    val runtimeStopping =
        snapshot.rootfsName == rootfs.name && snapshot.phase == RuntimePhase.STOPPING
    val sessionStopping = stoppingSessions || runtimeStopping
    val requestStopSessions: () -> Unit = {
        stoppingSessions = true
        onStopTerminal()
    }
    val desktopBlocksMaintenance =
        desktop.rootfsName == rootfs.name &&
            desktop.phase in
            setOf(
                DesktopSessionPhase.STARTING,
                DesktopSessionPhase.RUNNING,
                DesktopSessionPhase.STOPPING,
            )
    val maintenanceEnabled =
        rootfsInUse != null && !maintenanceInProgress &&
            !runtimeBlocksMaintenance &&
            !desktopBlocksMaintenance

    LazyColumn(
        state = remember(section) { LazyListState() },
        modifier =
            Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "system-header") {
            Row(
                modifier = Modifier.padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = navigateBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = if (section == LinuxSystemSection.OVERVIEW) {
                            "Back to Linux systems"
                        } else {
                            "Back to system overview"
                        },
                    )
                }
                if (section == LinuxSystemSection.OVERVIEW) {
                    DistroMark(
                        distribution = distro?.distribution ?: distributionFrom(rootfs.name),
                        size = 46,
                    )
                }
                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .padding(start = 12.dp),
                ) {
                    Text(
                        if (section == LinuxSystemSection.OVERVIEW) {
                            distro?.releaseName ?: systemTitle(rootfs.name)
                        } else {
                            section.title
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (section == LinuxSystemSection.OVERVIEW) {
                            distro?.let { "${it.experienceName} · ${it.architecture}" }
                                ?: rootfs.name
                        } else {
                            distro?.releaseName ?: systemTitle(rootfs.name)
                        },
                        color = UdroidMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (section == LinuxSystemSection.OVERVIEW) {
                    UdroidStatusBadge(
                        label = if (active) "Active" else "Installed",
                        color = UdroidForest,
                        background = UdroidSoftGreen,
                    )
                }
            }
        }

        if (section == LinuxSystemSection.OVERVIEW) {
            item(key = "state") {
                OperationalStatePanel(
                    snapshot = snapshot,
                    runtimeOwnsSystem = runtimeOwnsSystem || rootfsInUse == true,
                    desktopOwnsSystem = desktopOwnsSystem,
                )
            }

            item(key = "actions-label") {
                UdroidSectionLabel("Open")
            }
            item(key = "actions") {
                SystemActionBar(
                    actions =
                        listOf(
                            SystemActionSpec(Icons.Rounded.Terminal, "Terminal", onOpenTerminal),
                            SystemActionSpec(Icons.Rounded.Apps, "Apps", onOpenApps),
                            SystemActionSpec(Icons.Rounded.DesktopWindows, "Display", onOpenDisplay),
                        ),
                )
            }

            childProcessRestriction?.let { restriction ->
                item(key = "child-process-restriction") {
                    Surface(
                        color = UdroidWarningSurface,
                        shape = MaterialTheme.shapes.large,
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                "Android may close Linux apps",
                                color = UdroidWarning,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                restriction.detail,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (restriction.showDeveloperOptionsAction) {
                                TextButton(onClick = openDeveloperOptions) {
                                    Text("Open Developer options")
                                }
                            }
                        }
                    }
                }
            }

            item(key = "sessions-label") {
                UdroidSectionLabel("Sessions", modifier = Modifier.padding(top = 4.dp))
            }
            item(key = "sessions") {
                SystemSessionsCard(
                    scanning = scanLoading,
                    environment = selectedEnvironment,
                    waylandRootfsName = rootfs.name,
                    desktopPhase = desktop.phase,
                    desktopRunning = desktopRunning,
                    desktopBusy = desktopBusy,
                    linuxRunning = rootfsInUse == true,
                    linuxStopping = sessionStopping,
                    onConfigureDesktop = { onSectionChanged(LinuxSystemSection.DESKTOP) },
                    onStartDesktop = onStartDesktop,
                    onStopDesktop = onStopDesktop,
                    onRestartDesktop = onRestartDesktop,
                    onStopLinux = requestStopSessions,
                )
            }

            val environmentChanged =
                environmentProfile.defaultOverrides.size +
                    environmentProfile.managedOverrides.size +
                    environmentProfile.customVariables.size
            item(key = "settings-label") {
                UdroidSectionLabel("Settings", modifier = Modifier.padding(top = 4.dp))
            }
            item(key = "session-display-link") {
                SessionDisplayModeSetting(rootfsName = rootfs.name)
            }
            item(key = "wayland-output-mode-link") {
                WaylandOutputModeSetting()
            }
            item(key = "environment-link") {
                UdroidToolRow(
                    icon = Icons.Rounded.Code,
                    title = "Environment variables",
                    subtitle =
                        buildString {
                            append(if (environmentChanged == 0) "Defaults" else "$environmentChanged changed")
                            append(" · Applies to new launches")
                        },
                    onClick = onConfigureEnvironment,
                )
            }
            item(key = "graphics-link") {
                UdroidToolRow(
                    icon = Icons.Rounded.Settings,
                    title = "Graphics",
                    subtitle = graphicsProfileLabel(configuration.graphicsProfile),
                    onClick = { onSectionChanged(LinuxSystemSection.GRAPHICS) },
                )
            }
            item(key = "access-link") {
                UdroidToolRow(
                    icon = Icons.Rounded.Tune,
                    title = "Audio and file access",
                    subtitle = "Speaker, microphone, mounts",
                    onClick = { onSectionChanged(LinuxSystemSection.ACCESS) },
                )
            }
            item(key = "system-link") {
                UdroidToolRow(
                    icon = Icons.Rounded.Storage,
                    title = "System settings",
                    subtitle = "Launch options, compatibility, storage",
                    onClick = { onSectionChanged(LinuxSystemSection.SYSTEM) },
                )
            }
        }

        if (section == LinuxSystemSection.ACCESS) {
            item(key = "audio-label") {
                UdroidSectionLabel(
                    text = "Audio",
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            item(key = "audio-settings") {
                AudioSettingsPanel(
                    configuration = audioConfiguration,
                    runtimeRunning = runtimeOwnsSystem && snapshot.phase == RuntimePhase.RUNNING,
                    message = audioConfigurationMessage,
                    onOutputChanged = onAudioOutputChanged,
                    onMicrophoneChanged = onMicrophoneChanged,
                )
            }
        }

        if (section == LinuxSystemSection.GRAPHICS) {
            item(key = "graphics-settings") {
                Surface(
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, UdroidLine),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    GraphicsProfileSelector(
                        selected = configuration.graphicsProfile,
                        virglServerMode = configuration.virglServerMode,
                        support = graphicsProfileSupport,
                        runtimeRunning =
                            runtimeOwnsSystem && snapshot.phase == RuntimePhase.RUNNING,
                        desktopRunning = desktopRunning,
                        onSelected = onGraphicsProfileChanged,
                        onVirglServerModeSelected = onVirglServerModeChanged,
                    )
                }
            }
        }

        if (section == LinuxSystemSection.DESKTOP) {
            item(key = "display-owner") {
                DisplayOwnerRow(snapshot = snapshot)
            }

            item(key = "desktop-controls") {
                SystemSessionsCard(
                    scanning = scanLoading,
                    environment = selectedEnvironment,
                    waylandRootfsName = rootfs.name,
                    desktopPhase = desktop.phase,
                    desktopRunning = desktopRunning,
                    desktopBusy = desktopBusy,
                    linuxRunning = false,
                    linuxStopping = false,
                    onStartDesktop = onStartDesktop,
                    onStopDesktop = onStopDesktop,
                    onRestartDesktop = onRestartDesktop,
                    onStopLinux = {},
                )
            }

            when {
                scanLoading -> {
                    item(key = "desktop-loading") {
                        Row(
                            modifier = Modifier.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp))
                            Text(
                                "Looking for installed desktops…",
                                modifier = Modifier.padding(start = 12.dp),
                                color = UdroidMuted,
                            )
                        }
                    }
                }
                environments.isEmpty() -> {
                    item(key = "desktop-empty") {
                        Surface(
                            color = UdroidRaised,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    "No desktop found",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    scanMessage
                                        ?: "Install XFCE, Plasma, or MATE, then scan again",
                                    color = UdroidMuted,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                else -> {
                    items(
                        items = environments,
                        key = DesktopEnvironment::id,
                    ) { environment ->
                        DesktopEnvironmentRow(
                            environment = environment,
                            selected = environment.id == selectedEnvironment?.id,
                            running = desktopOwnsSystem && environment.id == desktop.environmentId,
                            onSelect = { onSelectEnvironment(environment.id) },
                        )
                    }
                }
            }

            if (selectedEnvironment != null) {
                item(key = "desktop-settings") {
                    DesktopSettingsPanel(
                        environment = selectedEnvironment,
                        configuration = configuration,
                        desktopRunning = desktopRunning,
                        onCompositingChanged = onCompositingChanged,
                        onTouchScaleChanged = onTouchScaleChanged,
                    )
                }
            }
        }

        if (section == LinuxSystemSection.SYSTEM) {
            item(key = "system-label") {
                UdroidSectionLabel(
                    text = "Details",
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            item(key = "system-facts") {
                Surface(
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, UdroidLine),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Column {
                        FactRow(
                            "Space used",
                            when {
                                storageLoading -> "Calculating…"
                                occupiedBytes != null -> formatCompactBytes(occupiedBytes)
                                else -> "Unavailable"
                            },
                        )
                        HorizontalDivider(color = UdroidLine)
                        FactRow(
                            "Installed",
                            DateFormat.getDateTimeInstance(
                                DateFormat.MEDIUM,
                                DateFormat.SHORT,
                            ).format(Date(rootfs.readyAtEpochMs)),
                        )
                        distro?.let {
                            HorizontalDivider(color = UdroidLine)
                            FactRow("Architecture", it.architecture)
                        }
                    }
                }
            }
        }

        if (section == LinuxSystemSection.ACCESS) {
            item(key = "mounts-label") {
                UdroidSectionLabel(
                    text = "File access",
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            item(key = "mounts-settings") {
                MountProfilePanel(
                    profile = mountProfile,
                    enabled = maintenanceEnabled,
                    crashed =
                        snapshot.rootfsName == rootfs.name &&
                            snapshot.phase == RuntimePhase.CRASHED,
                    message = null,
                    onConfigure = onConfigureMounts,
                    onRetry = onOpenTerminal,
                )
            }
        }

        if (section == LinuxSystemSection.SYSTEM) {
            item(key = "launch-options") {
                Surface(
                    modifier = Modifier.clickable(onClick = onConfigureLaunch),
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, UdroidLine),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text("Launch options") },
                        supportingContent = { Text("Choose the backend and arguments for this Linux system") },
                        leadingContent = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                        trailingContent = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) },
                    )
                }
            }

            item(key = "compatibility-label") {
                UdroidSectionLabel(
                    text = "PRoot compatibility",
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            item(key = "compatibility-settings") {
                ProotCompatibilityPanel(
                    configuration = compatibility,
                    message = compatibilityMessage,
                    onChange = { updated ->
                        runCatching { compatibilityStore.save(rootfs.name, updated) }
                            .onSuccess {
                                compatibility = it
                                compatibilityMessage = "Saved · New launches use changes"
                            }.onFailure {
                                compatibilityMessage =
                                    it.message ?: "Could not save PRoot compatibility settings"
                            }
                    },
                )
            }

            item(key = "filesystem-label") {
                UdroidSectionLabel(
                    text = "Storage",
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            item(key = "filesystem-actions") {
                Surface(
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, UdroidLine),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "Manage this Linux system",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            when {
                                maintenanceInProgress ->
                                    maintenanceMessage ?: "Changing the Linux system…"
                                rootfsInUse == null -> "Connecting to the Linux service…"
                                runtimeBlocksMaintenance || desktopBlocksMaintenance ->
                                    "Close this system’s terminals, apps and desktop before resetting or deleting it"
                                !resetAvailable ->
                                    "Reset isn’t available because the original image source is missing. " +
                                        "You can still delete this system."
                                else ->
                                    "Reset installs a fresh copy. Delete removes this Linux system."
                            },
                            modifier = Modifier.padding(top = 4.dp),
                            color = UdroidMuted,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (maintenanceInProgress) {
                            CircularProgressIndicator(
                                modifier =
                                    Modifier
                                        .padding(top = 14.dp)
                                        .size(22.dp),
                                strokeWidth = 2.dp,
                            )
                        } else if (runtimeBlocksMaintenance || desktopBlocksMaintenance) {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (runtimeBlocksMaintenance) {
                                    OutlinedButton(
                                        modifier = Modifier.weight(1f),
                                        enabled = !sessionStopping,
                                        onClick = requestStopSessions,
                                    ) {
                                        if (sessionStopping) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                            )
                                        } else {
                                            Icon(Icons.Rounded.Stop, contentDescription = null)
                                        }
                                        Text(
                                            if (sessionStopping) "Stopping…" else "Stop sessions",
                                            modifier = Modifier.padding(start = 6.dp),
                                        )
                                    }
                                }
                                if (desktopBlocksMaintenance) {
                                    OutlinedButton(
                                        modifier = Modifier.weight(1f),
                                        onClick = onStopDesktop,
                                    ) {
                                        Icon(Icons.Rounded.Stop, contentDescription = null)
                                        Text(
                                            "Stop desktop",
                                            modifier = Modifier.padding(start = 6.dp),
                                        )
                                    }
                                }
                            }
                        } else {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    enabled = maintenanceEnabled && resetAvailable,
                                    onClick = {
                                        confirmation = FilesystemConfirmation.RESET
                                    },
                                ) {
                                    Icon(Icons.Rounded.RestartAlt, contentDescription = null)
                                    Text("Reset", modifier = Modifier.padding(start = 6.dp))
                                }
                                TextButton(
                                    modifier = Modifier.weight(1f),
                                    enabled = maintenanceEnabled,
                                    colors =
                                        ButtonDefaults.textButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error,
                                        ),
                                    onClick = {
                                        confirmation = FilesystemConfirmation.DELETE
                                    },
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                                    Text("Delete", modifier = Modifier.padding(start = 6.dp))
                                }
                            }
                        }
                        maintenanceMessage
                            ?.takeIf { !maintenanceInProgress }
                            ?.let { message ->
                                Text(
                                    message,
                                    modifier = Modifier.padding(top = 8.dp),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(28.dp)) }
    }

    confirmation?.let { action ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = {
                Text(
                    if (action == FilesystemConfirmation.RESET) {
                        "Reset this Linux system?"
                    } else {
                        "Delete this Linux system?"
                    },
                )
            },
            text = {
                Text(
                    if (action == FilesystemConfirmation.RESET) {
                        "Reset permanently removes the packages, settings, and files you added. " +
                            "uDroid then installs a fresh copy of the original image."
                    } else {
                        "Delete permanently removes ${rootfs.name}, including its packages, " +
                            "settings, and files. You can’t undo this."
                    },
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmation = null }) {
                    Text("Cancel")
                }
            },
            confirmButton = {
                TextButton(
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    onClick = {
                        confirmation = null
                        if (action == FilesystemConfirmation.RESET) {
                            onResetFilesystem()
                        } else {
                            onDeleteFilesystem()
                        }
                    },
                ) {
                    Text(
                        if (action == FilesystemConfirmation.RESET) {
                            "Erase and reinstall"
                        } else {
                            "Delete permanently"
                        },
                    )
                }
            },
        )
    }

}

@Composable
private fun ProotCompatibilityPanel(
    configuration: ProotCompatibilityConfiguration,
    message: String?,
    onChange: (ProotCompatibilityConfiguration) -> Unit,
) {
    Surface(
        color = Color.Transparent,
        border = BorderStroke(1.dp, UdroidLine),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column {
            SettingRow(
                title = "System V IPC",
                detail = "Emulate shared memory, semaphores, and message queues inside each PRoot launch.",
                checked = configuration.sysvipcEnabled,
                enabled = true,
                onCheckedChange = { onChange(configuration.copy(sysvipcEnabled = it)) },
            )
            HorizontalDivider(color = UdroidLine)
            SettingRow(
                title = "memfd compatibility",
                detail = "Use Android shared memory when software cannot create memfd objects directly.",
                checked = configuration.memfdFallbackEnabled,
                enabled = true,
                onCheckedChange = { onChange(configuration.copy(memfdFallbackEnabled = it)) },
            )
            message?.let {
                HorizontalDivider(color = UdroidLine)
                Text(
                    text = it,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    color = UdroidMuted,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private fun graphicsProfileLabel(profile: DesktopGraphicsProfile): String =
    when (profile) {
        DesktopGraphicsProfile.STANDARD -> "Automatic"
        DesktopGraphicsProfile.SOFTWARE -> "Software"
        DesktopGraphicsProfile.ZINK -> "Zink"
        DesktopGraphicsProfile.VIRGL -> "VirGL"
        DesktopGraphicsProfile.VIRGL_ANGLE -> "VirGL + ANGLE"
        DesktopGraphicsProfile.VENUS_EXPERIMENTAL -> "Venus (experimental)"
        DesktopGraphicsProfile.MALI_SPHAL_EXPERIMENTAL -> "Mali SPHAL (experimental)"
        DesktopGraphicsProfile.GFXSTREAM_EXPERIMENTAL -> "gfxstream (experimental)"
    }

private enum class FilesystemConfirmation {
    RESET,
    DELETE,
}

internal enum class LinuxSystemSection(val title: String) {
    OVERVIEW("Overview"),
    DESKTOP("Desktop session"),
    GRAPHICS("Graphics"),
    ACCESS("Audio and file access"),
    SYSTEM("System settings"),
}

private data class SystemActionSpec(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
)

@Composable
private fun SystemActionBar(actions: List<SystemActionSpec>) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, UdroidLine),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(76.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            actions.forEachIndexed { index, action ->
                if (index > 0) {
                    VerticalDivider(
                        modifier = Modifier.fillMaxHeight().padding(vertical = 14.dp),
                        color = UdroidLine,
                    )
                }
                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .clickable(onClick = action.onClick)
                            .padding(vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = action.icon,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = UdroidForest,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(action.label, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun LeadIcon(icon: ImageVector) {
    Surface(
        modifier = Modifier.size(40.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun SystemSessionsCard(
    scanning: Boolean,
    environment: DesktopEnvironment?,
    waylandRootfsName: String? = null,
    desktopPhase: DesktopSessionPhase,
    desktopRunning: Boolean,
    desktopBusy: Boolean,
    linuxRunning: Boolean,
    linuxStopping: Boolean,
    onConfigureDesktop: (() -> Unit)? = null,
    onStartDesktop: () -> Unit,
    onStopDesktop: () -> Unit,
    onRestartDesktop: () -> Unit,
    onStopLinux: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, UdroidLine),
    ) {
        Column {
            SessionBlock(
                icon = Icons.Rounded.DesktopWindows,
                title = "Desktop session",
                status =
                    when {
                        scanning -> "Looking for installed desktops…"
                        environment == null -> "No desktop found"
                        desktopRunning -> "${environment.name} is running"
                        else -> environment.name
                    },
                live = desktopRunning,
                trailing =
                    onConfigureDesktop?.let { configure ->
                        {
                            TextButton(onClick = configure) {
                                Text("Configure")
                            }
                        }
                    },
                buttons =
                    if (environment != null) {
                        {
                            if (desktopRunning) {
                                OutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    onClick = onStopDesktop,
                                    enabled = !desktopBusy,
                                ) {
                                    Icon(Icons.Rounded.Stop, contentDescription = null)
                                    Text("Stop", modifier = Modifier.padding(start = 6.dp))
                                }
                                Button(
                                    modifier = Modifier.weight(1f),
                                    onClick = onRestartDesktop,
                                    enabled = !desktopBusy,
                                ) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                                    Text("Restart", modifier = Modifier.padding(start = 6.dp))
                                }
                            } else {
                                Button(
                                    modifier = Modifier.weight(1f),
                                    onClick = onStartDesktop,
                                    enabled = !desktopBusy,
                                ) {
                                    Icon(Icons.Rounded.DesktopWindows, contentDescription = null)
                                    Text(
                                        when (desktopPhase) {
                                            DesktopSessionPhase.STARTING -> "Starting desktop…"
                                            DesktopSessionPhase.STOPPING -> "Stopping desktop…"
                                            else -> "Start ${environment.name}"
                                        },
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        null
                    },
            )
            if (!waylandRootfsName.isNullOrBlank()) {
                HorizontalDivider(color = UdroidLine)
                val context = LocalContext.current
                SessionBlock(
                    icon = Icons.Rounded.DesktopWindows,
                    title = "Wayland preview",
                    status = "Experimental embedded Weston session",
                    live = false,
                    buttons = {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                context.startActivity(
                                    WaylandSessionActivity.intent(context, waylandRootfsName),
                                )
                            },
                        ) {
                            Icon(Icons.Rounded.DesktopWindows, contentDescription = null)
                            Text(
                                "Open Wayland preview",
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    },
                )
            }
            if (linuxRunning) {
                HorizontalDivider(color = UdroidLine)
                SessionBlock(
                    icon = Icons.Rounded.Terminal,
                    title = "Linux session",
                    status = "Terminal and app sessions for this system are running",
                    live = true,
                    buttons = {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = !linuxStopping,
                            onClick = onStopLinux,
                        ) {
                            if (linuxStopping) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(Icons.Rounded.Stop, contentDescription = null)
                            }
                            Text(
                                if (linuxStopping) "Stopping…" else "Stop sessions",
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SessionBlock(
    icon: ImageVector,
    title: String,
    status: String,
    live: Boolean,
    trailing: (@Composable () -> Unit)? = null,
    buttons: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(modifier = Modifier.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LeadIcon(icon)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    status,
                    color = if (live) UdroidForest else UdroidMuted,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            trailing?.let { it() }
        }
        if (buttons != null) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                buttons()
            }
        }
    }
}

@Composable
private fun MountProfilePanel(
    profile: ProotMountProfile,
    enabled: Boolean,
    crashed: Boolean,
    message: String?,
    onConfigure: () -> Unit,
    onRetry: () -> Unit,
) {
    val enabledDefaults = PROOT_DEFAULT_MOUNTS.count { profile.isDefaultEnabled(it.id) }
    val enabledCustom = profile.customMounts.count { it.enabled }
    Surface(
        modifier = Modifier.clickable(enabled = enabled, onClick = onConfigure),
        color = Color.Transparent,
        border = BorderStroke(1.dp, UdroidLine),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                headlineContent = { Text("Android and system files") },
                supportingContent = {
                    Column {
                        Text("$enabledDefaults defaults · session mounts as needed · $enabledCustom custom")
                        if (!enabled) Text("Stop Linux to make changes")
                        if (crashed) {
                            Text(
                                "Last launch stopped unexpectedly",
                                color = UdroidWarning,
                            )
                        }
                        message?.let { Text(it) }
                    }
                },
                leadingContent = {
                    Icon(Icons.Rounded.Settings, contentDescription = null)
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (enabled) "Configure" else "Locked")
                        if (enabled) {
                            Icon(Icons.Rounded.ChevronRight, contentDescription = null)
                        }
                    }
                },
            )
            if (crashed) {
                HorizontalDivider(color = UdroidLine)
                TextButton(
                    modifier = Modifier.align(Alignment.End).padding(horizontal = 8.dp),
                    onClick = onRetry,
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Text("Retry", modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

@Composable
private fun AudioSettingsPanel(
    configuration: AudioConfiguration,
    runtimeRunning: Boolean,
    message: String?,
    onOutputChanged: (Boolean) -> Unit,
    onMicrophoneChanged: (Boolean) -> Unit,
) {
    Surface(
        color = Color.Transparent,
        border = BorderStroke(1.dp, UdroidLine),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column {
            SettingRow(
                title = "Device speaker",
                detail =
                    if (runtimeRunning) {
                        "Play Linux audio through Android. Changes apply to this session."
                    } else {
                        "Play Linux audio through Android when this system starts."
                    },
                checked = configuration.outputEnabled,
                enabled = true,
                onCheckedChange = onOutputChanged,
            )
            HorizontalDivider(color = UdroidLine)
            SettingRow(
                title = "Device microphone",
                detail =
                    "Off by default. Android asks before Linux can receive microphone input " +
                        "and shows its privacy indicator while active.",
                checked = configuration.microphoneEnabled,
                enabled = true,
                onCheckedChange = onMicrophoneChanged,
            )
            message?.let {
                HorizontalDivider(color = UdroidLine)
                Text(
                    text = it,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    color = UdroidMuted,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun OperationalStatePanel(
    snapshot: RuntimeSnapshot,
    runtimeOwnsSystem: Boolean,
    desktopOwnsSystem: Boolean,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, UdroidLine),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StateDatum(
                modifier = Modifier.weight(1f),
                label = "Linux",
                value =
                    if (runtimeOwnsSystem) {
                        snapshot.phase.name.lowercase().replaceFirstChar(Char::titlecase)
                    } else {
                        "Stopped"
                    },
                live = runtimeOwnsSystem && snapshot.phase == RuntimePhase.RUNNING,
            )
            StateDatum(
                modifier = Modifier.weight(1f),
                label = "Desktop",
                value =
                    if (desktopOwnsSystem) {
                        snapshot.desktop.phase.name.lowercase().replaceFirstChar(Char::titlecase)
                    } else {
                        "Stopped"
                    },
                live =
                    desktopOwnsSystem &&
                        snapshot.desktop.phase == DesktopSessionPhase.RUNNING,
            )
            StateDatum(
                modifier = Modifier.weight(1f),
                label = "Display",
                value =
                    when {
                        desktopOwnsSystem -> ":0"
                        else -> "Unclaimed"
                    },
                live = desktopOwnsSystem,
            )
        }
    }
}

@Composable
private fun StateDatum(
    label: String,
    value: String,
    live: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            label,
            color = UdroidFaint,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(7.dp),
                color = if (live) UdroidForest else UdroidStrongLine,
                shape = CircleShape,
            ) {}
            Text(
                value,
                modifier = Modifier.padding(start = 7.dp),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SessionDisplayModeSetting(rootfsName: String) {
    val context = LocalContext.current
    val store = remember(context) { SessionDisplayModeStore(context) }
    var mode by remember(rootfsName) { mutableStateOf(store.load(rootfsName)) }
    var showDialog by remember(rootfsName) { mutableStateOf(false) }
    UdroidToolRow(
        icon = Icons.Rounded.DesktopWindows,
        title = "Session display",
        subtitle =
            when (mode) {
                SessionDisplayMode.X11 -> "X11 (Lorie) · default"
                SessionDisplayMode.WAYLAND -> "Wayland (embedded Weston) · experimental"
            },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text("Session display") },
            text = {
                Column {
                    SessionDisplayOption(
                        title = "X11",
                        subtitle = "Existing Lorie X11 session",
                        selected = mode == SessionDisplayMode.X11,
                    ) {
                        runCatching { store.save(rootfsName, SessionDisplayMode.X11) }
                            .onSuccess {
                                mode = SessionDisplayMode.X11
                                showDialog = false
                            }
                    }
                    SessionDisplayOption(
                        title = "Wayland",
                        subtitle = "Embedded Weston preview",
                        selected = mode == SessionDisplayMode.WAYLAND,
                    ) {
                        runCatching { store.save(rootfsName, SessionDisplayMode.WAYLAND) }
                            .onSuccess {
                                mode = SessionDisplayMode.WAYLAND
                                showDialog = false
                            }
                    }
                    Text(
                        "Applies to new terminal tabs, app launches, and desktop sessions. " +
                            "Open the Wayland preview before starting a Wayland desktop.",
                        modifier = Modifier.padding(top = 10.dp),
                        color = UdroidMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) { Text("Done") }
            },
        )
    }
}

@Composable
private fun WaylandOutputModeSetting() {
    val context = LocalContext.current
    val store = remember(context) { WaylandOutputModeStore(context) }
    var mode by remember { mutableStateOf(store.load()) }
    var showDialog by remember { mutableStateOf(false) }
    UdroidToolRow(
        icon = Icons.Rounded.DesktopWindows,
        title = "Wayland output scaling",
        subtitle =
            when (mode) {
                WaylandOutputMode.DESKTOP -> "Desktop (1×) · default"
                WaylandOutputMode.MOBILE -> "Mobile (match Android density)"
            },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = { Text("Wayland output scaling") },
            text = {
                Column {
                    SessionDisplayOption(
                        title = "Desktop",
                        subtitle = "1× desktop workspace · default",
                        selected = mode == WaylandOutputMode.DESKTOP,
                    ) {
                        runCatching { store.save(WaylandOutputMode.DESKTOP) }
                            .onSuccess {
                                mode = WaylandOutputMode.DESKTOP
                                showDialog = false
                            }
                    }
                    SessionDisplayOption(
                        title = "Mobile",
                        subtitle = "Match Android density with integer scaling",
                        selected = mode == WaylandOutputMode.MOBILE,
                    ) {
                        runCatching { store.save(WaylandOutputMode.MOBILE) }
                            .onSuccess {
                                mode = WaylandOutputMode.MOBILE
                                showDialog = false
                            }
                    }
                    Text(
                        "Applies to the embedded Wayland preview. Desktop keeps a 1× workspace " +
                            "for desktop apps; Mobile scales guest UI with Android density.",
                        modifier = Modifier.padding(top = 10.dp),
                        color = UdroidMuted,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) { Text("Done") }
            },
        )
    }
}

@Composable
private fun SessionDisplayOption(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onSelect)
                .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, color = UdroidMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun DisplayOwnerRow(snapshot: RuntimeSnapshot) {
    val desktop = snapshot.desktop
    val claimed = desktop.phase.isDisplayClaimed() && desktop.rootfsName != null
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            modifier = Modifier.size(8.dp),
            color = if (claimed) UdroidForest else UdroidStrongLine,
            shape = CircleShape,
        ) {}
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .padding(start = 10.dp),
        ) {
            Text(
                if (claimed) {
                    val display = desktop.displayNumber?.let { "Display :$it" } ?: "Wayland display"
                    "$display · ${desktop.environmentName}"
                } else {
                    "Display :0 · available"
                },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                if (claimed) desktop.message else "Ready to start a desktop",
                color = UdroidMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun DesktopEnvironmentRow(
    environment: DesktopEnvironment,
    selected: Boolean,
    running: Boolean,
    onSelect: () -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onSelect),
        color = if (selected) UdroidSoftGreen.copy(alpha = 0.42f) else Color.Transparent,
        border = BorderStroke(1.dp, if (selected) UdroidForest.copy(alpha = 0.35f) else UdroidLine),
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = onSelect,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(environment.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    "${environment.kind.desktopName} · ${compositorSummary(environment)}",
                    color = UdroidMuted,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (running) {
                UdroidStatusBadge(
                    label = "Running",
                    color = UdroidForest,
                    background = UdroidSoftGreen,
                )
            }
        }
    }
}

@Composable
private fun DesktopSettingsPanel(
    environment: DesktopEnvironment,
    configuration: DesktopConfiguration,
    desktopRunning: Boolean,
    onCompositingChanged: (Boolean) -> Unit,
    onTouchScaleChanged: (Boolean) -> Unit,
) {
    val compositorSupport = environment.kind.compositorSupport
    val compositorConfigurable =
        compositorSupport == DesktopCompositorSupport.CONFIGURABLE &&
            configuration.supportsCompositedDesktop
    val compositorChecked =
        when (compositorSupport) {
            DesktopCompositorSupport.REQUIRED -> true
            DesktopCompositorSupport.EXTERNAL_OR_NONE -> false
            DesktopCompositorSupport.UNKNOWN -> configuration.compositingEnabled
            DesktopCompositorSupport.CONFIGURABLE -> configuration.effectiveCompositingEnabled
        }
    Surface(
        color = Color.Transparent,
        border = BorderStroke(1.dp, UdroidLine),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column {
            SettingRow(
                title = "Desktop compositing",
                detail =
                    when (compositorSupport) {
                        DesktopCompositorSupport.CONFIGURABLE ->
                            if (configuration.supportsCompositedDesktop) {
                                "Turn off for lower latency, or turn on for effects and transparency." +
                                    if (desktopRunning) " Restart the desktop to apply." else ""
                            } else {
                                "Compatibility-mode VirGL requires compositing off. " +
                                    "Use multi-client mode only with a matching patched Mesa."
                            }
                        DesktopCompositorSupport.REQUIRED ->
                            "${environment.kind.desktopName} requires compositing"
                        DesktopCompositorSupport.EXTERNAL_OR_NONE ->
                            "${environment.kind.desktopName} has no standard compositing switch"
                        DesktopCompositorSupport.UNKNOWN ->
                            "Compositing can’t be changed for this desktop"
                    },
                checked = compositorChecked,
                enabled = compositorConfigurable,
                onCheckedChange = onCompositingChanged,
            )
            HorizontalDivider(color = UdroidLine)
            SettingRow(
                title = "Touch-sized interface",
                detail =
                    "Make desktop controls and the cursor easier to use on a phone." +
                        if (desktopRunning) " Restart the desktop to apply." else "",
                checked = configuration.touchScaleEnabled,
                enabled = true,
                onCheckedChange = onTouchScaleChanged,
            )
        }
    }
}

@Composable
private fun GraphicsProfileSelector(
    selected: DesktopGraphicsProfile,
    virglServerMode: VirglServerMode = VirglServerMode.AUTOMATIC,
    support: Map<DesktopGraphicsProfile, GraphicsProfileSupport>,
    runtimeRunning: Boolean,
    desktopRunning: Boolean,
    onSelected: (DesktopGraphicsProfile) -> Unit,
    onVirglServerModeSelected: (VirglServerMode) -> Unit,
) {
    Column(modifier = Modifier.padding(vertical = 8.dp)) {
        Text(
            "Graphics driver",
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            color = UdroidInk,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            when {
                runtimeRunning && desktopRunning ->
                    "New apps use this choice. Restart Linux for the terminal and restart " +
                        "the desktop for the current desktop session."
                runtimeRunning ->
                    "New apps use this choice. Restart Linux to update the terminal."
                desktopRunning ->
                    "New apps use this choice. Restart the desktop to update it."
                else -> "New terminal, app, and desktop launches use this choice."
            },
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            color = UdroidMuted,
            style = MaterialTheme.typography.bodySmall,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.STANDARD,
            title = "Automatic",
            detail = "Use the distribution’s default graphics driver.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.SOFTWARE,
            title = "Software",
            detail = "Use Mesa llvmpipe on the CPU.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.ZINK,
            title = "Zink",
            detail = "Use OpenGL over a working Vulkan driver installed inside Linux.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.VIRGL,
            title = "VirGL",
            detail = "Use Android OpenGL ES with a current Mesa virpipe driver inside Linux.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.VIRGL_ANGLE,
            title = "VirGL + ANGLE",
            detail =
                "Use VirGL through ANGLE and Android Vulkan with a current Mesa " +
                    "virpipe driver inside Linux.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.VENUS_EXPERIMENTAL,
            title = "Venus (experimental)",
            detail =
                "Accelerate Vulkan apps through Android’s driver. OpenGL stays on software " +
                    "rendering; X11 presentation uses Mesa’s copy path. Zink profile results " +
                    "appear in Device compatibility after starting a desktop.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        GraphicsProfileOption(
            profile = DesktopGraphicsProfile.MALI_SPHAL_EXPERIMENTAL,
            title = "Mali SPHAL (experimental)",
            detail = "Use the device's Mali driver for Linux GL, GLES, and Vulkan apps. " +
                "Requires a compatible arm64 glibc system; apps may still fail or render incorrectly.",
            selected = selected,
            support = support,
            onSelected = onSelected,
        )
        if ((selected == DesktopGraphicsProfile.VIRGL ||
                selected == DesktopGraphicsProfile.VIRGL_ANGLE) &&
            support[selected]?.available == true
        ) {
            HorizontalDivider(color = UdroidLine)
            Text(
                "VirGL server mode",
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                color = UdroidInk,
                style = MaterialTheme.typography.titleSmall,
            )
            GraphicsProfileRow(
                title = "Automatic",
                detail = "Use the compatible mode for distribution Mesa packages.",
                selected = virglServerMode == VirglServerMode.AUTOMATIC,
                enabled = true,
                onClick = { onVirglServerModeSelected(VirglServerMode.AUTOMATIC) },
            )
            GraphicsProfileRow(
                title = "Compatibility",
                detail = "Stable protocol for Ubuntu, Debian, Arch, and similar guests.",
                selected = virglServerMode == VirglServerMode.COMPATIBILITY,
                enabled = true,
                onClick = { onVirglServerModeSelected(VirglServerMode.COMPATIBILITY) },
            )
            GraphicsProfileRow(
                title = "Multi-client",
                detail = "Protocol 3 for patched Mesa; supports concurrent GL clients.",
                selected = virglServerMode == VirglServerMode.MULTI_CLIENT,
                enabled = true,
                onClick = { onVirglServerModeSelected(VirglServerMode.MULTI_CLIENT) },
            )
        }
        if (GFXSTREAM_PROFILE_ENABLED) {
            GraphicsProfileOption(
                profile = DesktopGraphicsProfile.GFXSTREAM_EXPERIMENTAL,
                title = "gfxstream (experimental)",
                detail = "Use Android’s Vulkan driver.",
                selected = selected,
                support = support,
                onSelected = onSelected,
            )
        }
    }
}

@Composable
private fun GraphicsProfileOption(
    profile: DesktopGraphicsProfile,
    title: String,
    detail: String,
    selected: DesktopGraphicsProfile,
    support: Map<DesktopGraphicsProfile, GraphicsProfileSupport>,
    onSelected: (DesktopGraphicsProfile) -> Unit,
) {
    val profileSupport = support[profile] ?: GraphicsProfileSupport(false, "Compatibility unknown")
    if (!profileSupport.available && selected != profile) return
    GraphicsProfileRow(
        title = title,
        detail = profileSupport.reason ?: detail,
        selected = selected == profile,
        enabled = profileSupport.available,
        onClick = { onSelected(profile) },
    )
}

@Composable
private fun GraphicsProfileRow(
    title: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    ListItem(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            RadioButton(
                selected = selected,
                enabled = enabled,
                onClick = null,
            )
        },
        headlineContent = {
            Text(
                title,
                color = if (enabled) UdroidInk else UdroidMuted,
                style = MaterialTheme.typography.titleMedium,
            )
        },
        supportingContent = {
            Text(
                detail,
                color = UdroidMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        },
    )
}

@Composable
private fun SettingRow(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    ListItem(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { onCheckedChange(!checked) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = {
            Text(
                title,
                color = if (enabled) UdroidInk else UdroidMuted,
                style = MaterialTheme.typography.titleMedium,
            )
        },
        supportingContent = {
            Text(
                detail,
                color = UdroidMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        },
        trailingContent = {
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onCheckedChange,
            )
        },
    )
}

@Composable
private fun FactRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = UdroidMuted,
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.weight(1f))
        Text(
            value,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun compositorSummary(environment: DesktopEnvironment): String =
    when (environment.kind.compositorSupport) {
        DesktopCompositorSupport.CONFIGURABLE -> "compositor can be managed"
        DesktopCompositorSupport.REQUIRED -> "compositor required"
        DesktopCompositorSupport.EXTERNAL_OR_NONE -> "external or no compositor"
        DesktopCompositorSupport.UNKNOWN -> "compositor unknown"
    }

private fun distributionFrom(rootfsName: String): LinuxDistribution {
    val normalized = rootfsName.lowercase()
    return when {
        "debian" in normalized || "trixie" in normalized -> LinuxDistribution.DEBIAN
        "arch" in normalized -> LinuxDistribution.ARCH
        "alpine" in normalized -> LinuxDistribution.ALPINE
        "void" in normalized -> LinuxDistribution.VOID
        listOf("ubuntu", "focal", "jammy", "noble", "oracular", "plucky", "questing", "resolute")
            .any(normalized::contains) -> LinuxDistribution.UBUNTU
        else -> LinuxDistribution.UNKNOWN
    }
}

internal fun DesktopSessionPhase.isDisplayClaimed(): Boolean =
    this == DesktopSessionPhase.STARTING ||
        this == DesktopSessionPhase.RUNNING ||
        this == DesktopSessionPhase.STOPPING

private fun systemTitle(rootfsName: String): String =
    rootfsName
        .replace('-', ' ')
        .replace('_', ' ')
        .split(' ')
        .filter(String::isNotBlank)
        .joinToString(" ") { token -> token.replaceFirstChar(Char::titlecase) }
