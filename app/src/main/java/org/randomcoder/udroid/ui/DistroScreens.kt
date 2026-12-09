package org.randomcoder.udroid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.randomcoder.udroid.catalog.DistroCatalogState
import org.randomcoder.udroid.catalog.DistroVariant
import org.randomcoder.udroid.catalog.LinuxDistribution
import org.randomcoder.udroid.install.InstallProgress
import org.randomcoder.udroid.install.InstallStage
import org.randomcoder.udroid.install.InstallerWorkRequest
import org.randomcoder.udroid.install.OciInstallationSelection
import org.randomcoder.udroid.oci.OciHubRepository
import org.randomcoder.udroid.oci.OciHubTagPlatform
import org.randomcoder.udroid.oci.OciHubTagsState
import org.randomcoder.udroid.oci.OciPlatform
import org.randomcoder.udroid.runtime.InstalledRootfs
import org.randomcoder.udroid.runtime.PROOT_DEFAULT_MOUNTS
import org.randomcoder.udroid.runtime.ProotMountProfile
import org.randomcoder.udroid.runtime.ProotMountProfileStore
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun DistroCataloguePage(
    state: DistroCatalogState,
    installedRootfses: List<InstalledRootfs>,
    activeRootfsName: String?,
    installProgress: InstallProgress?,
    onRetry: () -> Unit,
    onPreviewInstall: (DistroVariant) -> Unit,
    onOpenInstalledSystem: (String) -> Unit,
    onOpenInstallation: (String) -> Unit,
    onOpenRootfsTerminal: (String) -> Unit,
    onOpenRootfsApps: (String) -> Unit,
    onOpenRootfsDisplay: (String) -> Unit,
) {
    when (state) {
        DistroCatalogState.Loading ->
            StatusPane {
                SystemStateCard(
                    loading = true,
                    title = "Loading Linux systems",
                    detail = "Reading uDroid and proot-distro sources",
                )
            }

        is DistroCatalogState.Failed ->
            StatusPane {
                SystemStateCard(
                    icon = Icons.Rounded.ErrorOutline,
                    title = "Couldn’t load Linux systems",
                    detail = state.message,
                    actionLabel = "Try again",
                    onAction = onRetry,
                )
            }

        is DistroCatalogState.Ready -> {
            val catalogue = state.catalog
            val installedNames =
                remember(installedRootfses) {
                    installedRootfses.mapTo(mutableSetOf(), InstalledRootfs::name)
                }
            val variantsByName =
                remember(catalogue.variants) {
                    catalogue.variants.associateBy(DistroVariant::internalName)
                }
            val activeInstallation =
                installProgress?.takeUnless { it.installationName in installedNames }
            val availableVariants =
                remember(catalogue.variants, installedNames, activeInstallation) {
                    catalogue.variants
                        .filterNot {
                            it.internalName in installedNames ||
                                it.internalName == activeInstallation?.installationName
                        }.sortedWith(
                            compareByDescending<DistroVariant>(DistroVariant::recommended)
                                .thenBy { it.releaseName.lowercase() },
                        )
                }
            var searchQuery by remember(catalogue.architecture) { mutableStateOf("") }
            val terms = searchTerms(searchQuery)
            fun matches(vararg fields: String?): Boolean {
                if (terms.isEmpty()) return true
                val searchable = fields.filterNotNull().joinToString(" ").lowercase(Locale.US)
                return terms.all(searchable::contains)
            }
            val visibleInstalled = installedRootfses.filter { rootfs ->
                matches(rootfs.name, variantsByName[rootfs.name]?.searchableText)
            }
            val visibleVariants = availableVariants.filter { distro ->
                matches(distro.searchableText)
            }
            val installationVisible =
                activeInstallation?.takeIf { progress ->
                    matches(progress.displayName, progress.installationName, progress.sourceIdentity)
                }
            val visibleCount =
                visibleInstalled.size +
                    visibleVariants.size +
                    if (installationVisible == null) 0 else 1

            LazyColumn(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "header") {
                    UdroidPageHeader(
                        title = "Linux systems",
                        subtitle =
                            if (installedRootfses.isEmpty()) {
                                "${availableVariants.size} compatible systems"
                            } else {
                                "${installedRootfses.size} installed · ${availableVariants.size} available"
                            },
                        modifier = Modifier.padding(top = 18.dp, bottom = 2.dp),
                    )
                }

                item(key = "search") {
                    UdroidSearchField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = "Search Linux systems",
                    )
                }

                if (visibleCount == 0) {
                    item(key = "empty") {
                        SystemStateCard(
                            icon = Icons.Rounded.Search,
                            title = "No systems found",
                            detail = "Search by distribution, release, desktop, or architecture",
                        )
                    }
                }

                installationVisible?.let { progress ->
                    item(key = "installing-header") {
                        SectionHeader("Installing")
                    }
                    item(key = "install:${progress.operationId}") {
                        InstallationCard(
                            progress = progress,
                            onSelect = { onOpenInstallation(progress.installationName) },
                        )
                    }
                }

                if (visibleInstalled.isNotEmpty()) {
                    item(key = "installed-header") {
                        SectionHeader("Installed", visibleInstalled.size)
                    }
                    items(
                        items = visibleInstalled,
                        key = { "installed:${it.name}" },
                        contentType = { "installed-distro-card" },
                    ) { rootfs ->
                        val distro = variantsByName[rootfs.name]
                        val active = rootfs.name == activeRootfsName
                        SystemCard(
                            mark = {
                                DistroMark(
                                    distribution = distro?.distribution ?: LinuxDistribution.UNKNOWN,
                                    size = 44,
                                )
                            },
                            title = distro?.releaseName ?: rootfs.name,
                            metadata =
                                distro?.let {
                                    listOf(it.experienceName, it.architecture, it.sourceName)
                                        .joinToString(" · ")
                                } ?: "Installed Linux system",
                            badge = {
                                SystemStatusBadge(
                                    label = if (active) "Active" else "Installed",
                                    tone = if (active) SystemBadgeTone.ACTIVE else SystemBadgeTone.INSTALLED,
                                )
                            },
                            accent = active,
                            trailingLabel = "Open",
                            onClick = { onOpenInstalledSystem(rootfs.name) },
                            actions =
                                listOf(
                                    SystemQuickAction(Icons.Rounded.Terminal, "Terminal") {
                                        onOpenRootfsTerminal(rootfs.name)
                                    },
                                    SystemQuickAction(Icons.Rounded.Apps, "Apps") {
                                        onOpenRootfsApps(rootfs.name)
                                    },
                                    SystemQuickAction(Icons.Rounded.DesktopWindows, "Display") {
                                        onOpenRootfsDisplay(rootfs.name)
                                    },
                                ),
                        )
                    }
                } else if (installedRootfses.isEmpty() && searchQuery.isBlank() && activeInstallation == null) {
                    item(key = "no-installed") {
                        SystemStateCard(
                            icon = Icons.Rounded.Storage,
                            title = "Nothing installed yet",
                            detail = "Install a system below to open a terminal, apps, and a desktop.",
                        )
                    }
                }

                if (visibleVariants.isNotEmpty()) {
                    item(key = "available-header") {
                        SectionHeader("Available", visibleVariants.size)
                    }
                    items(
                        items = visibleVariants,
                        key = { it.id },
                        contentType = { "distro-card" },
                    ) { distro ->
                        SystemCard(
                            mark = { DistroMark(distribution = distro.distribution, size = 44) },
                            title = distro.releaseName,
                            metadata =
                                listOf(distro.experienceName, distro.architecture, distro.sourceName)
                                    .joinToString(" · "),
                            badge =
                                if (distro.recommended) {
                                    { SystemStatusBadge("Recommended", SystemBadgeTone.RECOMMENDED) }
                                } else {
                                    null
                                },
                            onClick = { onPreviewInstall(distro) },
                        )
                    }
                }

                item { Spacer(Modifier.height(28.dp)) }
            }
        }
    }
}

private enum class SystemBadgeTone {
    ACTIVE,
    INSTALLED,
    RECOMMENDED,
}

private data class SystemQuickAction(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
)

@Composable
private fun SystemStatusBadge(
    label: String,
    tone: SystemBadgeTone,
) {
    val (foreground, background) =
        when (tone) {
            SystemBadgeTone.ACTIVE -> UdroidForest to UdroidSoftGreen
            SystemBadgeTone.INSTALLED ->
                MaterialTheme.colorScheme.onSurfaceVariant to
                    MaterialTheme.colorScheme.surfaceContainerHighest
            SystemBadgeTone.RECOMMENDED -> UdroidUbuntu to UdroidWarm
        }
    UdroidStatusBadge(label = label, color = foreground, background = background)
}

@Composable
private fun StatusPane(content: @Composable () -> Unit) {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UdroidSectionLabel(text = title)
        if (count != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                count.toString(),
                color = UdroidMuted,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun UdroidSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    clearDescription: String = "Clear search",
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text(placeholder) },
        leadingIcon = {
            Icon(Icons.Rounded.Search, contentDescription = null)
        },
        trailingIcon =
            if (value.isBlank()) {
                null
            } else {
                {
                    IconButton(onClick = { onValueChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = clearDescription)
                    }
                }
            },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
private fun CatalogueBackRow(
    label: String,
    onBack: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .padding(top = 6.dp)
                .clip(MaterialTheme.shapes.small)
                .clickable(onClick = onBack)
                .padding(vertical = 8.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
            contentDescription = null,
            tint = UdroidForest,
        )
        Spacer(Modifier.width(6.dp))
        Text(label, color = UdroidForest, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun SystemCard(
    title: String,
    metadata: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    mark: (@Composable () -> Unit)? = null,
    badge: (@Composable () -> Unit)? = null,
    trailingLabel: String? = null,
    accent: Boolean = false,
    progress: Float? = null,
    actions: List<SystemQuickAction> = emptyList(),
) {
    OutlinedCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors =
            CardDefaults.outlinedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        border =
            if (accent) {
                BorderStroke(1.dp, UdroidForest.copy(alpha = 0.5f))
            } else {
                CardDefaults.outlinedCardBorder()
            },
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = mark,
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    badge?.let {
                        Spacer(Modifier.width(8.dp))
                        it()
                    }
                }
            },
            supportingContent = {
                Text(
                    metadata,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    trailingLabel?.let {
                        Text(it, color = UdroidForest, style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.width(2.dp))
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = if (trailingLabel != null) UdroidForest else UdroidFaint,
                    )
                }
            },
        )
        progress?.let { value ->
            LinearProgressIndicator(
                progress = { value },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            )
        }
        if (actions.isNotEmpty()) {
            HorizontalDivider(color = UdroidLine)
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                actions.forEach { action ->
                    TextButton(
                        modifier = Modifier.weight(1f),
                        onClick = action.onClick,
                    ) {
                        Icon(
                            imageVector = action.icon,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            action.label,
                            modifier = Modifier.padding(start = 6.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemStateCard(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    loading: Boolean = false,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, UdroidLine),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            } else if (icon != null) {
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
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(
                    detail,
                    color = UdroidMuted,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            actionLabel?.let {
                Spacer(Modifier.width(8.dp))
                Button(onClick = onAction) {
                    Text(it)
                }
            }
        }
    }
}

@Composable
private fun InstallationCard(
    progress: InstallProgress,
    onSelect: () -> Unit,
) {
    SystemCard(
        mark = {
            progress.distribution?.let { DistroMark(distribution = it, size = 44) }
                ?: OciGlyph(size = 44)
        },
        title = progress.displayName,
        metadata = "${progress.stage.normalTitle} · ${progress.percentage}%",
        badge = {
            SystemStatusBadge(
                label = if (progress.stage == InstallStage.READY) "Ready" else "Installing",
                tone = SystemBadgeTone.ACTIVE,
            )
        },
        trailingLabel = "Review",
        progress = progress.overallProgress,
        onClick = onSelect,
    )
}

@Composable
private fun OciGlyph(size: Int) {
    Surface(
        modifier = Modifier.size(size.dp),
        color = UdroidWarm,
        shape = MaterialTheme.shapes.medium,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                "OCI",
                color = UdroidForest,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun OciTagCataloguePage(
    repository: OciHubRepository,
    state: OciHubTagsState,
    installedRootfses: List<InstalledRootfs>,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onSelectTag: (OciHubTagPlatform) -> Unit,
) {
    BackHandler(onBack = onBack)
    val title = OciInstallationSelection.displayName(repository)
    val installedNames =
        remember(installedRootfses) {
            installedRootfses.mapTo(mutableSetOf(), InstalledRootfs::name)
        }
    var searchQuery by remember(repository.name) { mutableStateOf("") }
    val readyTags = (state as? OciHubTagsState.Ready)?.snapshot?.tags.orEmpty()
    val visibleTags by
        remember(readyTags, searchQuery) {
            derivedStateOf {
                val terms = searchTerms(searchQuery)
                if (terms.isEmpty()) {
                    readyTags
                } else {
                    readyTags.filter { tag ->
                        val searchable =
                            listOf(
                                tag.tag,
                                tag.platform.os,
                                tag.platform.architecture,
                                tag.platform.variant.orEmpty(),
                            ).joinToString(" ").lowercase(Locale.US)
                        terms.all(searchable::contains)
                    }
                }
            }
        }

    LazyColumn(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "back") {
            CatalogueBackRow(label = "Linux systems", onBack = onBack)
        }
        item(key = "header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OciRepositoryMark(repository)
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Choose a version that works on this device",
                        color = UdroidMuted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        when (state) {
            OciHubTagsState.Idle,
            OciHubTagsState.Loading,
            -> {
                item(key = "loading") {
                    SystemStateCard(
                        loading = true,
                        title = "Finding compatible versions",
                        detail = "Checking which versions work on this device",
                    )
                }
            }

            is OciHubTagsState.Failed -> {
                item(key = "failed") {
                    SystemStateCard(
                        icon = Icons.Rounded.ErrorOutline,
                        title = "Couldn’t load versions",
                        detail = state.message,
                        actionLabel = "Try again",
                        onAction = onRetry,
                    )
                }
            }

            is OciHubTagsState.Ready -> {
                item(key = "tag-search") {
                    UdroidSearchField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = "Search versions",
                        clearDescription = "Clear version search",
                    )
                }
                item(key = "tag-count") {
                    SectionHeader("Compatible versions", visibleTags.size)
                }
                if (visibleTags.isEmpty()) {
                    item(key = "empty-tags") {
                        SystemStateCard(
                            icon = Icons.Rounded.Search,
                            title = "No matching version",
                            detail = "Search by release number or name",
                        )
                    }
                } else {
                    items(
                        items = visibleTags,
                        key = { it.tag },
                        contentType = { "oci-tag-card" },
                    ) { tag ->
                        val installationName =
                            OciInstallationSelection.installationName(
                                repository.name,
                                tag.tag,
                            )
                        OciTagCard(
                            tag = tag,
                            installed = installationName in installedNames,
                            onSelect = { onSelectTag(tag) },
                        )
                    }
                }
            }
        }
        item { Spacer(Modifier.height(28.dp)) }
    }
}

@Composable
private fun OciTagCard(
    tag: OciHubTagPlatform,
    installed: Boolean,
    onSelect: () -> Unit,
) {
    SystemCard(
        title = tag.tag,
        metadata = "${formatCompactBytes(tag.compressedBytes)} · ${tag.platform.displayLabel()}",
        badge =
            if (installed) {
                { SystemStatusBadge("Installed", SystemBadgeTone.INSTALLED) }
            } else {
                null
            },
        trailingLabel = if (installed) "Open" else null,
        onClick = onSelect,
    )
}

@Composable
private fun OciRepositoryMark(repository: OciHubRepository) {
    val distribution =
        when (repository.name) {
            "ubuntu" -> LinuxDistribution.UBUNTU
            "debian" -> LinuxDistribution.DEBIAN
            "alpine" -> LinuxDistribution.ALPINE
            "archlinux" -> LinuxDistribution.ARCH
            else -> null
        }
    if (distribution != null) {
        DistroMark(distribution = distribution, size = 44)
    } else {
        Surface(
            modifier = Modifier.size(44.dp),
            color = UdroidWarm,
            shape = MaterialTheme.shapes.medium,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    repository.name.take(2).uppercase(Locale.US),
                    color = UdroidForest,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

private fun searchTerms(query: String): List<String> =
    query
        .trim()
        .lowercase(Locale.US)
        .split(Regex("\\s+"))
        .filter(String::isNotBlank)

private fun OciPlatform.displayArchitecture(): String =
    when (architecture) {
        "arm64" -> "aarch64"
        "arm" -> "armhf"
        else -> architecture
    }

private fun OciPlatform.displayLabel(): String =
    listOfNotNull(os, displayArchitecture(), variant).joinToString("/")

internal fun formatCompactBytes(bytes: Long): String =
    when {
        bytes >= 1024L * 1024L * 1024L ->
            String.format(Locale.US, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L ->
            String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes B"
    }

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun InstallExperiencePage(
    progress: InstallProgress,
    showTerminal: Boolean,
    onToggleTerminal: () -> Unit,
    onBack: () -> Unit,
    onOpenTerminal: () -> Unit,
    onStartDownload: () -> Unit,
    onPauseDownload: () -> Unit,
    onRetryDownload: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val mountProfileStore = remember(context) { ProotMountProfileStore(context) }
    val scope = rememberCoroutineScope()
    var showMountProfile by remember(progress.installationName) { mutableStateOf(false) }
    var mountProfile by remember(progress.installationName) {
        mutableStateOf(
            runCatching { mountProfileStore.load(progress.installationName) }
                .getOrDefault(ProotMountProfile()),
        )
    }
    var mountProfileMessage by remember(progress.installationName) {
        mutableStateOf<String?>(null)
    }
    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!progress.cancellable) {
                item {
                    Spacer(Modifier.height(2.dp))
                    TextButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = null,
                        )
                        Text(
                            if (progress.stage == InstallStage.COMPLETE) {
                                "Workspace"
                            } else if (progress.work is InstallerWorkRequest.Oci) {
                                "Versions"
                            } else {
                                "Linux systems"
                            },
                        )
                    }
                }
            } else {
                item { Spacer(Modifier.height(10.dp)) }
            }

            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    progress.distribution?.let { distribution ->
                        DistroMark(distribution = distribution, size = 48)
                    } ?: Surface(
                        modifier = Modifier.size(48.dp),
                        color = UdroidWarm,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                "OCI",
                                color = UdroidForest,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    Column(modifier = Modifier.padding(start = 12.dp)) {
                        Text(
                            progress.displayName,
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            "${progress.experienceName} · ${progress.architecture}",
                            color = UdroidMuted,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Download size", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            when {
                                progress.totalBytes > 0L -> formatCompactBytes(progress.totalBytes)
                                progress.totalBytes == 0L -> "Unavailable"
                                else -> "Checking…"
                            },
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            if (progress.previewOnly) {
                item {
                    Surface(
                        color = UdroidWarm,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Row(
                            modifier =
                                Modifier.padding(
                                    horizontal = 12.dp,
                                    vertical = 9.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Preview",
                                color = UdroidUbuntu,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(
                                "  Nothing will be downloaded",
                                color = UdroidInk,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            item {
                val enabledDefaults =
                    PROOT_DEFAULT_MOUNTS.count { mountProfile.isDefaultEnabled(it.id) }
                val enabledCustom = mountProfile.customMounts.count { it.enabled }
                OutlinedCard(
                    onClick = { showMountProfile = true },
                    enabled = !progress.cancellable,
                    modifier = Modifier.fillMaxWidth(),
                    colors =
                        CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = {
                            Surface(
                                modifier = Modifier.size(40.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = MaterialTheme.shapes.medium,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Settings,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                        },
                        headlineContent = {
                            Text("File access", style = MaterialTheme.typography.titleMedium)
                        },
                        supportingContent = {
                            Text(
                                mountProfileMessage
                                    ?: "$enabledDefaults default mounts · $enabledCustom custom",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (progress.cancellable) "Locked" else "Configure",
                                    color = MaterialTheme.colorScheme.secondary,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                if (!progress.cancellable) {
                                    Spacer(Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.Rounded.ChevronRight,
                                        contentDescription = null,
                                    )
                                }
                            }
                        },
                    )
                }
            }

            item {
                val containerColor =
                    when (progress.stage) {
                        InstallStage.COMPLETE -> MaterialTheme.colorScheme.secondaryContainer
                        InstallStage.FAILED -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                val contentColor =
                    when (progress.stage) {
                        InstallStage.COMPLETE -> MaterialTheme.colorScheme.onSecondaryContainer
                        InstallStage.FAILED -> MaterialTheme.colorScheme.onErrorContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                Card(
                    colors =
                        CardDefaults.cardColors(
                            containerColor = containerColor,
                            contentColor = contentColor,
                        ),
                    shape = MaterialTheme.shapes.extraLarge,
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    progress.stage.stepLabel,
                                    color = contentColor.copy(alpha = 0.72f),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Spacer(Modifier.height(5.dp))
                                Text(
                                    progress.stage.normalTitle,
                                    style = MaterialTheme.typography.headlineSmall,
                                )
                            }
                            if (progress.stage == InstallStage.COMPLETE) {
                                Spacer(Modifier.size(16.dp))
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Installation complete",
                                    modifier = Modifier.size(48.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Spacer(Modifier.height(20.dp))
                        InstallStageTimeline(progress)
                        Spacer(Modifier.height(18.dp))
                        Text(
                            progress.stage.normalSubtitle,
                            color = contentColor.copy(alpha = 0.78f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (progress.stage != InstallStage.COMPLETE) {
                            Spacer(Modifier.height(5.dp))
                            Text(
                                progress.currentDetail,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }

            item {
                when {
                    progress.stage == InstallStage.READY -> {
                        Button(
                            onClick = onStartDownload,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Download image")
                        }
                    }

                    progress.cancellable -> {
                        OutlinedButton(
                            onClick = onPauseDownload,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Pause installation")
                        }
                    }

                    progress.stage == InstallStage.PAUSED -> {
                        Button(
                            onClick = onRetryDownload,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Resume installation")
                        }
                    }

                    progress.stage == InstallStage.FAILED -> {
                        Button(
                            onClick = onRetryDownload,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Try again")
                        }
                    }

                    progress.stage == InstallStage.ARCHIVE_READY -> {
                        Button(
                            onClick = onRetryDownload,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Install verified image")
                        }
                    }

                    progress.stage == InstallStage.COMPLETE -> {
                        Button(
                            onClick = onOpenTerminal,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Open terminal")
                        }
                    }
                }
            }

            item {
                OutlinedButton(
                    onClick = onToggleTerminal,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text("View install log")
                }
            }

            if (
                progress.cancellable ||
                progress.stage == InstallStage.PAUSED ||
                progress.stage == InstallStage.ARCHIVE_READY
            ) item {
                Text(
                    when {
                        progress.cancellable ->
                            "You can leave this screen while installation continues"
                        progress.stage == InstallStage.PAUSED ->
                            "Your download is saved and ready to resume"
                        progress.stage == InstallStage.ARCHIVE_READY ->
                            "The verified image is saved while installation continues"
                        else -> ""
                    },
                    color = UdroidMuted,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(24.dp))
            }
        }

        if (showTerminal) {
            val logListState = rememberLazyListState()
            LaunchedEffect(progress.terminalLines.size) {
                logListState.scrollToItem(progress.terminalLines.size)
            }
            ModalBottomSheet(
                onDismissRequest = onToggleTerminal,
                containerColor = UdroidTerminal,
                contentColor = UdroidTerminalText,
                dragHandle = {
                    BottomSheetDefaults.DragHandle(color = UdroidTerminalMuted)
                },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.72f),
            ) {
                Column {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 20.dp, end = 8.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            modifier = Modifier.size(40.dp),
                            color = UdroidTerminalRaised,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Terminal,
                                    contentDescription = null,
                                    tint = UdroidTerminalGreen,
                                )
                            }
                        }
                        Column(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .padding(horizontal = 12.dp),
                        ) {
                            Text(
                                "Install log",
                                color = UdroidTerminalText,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                "${progress.stage.normalTitle}  •  ${progress.sourceIdentity}",
                                color = UdroidTerminalMuted,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = onToggleTerminal) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close install log",
                                tint = UdroidTerminalMuted,
                            )
                        }
                    }
                    HorizontalDivider(color = UdroidTerminalLine)
                    SelectionContainer(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            state = logListState,
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            items(progress.terminalLines) { line ->
                                val isSuccess =
                                    line.startsWith("[ok]") ||
                                        line.startsWith("[complete]") ||
                                        line.startsWith("[ready]")
                                val isFailure =
                                    line.startsWith("[error]") || line.startsWith("[failed]")
                                Text(
                                    line,
                                    color =
                                        when {
                                            isSuccess -> UdroidTerminalGreen
                                            isFailure -> Color(0xFFFFB4AB)
                                            else -> UdroidTerminalText
                                        },
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            item {
                                Text(
                                    "▌",
                                    color = UdroidTerminalGreen,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showMountProfile) {
            ProotMountProfileDialog(
                systemName = progress.displayName,
                initialProfile = mountProfile,
                onDismiss = { showMountProfile = false },
                onSave = { profile ->
                    scope.launch {
                        val saved =
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    mountProfileStore.save(progress.installationName, profile)
                                }
                            }
                        saved.fold(
                            onSuccess = {
                                mountProfile = it
                                mountProfileMessage = "Profile saved for this distro."
                                showMountProfile = false
                            },
                            onFailure = {
                                mountProfileMessage =
                                    it.message ?: "The mount profile could not be saved"
                            },
                        )
                    }
                },
            )
        }
    }
}

private val InstallStage.stepLabel: String
    get() {
        val index =
            when (this) {
                InstallStage.READY -> 0
                InstallStage.CHECKING -> 1
                InstallStage.DOWNLOADING -> 2
                InstallStage.VERIFYING -> 3
                InstallStage.ARCHIVE_READY -> 3
                InstallStage.EXTRACTING -> 4
                InstallStage.CONFIGURING, InstallStage.COMPLETE -> 5
                InstallStage.FAILED -> 0
                InstallStage.PAUSED -> 0
            }
        return when (this) {
            InstallStage.READY -> "Ready"
            InstallStage.ARCHIVE_READY -> "Step 3 of 5"
            InstallStage.COMPLETE -> "5 steps complete"
            InstallStage.PAUSED -> "Paused"
            InstallStage.FAILED -> "Needs attention"
            else -> "Step $index of 5"
        }
    }

@Composable
private fun InstallStageTimeline(progress: InstallProgress) {
    val stages =
        listOf(
            InstallStage.CHECKING to "Check device",
            InstallStage.DOWNLOADING to "Download image",
            InstallStage.VERIFYING to "Verify download",
            InstallStage.EXTRACTING to "Install files",
            InstallStage.CONFIGURING to "Set up Linux",
        )
    val currentIndex =
        when (progress.stage) {
            InstallStage.COMPLETE -> stages.lastIndex
            InstallStage.ARCHIVE_READY -> stages.indexOfFirst { it.first == InstallStage.VERIFYING }
            InstallStage.READY -> -1
            InstallStage.PAUSED, InstallStage.FAILED ->
                when {
                    progress.overallProgress >= InstallStage.CONFIGURING.startFraction ->
                        stages.indexOfFirst { it.first == InstallStage.CONFIGURING }
                    progress.overallProgress >= InstallStage.EXTRACTING.startFraction ->
                        stages.indexOfFirst { it.first == InstallStage.EXTRACTING }
                    progress.overallProgress >= InstallStage.VERIFYING.startFraction ->
                        stages.indexOfFirst { it.first == InstallStage.VERIFYING }
                    progress.overallProgress >= InstallStage.DOWNLOADING.startFraction ->
                        stages.indexOfFirst { it.first == InstallStage.DOWNLOADING }
                    else -> stages.indexOfFirst { it.first == InstallStage.CHECKING }
                }
            else -> stages.indexOfFirst { it.first == progress.stage }
        }

    Column {
        stages.forEachIndexed { index, (stage, label) ->
            val segmentProgress =
                when {
                    progress.stage == InstallStage.COMPLETE || index < currentIndex -> 1f
                    index > currentIndex || currentIndex < 0 -> 0f
                    progress.stage == InstallStage.ARCHIVE_READY -> 1f
                    progress.stage == InstallStage.PAUSED || progress.stage == InstallStage.FAILED -> {
                        ((progress.overallProgress - stage.startFraction) / stage.weight)
                            .coerceIn(0f, 1f)
                    }
                    else -> progress.stageProgress.coerceIn(0f, 1f)
                }
            val completed = progress.stage == InstallStage.COMPLETE || index < currentIndex
            val current = index == currentIndex && progress.stage != InstallStage.COMPLETE
            val determinate =
                when {
                    progress.stage == InstallStage.PAUSED || progress.stage == InstallStage.FAILED -> true
                    stage == InstallStage.CHECKING -> false
                    stage == InstallStage.CONFIGURING || stage == InstallStage.ARCHIVE_READY -> true
                    else -> progress.totalBytes > 0L
                }
            Row(
                verticalAlignment = Alignment.Top,
            ) {
                Surface(
                    modifier = Modifier.size(24.dp),
                    color =
                        if (completed || current) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor =
                        if (completed || current) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    border =
                        if (completed || current) null
                        else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = CircleShape,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (completed) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "$label complete",
                                modifier = Modifier.size(15.dp),
                            )
                        } else {
                            Text(
                                "${index + 1}",
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            label,
                            color =
                                if (current) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (current && determinate) {
                            Text(
                                "${(segmentProgress * 100f).toInt()}%",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    if (current) {
                        Spacer(Modifier.height(7.dp))
                        if (determinate) {
                            LinearProgressIndicator(
                                progress = { segmentProgress },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.outlineVariant,
                                drawStopIndicator = {},
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.outlineVariant,
                            )
                        }
                    }
                }
            }
            if (index < stages.lastIndex) {
                Box(
                    modifier =
                        Modifier
                            .width(24.dp)
                            .height(18.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        modifier =
                            Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(
                                    if (index < currentIndex) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant,
                                ),
                    )
                }
            }
        }
    }
}
