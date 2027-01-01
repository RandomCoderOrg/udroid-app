package org.randomcoder.udroid.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import org.randomcoder.udroid.MainActivity
import org.randomcoder.udroid.UdroidApplication
import org.randomcoder.udroid.audio.AudioConfiguration
import org.randomcoder.udroid.audio.AudioConfigurationStore
import org.randomcoder.udroid.audio.AudioServerController
import org.randomcoder.udroid.audio.AudioSessionSnapshot
import org.randomcoder.udroid.gfxstream.GfxstreamHostController
import org.randomcoder.udroid.gfxstream.GfxstreamHostSnapshot
import org.randomcoder.udroid.gfxstream.GfxstreamProotLaunchProfile
import org.randomcoder.udroid.install.ProotRuntimeInstaller
import org.randomcoder.udroid.linuxapps.LinuxApplication
import org.randomcoder.udroid.virgl.VirglHostController
import org.randomcoder.udroid.virgl.VirglHostBackend
import org.randomcoder.udroid.virgl.VirglHostSnapshot
import org.randomcoder.udroid.virgl.VirglProotLaunchProfile
import org.randomcoder.udroid.virgl.VenusGuestRuntimeInstaller
import org.randomcoder.udroid.virgl.parseZinkRequirements
import org.randomcoder.udroid.wayland.WaylandEventListener
import org.randomcoder.udroid.wayland.WaylandHostJournal
import org.randomcoder.udroid.wayland.WaylandLaunchStore
import org.randomcoder.udroid.wayland.WaylandRuntimePaths
import org.randomcoder.udroid.wayland.WaylandServerController
import org.randomcoder.udroid.x11.X11RuntimePaths
import org.randomcoder.udroid.x11.X11ServerController
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class RuntimeSupervisorService : Service() {
    private val binder = RuntimeBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val terminalTabs = TerminalTabRegistry<TerminalSession>()
    private var nextTerminalNumber = 1
    private var openingRootfs: String? = null
    private var coldOpenCallback: ((Result<String>) -> Unit)? = null
    private var terminalTabsRefreshPending = false
    private var terminalCursorStyle = TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE
    private val ownedDesktop = AtomicReference<OwnedDesktopProcess?>(null)
    private val ownedGfxstreamHost = AtomicReference<GfxstreamHostController?>(null)
    private val ownedVirglHosts = ConcurrentHashMap<VirglHostBackend, VirglHostController>()
    private val virglApplicationBackends = ConcurrentHashMap<Pair<String, String>, VirglHostBackend>()
    private val virglHostLock = Any()
    private val desktopLaunchToken = AtomicReference<String?>(null)
    private val pendingDesktopRestart = AtomicReference<DesktopLaunchRequest?>(null)
    private val attachedViews = CopyOnWriteArraySet<TerminalView>()
    private val applicationProcesses = ConcurrentHashMap<Pair<String, String>, OwnedApplication>()
    private var applicationGeneration = 0L
    private val launchingApplications = mutableSetOf<Pair<String, String>>()
    private val applicationExecutor = Executors.newCachedThreadPool()
    private val x11Controller by lazy { X11ServerController(this, app.journal) }
    private val waylandJournal =
        object : WaylandHostJournal {
            override fun append(
                component: String,
                severity: String,
                event: String,
                message: String,
                bootId: String?,
                fields: Map<String, Any?>,
            ) {
                app.journal.append(
                    component = component,
                    severity = severity,
                    event = event,
                    message = message,
                    bootId = bootId,
                    fields = fields,
                )
            }
        }
    private val waylandController by lazy { WaylandServerController(this, waylandJournal) }
    private val waylandGuest = AtomicReference<WaylandGuestProcess?>(null)
    private val waylandLaunchGeneration = AtomicLong(0L)
    private var activeWaylandRootfsName: String? = null
    private val audioConfigurationStore by lazy { AudioConfigurationStore(this) }
    private val sessionDisplayModeStore by lazy { SessionDisplayModeStore(this) }
    private val waylandLaunchStore by lazy { WaylandLaunchStore(this) }
    private val desktopConfigurationStore by lazy { DesktopConfigurationStore(this) }
    private val audioController by lazy {
        AudioServerController(this, app.journal, applicationExecutor)
    }

    private val app: UdroidApplication
        get() = application as UdroidApplication

    private val terminalClient =
        object : TerminalSessionClient {
            override fun acceptsTerminalInput(session: TerminalSession): Boolean =
                terminalTabs.acceptsInput(session.mHandle)

            override fun onTextChanged(changedSession: TerminalSession) {
                attachedViews
                    .filter { it.mTermSession === changedSession }
                    .forEach(TerminalView::onScreenUpdated)
            }

            override fun onTitleChanged(changedSession: TerminalSession) {
                onTextChanged(changedSession)
                val title = normalizeTerminalTitle(changedSession.title)
                mainHandler.post {
                    val tab = terminalTabs.findByValue(changedSession) ?: return@post
                    if (terminalTabs.updateShellTitle(tab.id, title) != null) {
                        scheduleTerminalTabsChanged()
                    }
                }
            }

            override fun onCommandStateChanged(
                changedSession: TerminalSession,
                running: Boolean,
            ) {
                mainHandler.post {
                    val tab = terminalTabs.findByValue(changedSession) ?: return@post
                    if (terminalTabs.updateCommandRunning(tab.id, running) != null) {
                        scheduleTerminalTabsChanged()
                    }
                }
            }

            override fun onWorkingDirectoryChanged(
                changedSession: TerminalSession,
                path: String,
            ) {
                mainHandler.post {
                    val tab = terminalTabs.findByValue(changedSession) ?: return@post
                    terminalTabs.updateWorkingDirectory(tab.id, path)
                }
            }

            override fun onSessionFinished(finishedSession: TerminalSession) {
                handleSessionFinished(finishedSession)
            }

            override fun onCopyTextToClipboard(
                session: TerminalSession,
                text: String,
            ) {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("uDroid terminal", text))
            }

            override fun onPasteTextFromClipboard(session: TerminalSession) {
                try {
                    val clip = getSystemService(ClipboardManager::class.java).primaryClip
                    if (clip == null || clip.itemCount == 0) return

                    val text =
                        clip
                            .getItemAt(0)
                            .coerceToText(this@RuntimeSupervisorService)
                            ?.toString()
                            .orEmpty()
                    if (text.isEmpty()) return

                    // Keep paste semantics in the terminal emulator. It removes
                    // unsafe control characters, normalizes line endings, and
                    // wraps input when applications such as nano enable
                    // bracketed-paste mode.
                    session.emulator.paste(text)
                } catch (error: RuntimeException) {
                    Log.e("uDroidTerminal", "Could not paste clipboard text", error)
                    app.journal.append(
                        component = "terminal",
                        severity = "error",
                        event = "clipboard_paste_failed",
                        message = "Android clipboard paste failed",
                        bootId = app.runtimeState.current().bootId,
                        fields =
                            mapOf(
                                "error_type" to error.javaClass.simpleName,
                            ),
                    )
                }
            }

            override fun onBell(session: TerminalSession) = Unit

            override fun onColorsChanged(session: TerminalSession) {
                onTextChanged(session)
            }

            override fun onTerminalCursorStateChange(state: Boolean) {
                attachedViews.forEach(TerminalView::invalidate)
            }

            override fun getTerminalCursorStyle(): Int =
                this@RuntimeSupervisorService.terminalCursorStyle

            override fun logError(
                tag: String,
                message: String,
            ) = logTerminal(Log.ERROR, tag, message)

            override fun logWarn(
                tag: String,
                message: String,
            ) = logTerminal(Log.WARN, tag, message)

            override fun logInfo(
                tag: String,
                message: String,
            ) = logTerminal(Log.INFO, tag, message)

            override fun logDebug(
                tag: String,
                message: String,
            ) = logTerminal(Log.DEBUG, tag, message)

            override fun logVerbose(
                tag: String,
                message: String,
            ) = logTerminal(Log.VERBOSE, tag, message)

            override fun logStackTraceWithMessage(
                tag: String,
                message: String,
                error: Exception,
            ) {
                Log.e(tag, message, error)
            }

            override fun logStackTrace(
                tag: String,
                error: Exception,
            ) {
                Log.e(tag, error.message, error)
            }
        }

    override fun onCreate() {
        super.onCreate()
        terminalCursorStyle = TerminalTypographyStore(this).load().cursorStyle.emulatorValue()
        createNotificationChannel()
        app.journal.append(
            component = "supervisor",
            severity = "info",
            event = "service_created",
            message = "Runtime supervisor service created",
            bootId = app.runtimeState.current().bootId,
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val action = intent?.action
        val persisted = app.runtimeState.current()

        return when {
            action == ACTION_START_RUNTIME -> {
                val rootfsName = intent.getStringExtra(EXTRA_ROOTFS_NAME)
                val configuration = effectiveAudioConfiguration(rootfsName, allowMicrophone = true)
                startRuntimeForeground("Starting Linux terminal…", configuration)
                startRuntime(rootfsName, configuration)
                coldOpenCallback?.takeIf { openingRootfs == rootfsName }?.let { complete ->
                    coldOpenCallback = null
                    openingRootfs = null
                    val tab = terminalTabs.active()
                    complete(
                        if (tab != null && tab.rootfsName == rootfsName && tab.value.isRunning) Result.success(tab.id)
                        else Result.failure(IllegalStateException(app.runtimeState.current().message)),
                    )
                }
                START_STICKY
            }

            action == ACTION_STOP_RUNTIME -> {
                stopRuntime(userRequested = true)
                START_NOT_STICKY
            }

            action == null && persisted.desiredRunning -> {
                val configuration =
                    effectiveAudioConfiguration(persisted.rootfsName, allowMicrophone = false)
                startRuntimeForeground("Recovering Linux terminal…", configuration)
                app.journal.append(
                    component = "supervisor",
                    severity = "warning",
                    event = "sticky_restart",
                    message = "Android recreated the desired Linux terminal session",
                    bootId = persisted.bootId,
                )
                startRuntime(persisted.rootfsName, configuration)
                START_STICKY
            }

            else -> {
                stopSelf(startId)
                START_NOT_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        attachedViews.clear()
        mainHandler.removeCallbacksAndMessages(null)
        terminalTabs.clear().forEach { tab ->
            signalHostSession(tab.hostSessionId, OsConstants.SIGKILL)
            tab.value.finishIfRunning()
        }
        pendingDesktopRestart.set(null)
        desktopLaunchToken.set(null)
        ownedDesktop.getAndSet(null)?.let { terminateDesktopProcess(it, OsConstants.SIGKILL) }
        closeGfxstreamHost()
        closeVirglHost()
        stopApplicationProcesses()
        audioController.stop(app.runtimeState.current().bootId)
        applicationExecutor.shutdownNow()
        val snapshot = app.runtimeState.current()
        app.journal.append(
            component = "supervisor",
            severity = if (snapshot.desiredRunning) "warning" else "info",
            event = "service_destroyed",
            message = "Runtime supervisor service destroyed",
            bootId = snapshot.bootId,
            fields = mapOf("desired_running" to snapshot.desiredRunning),
        )
        super.onDestroy()
    }

    fun currentTerminalSession(): TerminalSession? = terminalTabs.active()?.value

    fun terminalTabSnapshots(): List<TerminalTabSnapshot> =
        terminalTabs.all().map { tab ->
            TerminalTabSnapshot(
                id = tab.id,
                title = tab.title,
                shortTitle = tab.shortTitle,
                hasCustomTitle = tab.customTitle != null,
                rootfsName = tab.rootfsName,
                pid = tab.value.pid.takeIf { it > 0 }?.toLong(),
                running = tab.value.isRunning,
                commandRunning = tab.commandRunning,
                active = tab.id == terminalTabs.activeId,
                closeState = tab.closeState,
                closeError = tab.closeError,
            )
        }

    fun rootfsInUse(name: String): Boolean =
        name == openingRootfs || terminalTabs.all().any { it.rootfsName == name } ||
            applicationProcesses.any { (key, app) -> key.first == name && app.process.isAlive } ||
            launchingApplications.any { it.first == name }

    fun openTerminal(rootfsName: String, newTab: Boolean, complete: (Result<String>) -> Unit) {
        val existing = terminalTabs.mostRecent(rootfsName) { it.isRunning }
        when {
            app.rootfsRegistry.maintenanceRootfs == rootfsName ->
                complete(Result.failure(IllegalStateException("This Linux filesystem is being changed")))
            app.runtimeState.current().phase == RuntimePhase.STOPPING ->
                complete(Result.failure(IllegalStateException("Linux is stopping")))
            existing != null && !newTab -> {
                selectTerminalTab(existing.id)
                complete(Result.success(existing.id))
            }
            terminalTabs.size() > 0 -> createTerminalTab(rootfsName, complete)
            openingRootfs != null -> complete(Result.failure(IllegalStateException("A terminal is already opening")))
            else -> {
                openingRootfs = rootfsName
                coldOpenCallback = complete
                runCatching { start(this, rootfsName) }.onFailure {
                    openingRootfs = null
                    coldOpenCallback = null
                    complete(Result.failure(it))
                }
            }
        }
    }

    fun createTerminalTab(
        rootfsName: String,
        onComplete: (Result<String>) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Terminal tabs must be created from the main thread"
        }
        if (app.rootfsRegistry.maintenanceRootfs == rootfsName) {
            onComplete(Result.failure(IllegalStateException("This Linux filesystem is being changed")))
            return
        }
        if (openingRootfs != null) {
            onComplete(Result.failure(IllegalStateException("A terminal is already opening")))
            return
        }
        val snapshot = app.runtimeState.current()
        if (snapshot.phase != RuntimePhase.RUNNING) {
            onComplete(Result.failure(IllegalStateException("Start Linux before opening another terminal")))
            return
        }
        openingRootfs = rootfsName
        scheduleTerminalTabsChanged()
        val inheritedWorkingDirectory =
            terminalTabs.active()
                ?.takeIf { it.rootfsName == rootfsName }
                ?.workingDirectory
        val displayMode = sessionDisplayModeStore.load(rootfsName)
        val waylandRuntimeDirectory =
            if (displayMode == SessionDisplayMode.WAYLAND) {
                ensureWaylandRuntimeDirectory()
            } else {
                null
            }
        val x11SocketDirectory =
            if (displayMode == SessionDisplayMode.WAYLAND) {
                null
            } else {
                X11RuntimePaths.socketDirectory(this).takeIf(File::isDirectory)
            }
        val audioEndpoint = audioController.endpoint()
        applicationExecutor.execute {
            val prepared =
                runCatching {
                    val rootfs = app.rootfsRegistry.directoryFor(rootfsName)
                    val graphicsProfile =
                        desktopConfigurationStore.loadGraphicsProfile(rootfs.name)
                    val virglServerMode =
                        desktopConfigurationStore.loadVirglServerMode(rootfs.name)
                    ProotTerminalLaunchBuilder.create(
                        context = this,
                        runtime = ProotRuntimeInstaller.install(this),
                        rootfs = rootfs,
                        x11SocketDirectory = x11SocketDirectory,
                        audioEndpoint = audioEndpoint,
                        launchProfile =
                            graphicsLaunchProfile(graphicsProfile, virglServerMode, rootfs),
                        requestedWorkingDirectory = inheritedWorkingDirectory,
                        waylandRuntimeDirectory = waylandRuntimeDirectory,
                    )
                }
            mainHandler.post {
                val result =
                    prepared.mapCatching { launch ->
                        val current = app.runtimeState.current()
                        check(current.phase == RuntimePhase.RUNNING && current.bootId == snapshot.bootId) {
                            "Linux stopped while the terminal was opening"
                        }
                        val tab = createTerminalSession(launch)
                        attachActiveTerminalToViews()
                        publishTerminalTabState("${tab.title} is ready")
                        app.journal.append(
                            component = "terminal",
                            severity = "info",
                            event = "tab_created",
                            message = "Created ${tab.title}",
                            bootId = current.bootId,
                            fields =
                                mapOf(
                                    "tab_id" to tab.id,
                                    "pid" to tab.value.pid,
                                    "rootfs" to tab.rootfsName,
                                ),
                        )
                        tab.id
                    }.onFailure { error ->
                        app.journal.append(
                            component = "terminal",
                            severity = "error",
                            event = "tab_create_failed",
                            message = error.message ?: "Could not create terminal tab",
                            bootId = app.runtimeState.current().bootId,
                            fields = mapOf("exception" to error.javaClass.name),
                        )
                    }
                openingRootfs = null
                scheduleTerminalTabsChanged()
                onComplete(result)
            }
        }
    }

    fun selectTerminalTab(id: String): Boolean {
        val requested = terminalTabs.get(id) ?: return false
        if (requested.closeState.isClosing) return false
        val tab = terminalTabs.select(id) ?: return false
        attachedViews.forEach { view ->
            if (view.mTermSession !== tab.value) view.attachSession(tab.value)
            view.onScreenUpdated()
        }
        publishTerminalTabState("${tab.title} selected")
        return true
    }

    fun renameTerminalTab(
        id: String,
        requestedTitle: String,
    ): Boolean {
        val title = normalizeTerminalTitle(requestedTitle) ?: return false
        val tab = terminalTabs.rename(id, title) ?: return false
        publishTerminalTabState("Renamed terminal to ${tab.title}")
        app.journal.append(
            component = "terminal",
            severity = "info",
            event = "tab_renamed",
            message = "Renamed terminal tab",
            bootId = app.runtimeState.current().bootId,
            fields = mapOf("tab_id" to id, "title" to title),
        )
        return true
    }

    fun followTerminalShellTitle(id: String): Boolean {
        val tab = terminalTabs.followShellTitle(id) ?: return false
        publishTerminalTabState("Following shell title for ${tab.title}")
        app.journal.append(
            component = "terminal",
            severity = "info",
            event = "tab_title_followed",
            message = "Terminal tab now follows its shell title",
            bootId = app.runtimeState.current().bootId,
            fields = mapOf("tab_id" to id, "title" to tab.title),
        )
        return true
    }

    fun closeTerminalTab(id: String, stopIfLast: Boolean): Boolean {
        if (terminalTabs.get(id) == null) return false
        if (terminalTabs.size() == 1) {
            if (!stopIfLast) return false
            stopRuntime(userRequested = true)
            return true
        }
        val closingTab = terminalTabs.beginClose(id) ?: return false
        publishTerminalCloseState("Closing ${closingTab.title}")
        terminateTerminalTab(closingTab)
        return true
    }

    fun stopRootfs(rootfsName: String) {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Stopping a Linux system must run on the main thread"
        }
        val snapshot = app.runtimeState.current()
        if (
            snapshot.desktop.rootfsName == rootfsName &&
            snapshot.desktop.phase in
            setOf(
                DesktopSessionPhase.STARTING,
                DesktopSessionPhase.RUNNING,
                DesktopSessionPhase.STOPPING,
            )
        ) {
            stopDesktop()
        }
        stopApplicationsForRootfs(rootfsName)
        val tabs = terminalTabs.all().filter { it.rootfsName == rootfsName }
        if (tabs.isEmpty()) return
        if (tabs.size == terminalTabs.size()) {
            stopRuntime(userRequested = true)
            return
        }
        tabs.forEach { tab ->
            if (terminalTabs.beginClose(tab.id) != null) {
                publishTerminalCloseState("Closing ${tab.title}")
                terminateTerminalTab(tab)
            }
        }
    }

    fun currentDesktopSession(): DesktopSessionSnapshot = app.runtimeState.current().desktop

    fun currentAudioSession(): AudioSessionSnapshot = audioController.current()

    fun applyAudioConfiguration(
        rootfsName: String,
        configuration: AudioConfiguration,
        callback: (Result<AudioSessionSnapshot>) -> Unit,
    ) {
        val session = currentTerminalSession()
        if (session?.isRunning != true || session.mSessionName != rootfsName) {
            callback(
                Result.failure(
                    IllegalStateException("$rootfsName is not the running Linux system"),
                ),
            )
            return
        }
        val effective =
            if (
                configuration.microphoneEnabled &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                configuration.copy(microphoneEnabled = false)
            } else {
                configuration
            }
        startRuntimeForeground("Applying Linux audio settings…", effective)
        val bootId = app.runtimeState.current().bootId
        applicationExecutor.execute {
            runCatching { audioController.apply(effective, bootId) }
                .onSuccess {
                    mainHandler.post {
                        updateNotification(
                            if (it.microphoneEnabled) {
                                "Linux audio and microphone are connected"
                            } else if (it.outputEnabled) {
                                "Linux audio is connected"
                            } else {
                                "Linux terminal is running"
                            },
                        )
                        publishState(app.runtimeState.current())
                        callback(Result.success(it))
                    }
                }.onFailure { error ->
                    app.journal.append(
                        component = "audio",
                        severity = "error",
                        event = "configuration_failed",
                        message = error.message ?: "Could not apply Linux audio settings",
                        bootId = bootId,
                        fields = mapOf("exception" to error.javaClass.name),
                    )
                    mainHandler.post {
                        publishState(app.runtimeState.current())
                        callback(Result.failure(error))
                    }
                }
        }
    }

    fun attachTerminalView(view: TerminalView) {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Terminal views must attach on the main thread"
        }
        attachedViews += view
        currentTerminalSession()?.let { session ->
            if (view.mTermSession !== session) {
                view.attachSession(session)
            }
            view.onScreenUpdated()
        }
    }

    fun detachTerminalView(view: TerminalView) {
        attachedViews -= view
    }

    fun writeToTerminal(text: String) {
        currentTerminalSession()?.takeIf(TerminalSession::isRunning)?.write(text)
    }

    fun updateTerminalAppearance(profile: TerminalColorProfile) {
        mainHandler.post {
            configureTerminalColors(profile)
            terminalTabs.all().forEach { tab ->
                tab.value.emulator?.mColors?.reset()
                tab.value.onColorsChanged()
            }
        }
    }

    fun updateTerminalTypography(state: TerminalTypographyState) {
        mainHandler.post {
            terminalCursorStyle = state.cursorStyle.emulatorValue()
            terminalTabs.all().forEach { tab ->
                tab.value.emulator?.setCursorStyle()
                terminalClient.onTextChanged(tab.value)
            }
        }
    }

    fun requestX11RendererConnection(rootfsName: String, callback: (Result<ParcelFileDescriptor>) -> Unit) {
        val rootfs = runCatching { app.rootfsRegistry.directoryFor(rootfsName) }.getOrElse {
            callback(Result.failure(it))
            return
        }
        x11Controller.whenReady(rootfs, app.runtimeState.current().bootId) { socket ->
            if (socket == null) {
                callback(Result.failure(IllegalStateException(x11Controller.failureDetail ?: "Display :0 could not start")))
            } else {
                x11Controller.requestRendererConnection { descriptor ->
                    callback(runCatching { requireNotNull(descriptor) { "The display connection was interrupted" } })
                }
            }
        }
    }

    fun updateX11Surface(surface: android.view.Surface?) {
        x11Controller.updateSurface(surface)
    }

    fun updateX11CursorSurface(surface: android.view.Surface?) {
        x11Controller.updateCursorSurface(surface)
    }

    fun startWaylandSession(
        rootfsName: String,
        width: Int,
        height: Int,
        initialApplication: LinuxApplication? = null,
        callback: (Result<File>) -> Unit,
    ) {
        val runtime = app.runtimeState.current()
        if (runtime.phase != RuntimePhase.RUNNING ||
            terminalTabs.mostRecent(rootfsName) { it.isRunning } == null
        ) {
            callback(Result.failure(IllegalStateException("Start $rootfsName before opening Wayland")))
            return
        }
        val rootfs =
            runCatching { app.rootfsRegistry.directoryFor(rootfsName) }.getOrElse {
                callback(Result.failure(it))
                return
            }
        val bootId =
            runtime.bootId ?: run {
                callback(Result.failure(IllegalStateException("Linux runtime has no boot identifier")))
                return
            }
        val existingDirectory = waylandController.activeRuntimeDirectory()
        if (existingDirectory != null && activeWaylandRootfsName == rootfsName) {
            if (initialApplication != null) {
                launchWaylandApplication(rootfsName, initialApplication) { result ->
                    callback(result.map { existingDirectory })
                }
            } else {
                callback(Result.success(existingDirectory))
            }
            return
        }
        stopWaylandGuestProcess()
        activeWaylandRootfsName = null
        try {
            waylandController.start(rootfs, bootId, width, height)
        } catch (error: Throwable) {
            callback(Result.failure(error))
            return
        }
        waylandController.whenReady { directory ->
            mainHandler.post {
                if (directory == null) {
                    callback(
                        Result.failure(
                            IllegalStateException(
                                waylandController.failureDetail ?: "Embedded Weston failed to start",
                            ),
                        ),
                    )
                } else {
                    activeWaylandRootfsName = rootfsName
                    val remembered =
                        waylandLaunchStore.load(rootfs.name)?.toApplication()?.takeIf {
                            guestExecutableExists(rootfs, it.executable)
                        }
                    val target = initialApplication ?: remembered ?: testClientApplication(rootfs)
                    if (target != null) {
                        launchWaylandGuest(rootfs, directory, target, persist = true) { result ->
                            result.onFailure { error ->
                                app.journal.append(
                                    component = "wayland",
                                    severity = "warning",
                                    event = "client_launch_failed",
                                    message =
                                        error.message ?: "Could not launch ${target.name}",
                                    bootId = app.runtimeState.current().bootId,
                                    fields = mapOf("rootfs" to rootfs.name),
                                )
                            }
                        }
                    } else {
                        app.journal.append(
                            component = "wayland",
                            severity = "warning",
                            event = "client_launch_failed",
                            message = "No Wayland application or test client is available",
                            bootId = app.runtimeState.current().bootId,
                            fields = mapOf("rootfs" to rootfs.name),
                        )
                    }
                    callback(Result.success(directory))
                }
            }
        }
    }

    fun setWaylandEventListener(listener: WaylandEventListener?) {
        waylandController.eventListener = listener
    }

    fun updateWaylandSurface(
        surface: android.view.Surface?,
        width: Int,
        height: Int,
    ) {
        waylandController.updateSurface(surface, width, height)
    }

    fun resizeWaylandSurface(width: Int, height: Int) {
        waylandController.resizeSurface(width, height)
    }

    fun configureWaylandOutput(scale: Int, densityDpi: Int, transform: Int = 0) {
        waylandController.configureOutput(scale, densityDpi, transform)
    }

    fun waylandPointerMotion(dx: Double, dy: Double) {
        waylandController.pointerMotion(dx, dy)
    }

    fun waylandPointerMotionAbsolute(x: Double, y: Double) {
        waylandController.pointerMotionAbsolute(x, y)
    }

    fun waylandPointerAxis(
        dx: Double,
        dy: Double,
        source: Int,
        discreteX: Boolean,
        stepsX: Int,
        discreteY: Boolean,
        stepsY: Int,
    ) {
        waylandController.pointerAxis(
            dx,
            dy,
            source,
            discreteX,
            stepsX,
            discreteY,
            stepsY,
        )
    }

    fun waylandTouchDown(x: Double, y: Double, pointerId: Int) {
        waylandController.touchDown(x, y, pointerId)
    }

    fun waylandTouchMotion(x: Double, y: Double, pointerId: Int) {
        waylandController.touchMotion(x, y, pointerId)
    }

    fun waylandTouchUp(pointerId: Int) {
        waylandController.touchUp(pointerId)
    }

    fun waylandTouchFrame() {
        waylandController.touchFrame()
    }

    fun waylandTouchCancel() {
        waylandController.touchCancel()
    }

    fun waylandGestureSwipeBegin(fingers: Int) {
        waylandController.gestureSwipeBegin(fingers)
    }

    fun waylandGestureSwipeUpdate(dx: Double, dy: Double) {
        waylandController.gestureSwipeUpdate(dx, dy)
    }

    fun waylandGestureSwipeEnd(cancelled: Boolean) {
        waylandController.gestureSwipeEnd(cancelled)
    }

    fun waylandGesturePinchBegin(fingers: Int) {
        waylandController.gesturePinchBegin(fingers)
    }

    fun waylandGesturePinchUpdate(dx: Double, dy: Double, scale: Double, rotation: Double) {
        waylandController.gesturePinchUpdate(dx, dy, scale, rotation)
    }

    fun waylandGesturePinchEnd(cancelled: Boolean) {
        waylandController.gesturePinchEnd(cancelled)
    }

    fun waylandGestureHoldBegin(fingers: Int) {
        waylandController.gestureHoldBegin(fingers)
    }

    fun waylandGestureHoldEnd(cancelled: Boolean) {
        waylandController.gestureHoldEnd(cancelled)
    }

    fun waylandTextCommit(text: String) {
        waylandController.textCommit(text)
    }

    fun waylandTextPreedit(text: String, cursorBytes: Int) {
        waylandController.textPreedit(text, cursorBytes)
    }

    fun waylandTextDelete(beforeLength: Int, afterLength: Int) {
        waylandController.textDelete(beforeLength, afterLength)
    }

    fun waylandTextAction(action: Int) {
        waylandController.textAction(action)
    }

    fun waylandSetClipboardContent(
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
        fallbackImagePath: String? = null,
        fallbackImageMime: String? = null,
    ) {
        waylandController.setClipboardContent(
            plain,
            html,
            uriList,
            imagePath,
            imageMime,
            fallbackImagePath,
            fallbackImageMime,
        )
    }

    fun waylandDragBegin(
        mimeTypes: String,
        x: Double,
        y: Double,
    ) {
        waylandController.dragBegin(mimeTypes, x, y)
    }

    fun waylandDragMove(
        x: Double,
        y: Double,
    ) {
        waylandController.dragMove(x, y)
    }

    fun waylandDragDrop(
        x: Double,
        y: Double,
        plain: String?,
        html: String?,
        uriList: String?,
        imagePath: String?,
        imageMime: String?,
        fallbackImagePath: String?,
        fallbackImageMime: String?,
    ) {
        waylandController.dragDrop(
            x,
            y,
            plain,
            html,
            uriList,
            imagePath,
            imageMime,
            fallbackImagePath,
            fallbackImageMime,
        )
    }

    fun waylandDragCancel() {
        waylandController.dragCancel()
    }

    fun waylandPointerButton(button: Int, pressed: Boolean) {
        waylandController.pointerButton(button, pressed)
    }

    fun waylandKey(keycode: Int, pressed: Boolean) {
        waylandController.key(keycode, pressed)
    }

    private fun ensureWaylandRuntimeDirectory(): File =
        WaylandRuntimePaths.runtimeDirectory(this).apply {
            check(mkdirs() || isDirectory) {
                "Could not create the Wayland runtime directory"
            }
            File(this, WaylandRuntimePaths.CLIPBOARD_DIRECTORY).let { clipboard ->
                check(clipboard.mkdirs() || clipboard.isDirectory) {
                    "Could not create the shared clipboard directory"
                }
            }
        }

    fun stopWaylandSession() {
        activeWaylandRootfsName = null
        stopWaylandGuestProcess()
        waylandController.stop(app.runtimeState.current().bootId)
    }

    private fun stopWaylandGuestProcess() {
        waylandLaunchGeneration.incrementAndGet()
        waylandGuest.getAndSet(null)?.let(::terminateWaylandGuest)
    }

    private fun terminateWaylandGuest(guest: WaylandGuestProcess) {
        runCatching { Os.kill(-guest.hostPid, OsConstants.SIGKILL) }
            .onFailure { error ->
                if ((error as? ErrnoException)?.errno != OsConstants.ESRCH) {
                    Log.w("uDroidRuntime", "Could not signal Wayland guest ${guest.hostPid}", error)
                }
            }
        runCatching { guest.process.destroyForcibly() }
    }

    private fun startWaylandGuestProcess(
        launch: ProotApplicationLaunch,
        launchId: Long,
    ): Process {
        val pidFile = File.createTempFile("wayland-guest-", ".pid", cacheDir)
        val process =
            try {
                ProcessBuilder(wrapWithPidFile(launch.command, pidFile))
                    .directory(launch.workingDirectory)
                    .redirectErrorStream(true)
                    .apply {
                        environment().clear()
                        environment().putAll(launch.environment)
                    }.start()
            } catch (error: Throwable) {
                pidFile.delete()
                throw error
            }
        try {
            val hostPid =
                awaitHostPid(pidFile) ?: error("Wayland guest did not publish its host PID")
            if (launchId != waylandLaunchGeneration.get()) {
                runCatching { Os.kill(-hostPid, OsConstants.SIGKILL) }
                process.destroyForcibly()
                throw IllegalStateException("Wayland app launch was superseded")
            }
            waylandGuest.getAndSet(WaylandGuestProcess(process, hostPid))?.let(::terminateWaylandGuest)
            return process
        } finally {
            pidFile.delete()
        }
    }

    fun launchWaylandApplication(
        rootfsName: String,
        application: LinuxApplication,
        callback: (Result<Unit>) -> Unit,
    ) {
        val snapshot = app.runtimeState.current()
        if (snapshot.phase != RuntimePhase.RUNNING ||
            terminalTabs.mostRecent(rootfsName) { it.isRunning } == null
        ) {
            callback(
                Result.failure(
                    IllegalStateException("Start $rootfsName before launching an app in Wayland"),
                ),
            )
            return
        }
        val rootfs =
            runCatching { app.rootfsRegistry.directoryFor(rootfsName) }.getOrElse {
                callback(Result.failure(it))
                return
            }
        val runtimeDirectory = waylandController.activeRuntimeDirectory()
        if (runtimeDirectory == null) {
            callback(
                Result.failure(
                    IllegalStateException("Open the Wayland preview before launching an app"),
                ),
            )
            return
        }
        launchWaylandGuest(rootfs, runtimeDirectory, application, persist = true, callback = callback)
    }

    fun restartWaylandGuest(
        rootfsName: String,
        callback: (Result<Unit>) -> Unit,
    ) {
        val rootfs =
            runCatching { app.rootfsRegistry.directoryFor(rootfsName) }.getOrElse {
                callback(Result.failure(it))
                return
            }
        val remembered =
            waylandLaunchStore.load(rootfs.name)?.toApplication()?.takeIf {
                guestExecutableExists(rootfs, it.executable)
            }
        val target = remembered ?: testClientApplication(rootfs)
        if (target == null) {
            callback(
                Result.failure(
                    IllegalStateException("No Wayland application is available to restart"),
                ),
            )
            return
        }
        launchWaylandApplication(rootfsName, target, callback)
    }

    private fun launchWaylandGuest(
        rootfs: File,
        runtimeDirectory: File,
        application: LinuxApplication,
        persist: Boolean,
        callback: ((Result<Unit>) -> Unit)? = null,
    ) {
        val launchId = waylandLaunchGeneration.incrementAndGet()
        applicationExecutor.execute {
            val result =
                runCatching {
                    val launch =
                        ProotApplicationLaunchBuilder.create(
                            context = this,
                            runtime = ProotRuntimeInstaller.install(this),
                            rootfs = rootfs,
                            x11SocketDirectory = null,
                            application = application,
                            audioEndpoint = audioController.endpoint(),
                            launchProfile = null,
                            waylandRuntimeDirectory = runtimeDirectory,
                        )
                    if (launchId != waylandLaunchGeneration.get()) {
                        throw IllegalStateException("Wayland app launch was superseded")
                    }
                    if (waylandController.activeRuntimeDirectory()?.absolutePath !=
                        runtimeDirectory.absolutePath
                    ) {
                        throw IllegalStateException("Wayland preview is no longer running")
                    }
                    app.journal.appendCommand(
                        component = "wayland",
                        command = launch.command,
                        bootId = app.runtimeState.current().bootId,
                        fields =
                            mapOf(
                                "rootfs" to rootfs.name,
                                "desktop_id" to application.id,
                            ),
                    )
                    val process = startWaylandGuestProcess(launch, launchId)
                    if (persist) waylandLaunchStore.save(rootfs.name, application)
                    app.journal.append(
                        component = "wayland",
                        severity = "info",
                        event = "client_launched",
                        message = "Launched ${application.name} on the embedded Wayland display",
                        bootId = app.runtimeState.current().bootId,
                        fields =
                            mapOf(
                                "rootfs" to rootfs.name,
                                "desktop_id" to application.id,
                            ),
                    )
                    drainWaylandClientOutput(process, rootfs)
                }
            callback?.let { complete -> mainHandler.post { complete(result) } }
        }
    }

    private fun testClientApplication(rootfs: File): LinuxApplication? {
        val executable =
            listOf("/usr/bin/weston-simple-shm", "/usr/local/bin/weston-simple-shm")
                .firstOrNull { guestExecutableExists(rootfs, it) }
                ?: return null
        return LinuxApplication(
            id = "udroid-wayland-test-client",
            name = "Weston test client",
            genericName = null,
            comment = "Embedded Wayland diagnostic SHM client",
            executable = executable,
            arguments = emptyList(),
            iconName = null,
            iconPath = null,
            desktopFilePath = "",
            desktopFileGuestPath = "",
            workingDirectory = "/root",
            categories = emptyList(),
            terminal = false,
        )
    }

    private fun guestExecutableExists(
        rootfs: File,
        executable: String,
    ): Boolean {
        if (executable.startsWith("/")) return guestFileExists(rootfs, executable)
        return listOf(
            "/usr/local/sbin",
            "/usr/local/bin",
            "/usr/sbin",
            "/usr/bin",
            "/sbin",
            "/bin",
        ).any { directory -> guestFileExists(rootfs, "$directory/$executable") }
    }

    private fun guestFileExists(
        rootfs: File,
        guestPath: String,
    ): Boolean {
        val file = File(rootfs, guestPath.removePrefix("/"))
        return file.isFile || Files.isSymbolicLink(file.toPath())
    }

    private fun drainWaylandClientOutput(
        process: Process,
        rootfs: File,
    ) {
        applicationExecutor.execute {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.take(MAX_APP_OUTPUT_LINES).forEach { line ->
                        app.journal.append(
                            component = "wayland",
                            severity = "debug",
                            event = "client_output",
                            message = line.take(MAX_APP_OUTPUT_CHARS),
                            bootId = app.runtimeState.current().bootId,
                            fields = mapOf("rootfs" to rootfs.name),
                        )
                    }
                }
            }
        }
    }

    fun startDesktop(
        rootfsName: String,
        environment: DesktopEnvironment,
        configuration: DesktopConfiguration,
    ) {
        pendingDesktopRestart.set(null)
        startDesktopInternal(
            DesktopLaunchRequest(rootfsName, environment, configuration),
        )
    }

    fun restartDesktop(
        rootfsName: String,
        environment: DesktopEnvironment,
        configuration: DesktopConfiguration,
    ) {
        val desktop = app.runtimeState.current().desktop
        if (desktop.phase in setOf(DesktopSessionPhase.STARTING, DesktopSessionPhase.RUNNING, DesktopSessionPhase.STOPPING) &&
            desktop.rootfsName != rootfsName
        ) {
            reportDisplayOwner(desktop.rootfsName, desktop.environmentName)
            return
        }
        val request = DesktopLaunchRequest(rootfsName, environment, configuration)
        val current = ownedDesktop.get()
        if (current == null || !current.process.isAlive) {
            if (app.runtimeState.current().desktop.phase == DesktopSessionPhase.STARTING) {
                pendingDesktopRestart.set(request)
                stopDesktopProcess(restarting = true)
                return
            }
            pendingDesktopRestart.set(null)
            startDesktopInternal(request)
            return
        }
        pendingDesktopRestart.set(request)
        stopDesktopProcess(restarting = true)
    }

    fun stopDesktop() {
        pendingDesktopRestart.set(null)
        stopDesktopProcess(restarting = false)
    }

    fun launchLinuxApplication(
        application: LinuxApplication,
        rootfsName: String,
        callback: (Result<Unit>) -> Unit,
    ) {
        val snapshot = app.runtimeState.current()
        if (
            snapshot.phase != RuntimePhase.RUNNING ||
            currentTerminalSession()?.isRunning != true
        ) {
            callback(Result.failure(IllegalStateException("Start Linux before launching an app")))
            return
        }
        if (currentTerminalSession()?.mSessionName != rootfsName) {
            callback(
                Result.failure(
                    IllegalStateException("Switch to $rootfsName before launching ${application.name}"),
                ),
            )
            return
        }
        if (application.terminal) {
            if (!terminalTabs.acceptsInput(terminalTabs.activeId)) {
                callback(Result.failure(IllegalStateException("This terminal is closing")))
                return
            }
            val arguments = listOf(application.executable) + application.arguments
            val command =
                arguments
                    .joinToString(" ", transform = ::shellQuote)
            app.journal.appendCommand(
                component = "linux-app",
                command = arguments,
                bootId = snapshot.bootId,
                fields = mapOf("desktop_id" to application.id, "transport" to "terminal"),
            )
            writeToTerminal("$command\n")
            app.journal.append(
                component = "linux-app",
                severity = "info",
                event = "terminal_app_launched",
                message = "Opened ${application.name} in the supervised terminal",
                bootId = snapshot.bootId,
                fields =
                    mapOf(
                        "desktop_id" to application.id,
                        "executable" to application.executable,
                    ),
            )
            callback(Result.success(Unit))
            return
        }

        val appKey = rootfsName to application.id
        if (applicationProcesses[appKey]?.process?.isAlive == true) {
            app.journal.append(
                component = "linux-app",
                severity = "info",
                event = "app_reused",
                message = "Returned to the running ${application.name} window",
                bootId = snapshot.bootId,
                fields = mapOf("desktop_id" to application.id),
            )
            callback(Result.success(Unit))
            return
        }

        val rootfs = app.rootfsRegistry.directoryFor(rootfsName)
        val generation = applicationGeneration
        if (!launchingApplications.add(appKey)) {
            callback(Result.failure(IllegalStateException("${application.name} is already opening")))
            return
        }
        x11Controller.whenReady(rootfs, snapshot.bootId) { socketDirectory ->
            if (socketDirectory == null) {
                launchingApplications.remove(appKey)
                callback(Result.failure(IllegalStateException("Embedded X11 failed to start")))
                return@whenReady
            }
            applicationExecutor.execute {
                val result =
                    runCatching {
                        val profile = desktopConfigurationStore.loadGraphicsProfile(rootfsName)
                        val launchProfile =
                            graphicsLaunchProfile(
                                profile,
                                desktopConfigurationStore.loadVirglServerMode(rootfsName),
                                rootfs,
                            )
                        val launch =
                            ProotApplicationLaunchBuilder.create(
                                context = this,
                                runtime = ProotRuntimeInstaller.install(this),
                                rootfs = rootfs,
                                x11SocketDirectory = socketDirectory,
                                application = application,
                                audioEndpoint = audioController.endpoint(),
                                launchProfile = launchProfile,
                            )
                        app.journal.appendCommand(
                            component = "linux-app",
                            command = launch.command,
                            bootId = snapshot.bootId,
                            fields =
                                mapOf(
                                    "desktop_id" to application.id,
                                    "working_directory" to launch.workingDirectory.absolutePath,
                                ),
                        )
                        val pidFile = File.createTempFile("linux-app-", ".pid", cacheDir)
                        val builder =
                            ProcessBuilder(wrapWithPidFile(launch.command, pidFile))
                                .directory(launch.workingDirectory)
                                .redirectErrorStream(true)
                                .apply {
                                    environment().clear()
                                    environment().putAll(launch.environment)
                                }
                        val process = synchronized(applicationProcesses) {
                            check(generation == applicationGeneration) { "Linux stopped while the app was opening" }
                            val process = builder.start()
                            val sessionId = try {
                                awaitHostPid(pidFile) ?: error("Linux application did not publish its session ID")
                            } catch (error: Throwable) {
                                process.destroyForcibly()
                                throw error
                            } finally {
                                pidFile.delete()
                            }
                            applicationProcesses[appKey] = OwnedApplication(process, sessionId)
                            process
                        }
                        val virglBackend = VirglHostBackend.from(profile)
                        if (virglBackend != null) {
                            virglApplicationBackends[appKey] = virglBackend
                        } else {
                            virglApplicationBackends -= appKey
                        }
                        drainApplicationOutput(appKey, application, process)
                        app.journal.append(
                            component = "linux-app",
                            severity = "info",
                            event = "app_launched",
                            message = "Launched ${application.name} on display :0",
                            bootId = snapshot.bootId,
                            fields =
                                mapOf(
                                    "desktop_id" to application.id,
                                    "executable" to application.executable,
                                    "mounts" to launch.mounts.joinToString { it.argument },
                                ),
                        )
                    }
                mainHandler.post {
                    launchingApplications.remove(appKey)
                    scheduleTerminalTabsChanged()
                    callback(result)
                }
            }
        }
    }

    private fun startDesktopInternal(request: DesktopLaunchRequest) {
        val runtime = app.runtimeState.current()
        if (runtime.phase != RuntimePhase.RUNNING ||
            terminalTabs.mostRecent(request.rootfsName) { it.isRunning } == null
        ) {
            publishDesktopFailure(
                request,
                "Start ${request.rootfsName} before starting its desktop",
            )
            return
        }
        if (runtime.desktop.phase == DesktopSessionPhase.STARTING) {
            publishState(
                app.runtimeState.update {
                    it.copy(
                        desktop =
                            it.desktop.copy(
                                message =
                                    "${runtime.desktop.environmentName ?: "A desktop"} " +
                                        "is already starting on display :0",
                            ),
                    )
                },
            )
            return
        }
        val existing = ownedDesktop.get()
        if (existing?.process?.isAlive == true) {
            if (
                existing.rootfsName == request.rootfsName &&
                existing.environment.id == request.environment.id
            ) {
                publishState(
                    app.runtimeState.update {
                        it.copy(
                            desktop =
                                it.desktop.copy(
                                    phase = DesktopSessionPhase.RUNNING,
                                    desiredRunning = true,
                                    message = "${request.environment.name} is already running",
                                ),
                        )
                    },
                )
            } else {
                reportDisplayOwner(existing.rootfsName, existing.environment.name)
            }
            return
        }
        val rootfs =
            runCatching { app.rootfsRegistry.directoryFor(request.rootfsName) }.getOrElse {
                publishDesktopFailure(request, it.message ?: "The Linux system is unavailable")
                return
            }
        val displayMode = sessionDisplayModeStore.load(request.rootfsName)
        val waylandRuntimeDirectory =
            if (displayMode == SessionDisplayMode.WAYLAND) {
                waylandController.activeRuntimeDirectory()?.takeIf {
                    activeWaylandRootfsName == request.rootfsName
                } ?: run {
                    publishDesktopFailure(
                        request,
                        "Open the Wayland preview before starting a desktop in Wayland mode",
                    )
                    return
                }
            } else {
                null
            }
        val displayLabel =
            if (waylandRuntimeDirectory == null) "display :0" else "the embedded Wayland display"
        ownedDesktop.compareAndSet(existing, null)
        val launchToken = UUID.randomUUID().toString()
        desktopLaunchToken.set(launchToken)
        publishState(
            app.runtimeState.update {
                it.copy(
                    desktop =
                        DesktopSessionSnapshot(
                            phase = DesktopSessionPhase.STARTING,
                            desiredRunning = true,
                            rootfsName = request.rootfsName,
                            environmentId = request.environment.id,
                            environmentName = request.environment.name,
                            displayNumber = if (waylandRuntimeDirectory == null) DISPLAY_NUMBER else null,
                            message = "Starting ${request.environment.name} on $displayLabel",
                        ),
                )
            },
        )
        app.journal.append(
            component = "desktop",
            severity = "info",
            event = "desktop_start_requested",
            message = "Starting ${request.environment.name} for ${request.rootfsName}",
            bootId = runtime.bootId,
            fields =
                mapOf(
                    "rootfs" to request.rootfsName,
                    "environment_id" to request.environment.id,
                    "display" to
                        (if (waylandRuntimeDirectory == null) DISPLAY_NUMBER else "wayland"),
                    "compositing" to request.configuration.effectiveCompositingEnabled,
                    "touch_scale" to request.configuration.touchScaleEnabled,
                    "graphics_profile" to request.configuration.graphicsProfile.storageValue,
                ),
        )
        val startLaunch: (File?, File?) -> Unit = { socketDirectory, desktopWaylandDirectory ->
            applicationExecutor.execute {
                var startingGfxstreamHost: GfxstreamHostController? = null
                runCatching {
                    if (desktopLaunchToken.get() != launchToken) return@runCatching null
                    val launchProfile =
                        when (request.configuration.graphicsProfile) {
                            DesktopGraphicsProfile.STANDARD,
                            DesktopGraphicsProfile.SOFTWARE,
                            DesktopGraphicsProfile.ZINK,
                            -> EnvironmentProotLaunchProfile.from(
                                request.configuration.graphicsProfile,
                            )
                            DesktopGraphicsProfile.VIRGL,
                            DesktopGraphicsProfile.VIRGL_ANGLE,
                            DesktopGraphicsProfile.VENUS_EXPERIMENTAL,
                            ->
                                virglLaunchProfile(
                                    request.configuration.graphicsProfile,
                                    request.configuration.virglServerMode,
                                    rootfs,
                                )
                            DesktopGraphicsProfile.MALI_SPHAL_EXPERIMENTAL ->
                                graphicsLaunchProfile(
                                    request.configuration.graphicsProfile,
                                    request.configuration.virglServerMode,
                                    rootfs,
                                )
                            DesktopGraphicsProfile.GFXSTREAM_EXPERIMENTAL -> {
                                lateinit var host: GfxstreamHostController
                                host =
                                    GfxstreamHostController(
                                        this,
                                        app.journal,
                                        runtime.bootId,
                                    ) { failure ->
                                        handleGfxstreamHostExit(host, failure)
                                    }
                                check(ownedGfxstreamHost.compareAndSet(null, host)) {
                                    host.close()
                                    "Another gfxstream host is already active"
                                }
                                startingGfxstreamHost = host
                                val session = host.start()
                                check(desktopLaunchToken.get() == launchToken) {
                                    "The desktop start was cancelled while gfxstream was starting"
                                }
                                GfxstreamProotLaunchProfile(
                                    runtime = session.guestRuntime,
                                    gpuSocket = session.gpuSocket,
                                )
                            }
                        }
                    if (request.configuration.graphicsProfile ==
                            DesktopGraphicsProfile.VENUS_EXPERIMENTAL &&
                        socketDirectory != null
                    ) {
                        runCatching {
                            logZinkRequirements(
                                rootfs = rootfs,
                                socketDirectory = socketDirectory,
                                launchProfile = launchProfile,
                                bootId = runtime.bootId,
                            )
                        }.onFailure { error ->
                            app.journal.append(
                                component = "graphics",
                                severity = "warning",
                                event = "zink_requirements_failed",
                                message =
                                    error.message ?: "Could not run the Zink requirements probe",
                                bootId = runtime.bootId,
                                fields = mapOf("rootfs" to rootfs.name),
                            )
                        }
                    }
                    val launch =
                        ProotDesktopLaunchBuilder.create(
                            context = this,
                            runtime = ProotRuntimeInstaller.install(this),
                            rootfs = rootfs,
                            x11SocketDirectory = socketDirectory,
                            environment = request.environment,
                            configuration = request.configuration,
                            audioEndpoint = audioController.endpoint(),
                            launchProfile = launchProfile,
                            waylandRuntimeDirectory = desktopWaylandDirectory,
                        )
                    val pidFile =
                        File(cacheDir, "desktop-process-$launchToken.pid").apply {
                            delete()
                        }
                    app.journal.appendCommand(
                        component = "desktop",
                        command = launch.command,
                        bootId = runtime.bootId,
                        fields =
                            mapOf(
                                "environment_id" to request.environment.id,
                                "working_directory" to launch.workingDirectory.absolutePath,
                            ),
                    )
                    val process =
                        ProcessBuilder(wrapWithPidFile(launch.command, pidFile))
                            .directory(launch.workingDirectory)
                            .redirectErrorStream(true)
                            .apply {
                                environment().clear()
                                environment().putAll(launch.environment)
                            }.start()
                    val hostPid =
                        awaitHostPid(pidFile)
                            ?: run {
                                process.destroy()
                                error("Desktop launcher did not publish its host PID")
                            }
                    if (desktopLaunchToken.get() != launchToken) {
                        runCatching { Os.kill(-hostPid, OsConstants.SIGKILL) }
                        pidFile.delete()
                        releaseGfxstreamHost(startingGfxstreamHost)
                        return@runCatching null
                    }
                    val owned =
                        OwnedDesktopProcess(
                            process = process,
                            hostPid = hostPid,
                            pidFile = pidFile,
                            rootfsName = request.rootfsName,
                            environment = request.environment,
                            gfxstreamHost = startingGfxstreamHost,
                            graphicsProfile = request.configuration.graphicsProfile,
                            mounts = launch.mounts,
                        )
                    check(ownedDesktop.compareAndSet(null, owned)) {
                        "Another desktop session won display :0"
                    }
                    owned
                }.onSuccess { owned ->
                    if (owned == null) return@onSuccess
                    if (!desktopLaunchToken.compareAndSet(launchToken, null)) {
                        ownedDesktop.compareAndSet(owned, null)
                        terminateDesktopProcess(owned, OsConstants.SIGKILL)
                        releaseGfxstreamHost(owned.gfxstreamHost)
                        return@onSuccess
                    }
                    publishState(
                        app.runtimeState.update {
                            it.copy(
                                desktop =
                                    DesktopSessionSnapshot(
                                        phase = DesktopSessionPhase.RUNNING,
                                        desiredRunning = true,
                                        rootfsName = owned.rootfsName,
                                        environmentId = owned.environment.id,
                                        environmentName = owned.environment.name,
                                        displayNumber =
                                            if (desktopWaylandDirectory == null) {
                                                DISPLAY_NUMBER
                                            } else {
                                                null
                                            },
                                        message =
                                            "${owned.environment.name} owns " +
                                                if (desktopWaylandDirectory == null) {
                                                    "display :0"
                                                } else {
                                                    "the embedded Wayland display"
                                                },
                                    ),
                            )
                        },
                    )
                    updateNotification("${owned.environment.name} desktop is running")
                    app.journal.append(
                        component = "desktop",
                        severity = "info",
                        event = "desktop_started",
                        message =
                            "${owned.environment.name} started on " +
                                if (desktopWaylandDirectory == null) {
                                    "display :0"
                                } else {
                                    "the embedded Wayland display"
                                },
                        bootId = app.runtimeState.current().bootId,
                        fields =
                            mapOf(
                                "rootfs" to owned.rootfsName,
                                "display" to
                                    (if (desktopWaylandDirectory == null) {
                                        DISPLAY_NUMBER
                                    } else {
                                        "wayland"
                                    }),
                                "graphics_profile" to
                                    request.configuration.graphicsProfile.storageValue,
                                "mounts" to owned.mounts.joinToString { it.argument },
                            ),
                    )
                    monitorDesktop(owned)
                }.onFailure { error ->
                    releaseGfxstreamHost(startingGfxstreamHost)
                    if (desktopLaunchToken.compareAndSet(launchToken, null)) {
                        publishDesktopFailure(
                            request,
                            error.message ?: "Could not start ${request.environment.name}",
                        )
                    }
                }
            }
        }
        if (waylandRuntimeDirectory != null) {
            startLaunch(null, waylandRuntimeDirectory)
        } else {
            x11Controller.whenReady(rootfs, runtime.bootId) { socketDirectory ->
                if (desktopLaunchToken.get() != launchToken) return@whenReady
                if (socketDirectory == null) {
                    if (desktopLaunchToken.compareAndSet(launchToken, null)) {
                        publishDesktopFailure(request, "Embedded X11 display :0 is unavailable")
                    }
                    return@whenReady
                }
                startLaunch(socketDirectory, null)
            }
        }
    }

    private fun stopDesktopProcess(restarting: Boolean) {
        desktopLaunchToken.set(null)
        val current = ownedDesktop.get()
        if (current == null || !current.process.isAlive) {
            ownedDesktop.compareAndSet(current, null)
            closeGfxstreamHost()
            publishState(
                app.runtimeState.update {
                    it.copy(
                        desktop =
                            DesktopSessionSnapshot(
                                message =
                                    if (restarting) {
                                        "Preparing to restart the desktop"
                                    } else {
                                        "Desktop session is stopped"
                                    },
                            ),
                    )
                },
            )
            pendingDesktopRestart.getAndSet(null)?.let(::startDesktopInternal)
            return
        }
        publishState(
            app.runtimeState.update {
                it.copy(
                    desktop =
                        it.desktop.copy(
                            phase = DesktopSessionPhase.STOPPING,
                            desiredRunning = false,
                            message =
                                if (restarting) {
                                    "Restarting ${current.environment.name}"
                                } else {
                                    "Stopping ${current.environment.name}"
                                },
                        ),
                )
            },
        )
        terminateDesktopProcess(current, OsConstants.SIGTERM)
        mainHandler.postDelayed(
            {
                if (ownedDesktop.get() === current && current.process.isAlive) {
                    app.journal.append(
                        component = "desktop",
                        severity = "warning",
                        event = "desktop_force_stop",
                        message = "${current.environment.name} ignored SIGTERM",
                        bootId = app.runtimeState.current().bootId,
                        fields = mapOf("rootfs" to current.rootfsName),
                    )
                    terminateDesktopProcess(current, OsConstants.SIGKILL)
                }
            },
            GRACEFUL_STOP_TIMEOUT_MS,
        )
    }

    private fun monitorDesktop(owned: OwnedDesktopProcess) {
        applicationExecutor.execute {
            var linesRead = 0
            runCatching {
                BufferedReader(InputStreamReader(owned.process.inputStream)).useLines { lines ->
                    lines.forEach { line ->
                        if (linesRead < MAX_DESKTOP_OUTPUT_LINES) {
                            app.journal.append(
                                component = "desktop",
                                severity = "debug",
                                event = "desktop_output",
                                message = line.take(MAX_APP_OUTPUT_CHARS),
                                bootId = app.runtimeState.current().bootId,
                                fields = mapOf("environment_id" to owned.environment.id),
                            )
                        }
                        linesRead++
                    }
                }
            }
        }
        applicationExecutor.execute {
            val exitCode =
                try {
                    owned.process.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@execute
                }
            mainHandler.post { handleDesktopExit(owned, exitCode) }
        }
    }

    private fun handleDesktopExit(
        owned: OwnedDesktopProcess,
        exitCode: Int,
    ) {
        if (!ownedDesktop.compareAndSet(owned, null)) return
        owned.pidFile.delete()
        releaseGfxstreamHost(owned.gfxstreamHost)
        val previous = app.runtimeState.current().desktop
        val expected =
            previous.phase == DesktopSessionPhase.STOPPING ||
                !previous.desiredRunning
        publishState(
            app.runtimeState.update {
                it.copy(
                    desktop =
                        DesktopSessionSnapshot(
                            phase =
                                if (expected) {
                                    DesktopSessionPhase.STOPPED
                                } else {
                                    DesktopSessionPhase.CRASHED
                                },
                            message =
                                if (expected) {
                                    "${owned.environment.name} stopped"
                                } else {
                                    "${owned.environment.name} exited with $exitCode"
                                },
                        ),
                )
            },
        )
        app.journal.append(
            component = "desktop",
            severity = if (expected) "info" else "error",
            event = if (expected) "desktop_stopped" else "desktop_crashed",
            message = "${owned.environment.name} exited with $exitCode",
            bootId = app.runtimeState.current().bootId,
            fields =
                mapOf(
                    "rootfs" to owned.rootfsName,
                    "environment_id" to owned.environment.id,
                    "exit_code" to exitCode,
                ),
        )
        pendingDesktopRestart.getAndSet(null)?.let(::startDesktopInternal)
    }

    private fun releaseGfxstreamHost(host: GfxstreamHostController?) {
        if (host != null && ownedGfxstreamHost.compareAndSet(host, null)) {
            host.close()
        }
    }

    private fun closeGfxstreamHost() {
        ownedGfxstreamHost.getAndSet(null)?.close()
    }

    private fun virglLaunchProfile(
        profile: DesktopGraphicsProfile,
        requestedMode: VirglServerMode,
        rootfs: File,
    ): VirglProotLaunchProfile =
        synchronized(virglHostLock) {
            val backend = checkNotNull(VirglHostBackend.from(profile))
            val serverMode = backend.resolveServerMode(requestedMode)
            val guestRuntime =
                if (backend == VirglHostBackend.VENUS) {
                    VenusGuestRuntimeInstaller.install(this, rootfs)
                } else {
                    null
                }
            val existing = ownedVirglHosts[backend]
            existing
                ?.takeIf { it.serverMode == serverMode }
                ?.currentSocket()
                ?.let { VirglProotLaunchProfile(it, backend, guestRuntime) }
                ?: run {
                    if (existing != null) {
                        ownedVirglHosts.remove(backend, existing)
                        existing.close()
                    }
                    lateinit var host: VirglHostController
                    host =
                        VirglHostController(
                            this,
                            backend,
                            serverMode,
                            app.journal,
                            app.runtimeState.current().bootId,
                        ) { failure ->
                            handleVirglHostExit(backend, host, failure)
                        }
                    ownedVirglHosts[backend] = host
                    try {
                        VirglProotLaunchProfile(host.start(), backend, guestRuntime)
                    } catch (error: Throwable) {
                        ownedVirglHosts.remove(backend, host)
                        host.close()
                        throw error
                    }
                }
        }

    private fun graphicsLaunchProfile(
        profile: DesktopGraphicsProfile,
        virglServerMode: VirglServerMode,
        rootfs: File,
    ): ProotLaunchProfile? {
        val support = checkNotNull(GraphicsProfileCompatibilityProbe.run(this, rootfs)[profile])
        check(support.available) {
            support.reason ?: "The selected graphics driver is unavailable"
        }
        return when (profile) {
            DesktopGraphicsProfile.VIRGL,
            DesktopGraphicsProfile.VIRGL_ANGLE,
            DesktopGraphicsProfile.VENUS_EXPERIMENTAL,
            -> virglLaunchProfile(profile, virglServerMode, rootfs)
            DesktopGraphicsProfile.GFXSTREAM_EXPERIMENTAL -> null
            DesktopGraphicsProfile.MALI_SPHAL_EXPERIMENTAL ->
                SphalProotLaunchProfile(
                    runtimeDirectory = SphalRuntimeInstaller.install(this),
                    maliLibrary = checkNotNull(SphalDeviceLibraries.maliLibrary()),
                    vulkanLibrary = SphalDeviceLibraries.vulkanLibrary(),
                    extraVendorDirectories = SphalDeviceLibraries.extraVendorDirectories(),
                )
            else -> EnvironmentProotLaunchProfile.from(profile)
        }
    }

    private fun logZinkRequirements(
        rootfs: File,
        socketDirectory: File,
        launchProfile: ProotLaunchProfile?,
        bootId: String?,
    ) {
        val profile = launchProfile as? VirglProotLaunchProfile ?: return
        if (profile.backend != VirglHostBackend.VENUS || profile.venusGuestRuntime == null) return
        val checker = "${VenusGuestRuntimeInstaller.GUEST_DIRECTORY}/bin/zink_check_requirements"
        val launch =
            ProotApplicationLaunchBuilder.create(
                context = this,
                runtime = ProotRuntimeInstaller.install(this),
                rootfs = rootfs,
                x11SocketDirectory = socketDirectory,
                application =
                    LinuxApplication(
                        id = "udroid-zink-requirements",
                        name = "Zink requirements",
                        genericName = null,
                        comment = null,
                        executable = "/usr/bin/timeout",
                        arguments = listOf("5s", checker),
                        iconName = null,
                        iconPath = null,
                        desktopFilePath = "",
                        desktopFileGuestPath = "",
                        workingDirectory = "/root",
                        categories = emptyList(),
                        terminal = true,
                    ),
                launchProfile = profile,
            )
        app.journal.appendCommand(
            component = "graphics",
            command = launch.command,
            bootId = bootId,
            fields = mapOf("probe" to "zink_check_requirements", "rootfs" to rootfs.name),
        )
        val process =
            ProcessBuilder(launch.command)
                .directory(launch.workingDirectory)
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment().putAll(launch.environment)
                }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        val results = parseZinkRequirements(output)
        val highest = results.lastOrNull { it.supported }
        val summary =
            when {
                exitCode != 0 -> "Zink requirements probe failed with exit code $exitCode"
                highest == null -> "Venus does not satisfy the minimum Zink profile"
                else -> "Highest supported Zink profile: ${highest.label}"
            }
        app.journal.append(
            component = "graphics",
            severity = if (exitCode != 0 || highest == null) "warning" else "info",
            event = "zink_requirements",
            message = summary,
            bootId = bootId,
            fields = mapOf("report" to output.trim(), "rootfs" to rootfs.name),
        )
        results.forEach { result ->
            app.journal.append(
                component = "graphics",
                severity = if (result.supported) "debug" else "info",
                event = "zink_profile",
                message = "${result.label}: ${if (result.supported) "supported" else "unsupported"}",
                bootId = bootId,
                fields = mapOf("profile" to result.profile),
            )
        }
    }

    private fun closeVirglHost() {
        synchronized(virglHostLock) {
            ownedVirglHosts.values.forEach(VirglHostController::close)
            ownedVirglHosts.clear()
        }
    }

    private fun handleVirglHostExit(
        backend: VirglHostBackend,
        host: VirglHostController,
        failure: VirglHostSnapshot,
    ) {
        if (ownedVirglHosts[backend] !== host) return
        app.journal.append(
            component = "virgl",
            severity = "error",
            event = "host_process_lost",
            message = failure.detail,
            bootId = app.runtimeState.current().bootId,
        )
        mainHandler.post {
            if (!ownedVirglHosts.remove(backend, host)) return@post
            ownedDesktop.get()?.takeIf {
                VirglHostBackend.from(it.graphicsProfile) == backend
            }?.let {
                stopDesktopProcess(restarting = false)
            }
            virglApplicationBackends.entries
                .filter { it.value == backend }
                .map { it.key }
                .forEach { applicationId ->
                    if (virglApplicationBackends.remove(applicationId, backend)) {
                        applicationProcesses.remove(applicationId)?.let(::stopApplication)
                    }
                }
            host.close()
        }
    }

    private fun handleGfxstreamHostExit(
        host: GfxstreamHostController,
        failure: GfxstreamHostSnapshot,
    ) {
        app.journal.append(
            component = "gfxstream",
            severity = "error",
            event = "host_process_lost",
            message = failure.detail,
            bootId = app.runtimeState.current().bootId,
        )
        mainHandler.post {
            if (ownedGfxstreamHost.get() !== host) return@post
            val desktop = ownedDesktop.get()
            if (desktop?.gfxstreamHost === host && desktop.process.isAlive) {
                terminateDesktopProcess(desktop, OsConstants.SIGTERM)
                mainHandler.postDelayed(
                    {
                        if (ownedDesktop.get() === desktop && desktop.process.isAlive) {
                            app.journal.append(
                                component = "desktop",
                                severity = "warning",
                                event = "desktop_force_stop",
                                message =
                                    "${desktop.environment.name} did not exit after gfxstream host loss",
                                bootId = app.runtimeState.current().bootId,
                                fields = mapOf("rootfs" to desktop.rootfsName),
                            )
                            terminateDesktopProcess(desktop, OsConstants.SIGKILL)
                        }
                    },
                    GRACEFUL_STOP_TIMEOUT_MS,
                )
            } else {
                releaseGfxstreamHost(host)
            }
        }
    }

    private fun reportDisplayOwner(rootfsName: String?, environmentName: String?) {
        val message = "${environmentName ?: "A desktop"} in $rootfsName owns display :0. Stop that desktop first."
        publishState(app.runtimeState.update { it.copy(desktop = it.desktop.copy(message = message)) })
    }

    private fun publishDesktopFailure(
        request: DesktopLaunchRequest,
        message: String,
    ) {
        pendingDesktopRestart.set(null)
        publishState(
            app.runtimeState.update {
                it.copy(
                    desktop =
                        DesktopSessionSnapshot(
                            phase = DesktopSessionPhase.CRASHED,
                            rootfsName = request.rootfsName,
                            environmentId = request.environment.id,
                            environmentName = request.environment.name,
                            message = message,
                        ),
                )
            },
        )
        app.journal.append(
            component = "desktop",
            severity = "error",
            event = "desktop_start_failed",
            message = message,
            bootId = app.runtimeState.current().bootId,
            fields =
                mapOf(
                    "rootfs" to request.rootfsName,
                    "environment_id" to request.environment.id,
                ),
        )
    }

    private fun wrapWithPidFile(
        command: List<String>,
        pidFile: File,
    ): List<String> =
        buildList {
            add("/system/bin/setsid")
            add("/system/bin/sh")
            add("-c")
            add("printf '%s' \"\$\$\" > \"\$1\"; shift; exec \"\$@\"")
            add("udroid-desktop-host")
            add(pidFile.absolutePath)
            addAll(command)
        }

    private fun awaitHostPid(pidFile: File): Int? {
        repeat(50) {
            pidFile
                .takeIf(File::isFile)
                ?.let { file ->
                    file.readText().trim().toIntOrNull()?.let { return it }
                }
            Thread.sleep(20)
        }
        return null
    }

    private fun terminateDesktopProcess(
        owned: OwnedDesktopProcess,
        signal: Int,
    ) {
        signalHostSession(owned.hostPid, signal)
        try {
            Os.kill(-owned.hostPid, signal)
        } catch (error: ErrnoException) {
            if (error.errno != OsConstants.ESRCH) {
                app.journal.append(
                    component = "desktop",
                    severity = "warning",
                    event = "desktop_signal_failed",
                    message = error.message ?: "Could not signal desktop process",
                    bootId = app.runtimeState.current().bootId,
                    fields =
                        mapOf(
                            "rootfs" to owned.rootfsName,
                            "host_pid" to owned.hostPid,
                            "signal" to signal,
                        ),
                )
            }
        }
        if (signal == OsConstants.SIGKILL) owned.pidFile.delete()
    }

    private fun startRuntime(
        requestedRootfsName: String? = null,
        audioConfiguration: AudioConfiguration =
            effectiveAudioConfiguration(requestedRootfsName, allowMicrophone = false),
    ) {
        if (terminalTabs.size() > 0) {
            if (requestedRootfsName != null) {
                openTerminal(requestedRootfsName, newTab = false) { result ->
                    result.onFailure { error ->
                        publishState(app.runtimeState.update { it.copy(message = error.message ?: "Could not open terminal") })
                    }
                }
            }
            return
        }
        nextTerminalNumber = 1

        val bootId = UUID.randomUUID().toString()
        publishState(
            app.runtimeState.update {
                RuntimeSnapshot(
                    phase = RuntimePhase.STARTING,
                    desiredRunning = true,
                    bootId = bootId,
                    message = "Preparing the installed Linux terminal",
                )
            },
        )
        app.journal.append(
            component = "supervisor",
            severity = "info",
            event = "terminal_start_requested",
            message = "Starting a supervised Linux terminal generation",
            bootId = bootId,
        )

        runCatching {
            check(requestedRootfsName == null || app.rootfsRegistry.maintenanceRootfs != requestedRootfsName) {
                "This Linux filesystem is being changed"
            }
            val runtime = ProotRuntimeInstaller.install(this)
            val rootfs = InstalledRootfsResolver.resolve(this, requestedRootfsName)
            val graphicsProfile = desktopConfigurationStore.loadGraphicsProfile(rootfs.name)
            val virglServerMode = desktopConfigurationStore.loadVirglServerMode(rootfs.name)
            runCatching { audioController.apply(audioConfiguration, bootId) }
                .onFailure { error ->
                    app.journal.append(
                        component = "audio",
                        severity = "error",
                        event = "server_start_failed",
                        message = error.message ?: "PulseAudio failed to start",
                        bootId = bootId,
                        fields = mapOf("exception" to error.javaClass.name),
                    )
                }
            val displayMode = sessionDisplayModeStore.load(rootfs.name)
            val waylandRuntimeDirectory =
                if (displayMode == SessionDisplayMode.WAYLAND) {
                    ensureWaylandRuntimeDirectory()
                } else {
                    null
                }
            val x11SocketDirectory =
                if (displayMode == SessionDisplayMode.WAYLAND) {
                    null
                } else {
                    x11Controller.start(rootfs, bootId)
                }
            ProotTerminalLaunchBuilder.create(
                context = this,
                runtime = runtime,
                rootfs = rootfs,
                x11SocketDirectory = x11SocketDirectory,
                audioEndpoint = audioController.endpoint(),
                launchProfile = graphicsLaunchProfile(graphicsProfile, virglServerMode, rootfs),
                waylandRuntimeDirectory = waylandRuntimeDirectory,
            )
        }.mapCatching { launch ->
            app.journal.appendCommand(
                component = "terminal",
                command = launch.arguments.toList(),
                bootId = bootId,
                fields =
                    mapOf(
                        "rootfs" to launch.rootfs.name,
                        "working_directory" to launch.workingDirectory,
                    ),
            )
            launch to createTerminalSession(launch)
        }.onSuccess { (launch, tab) ->
            attachActiveTerminalToViews()
            val session = tab.value
            val running =
                app.runtimeState.update {
                    it.copy(
                        phase = RuntimePhase.RUNNING,
                        desiredRunning = true,
                        message = "${tab.title} is running · PID ${session.pid}",
                        childPid = session.pid.toLong(),
                        rootfsName = launch.rootfs.name,
                    )
                }
            publishState(running)
            updateNotification("Linux terminal is running")
            app.journal.append(
                component = "terminal",
                severity = "info",
                event = "session_started",
                message = "Interactive Linux terminal started",
                bootId = bootId,
                fields =
                    mapOf(
                        "pid" to session.pid,
                        "rootfs" to launch.rootfs.name,
                        "tab_id" to tab.id,
                        "mounts" to launch.mounts.joinToString { it.argument },
                        "terminal" to "termux-v0.118.3",
                    ),
            )
        }.onFailure { error ->
            val failed =
                app.runtimeState.update {
                    it.copy(
                        phase = RuntimePhase.CRASHED,
                        desiredRunning = false,
                        message = error.message ?: error.javaClass.simpleName,
                        childPid = null,
                    )
                }
            publishState(failed)
            app.journal.append(
                component = "supervisor",
                severity = "error",
                event = "terminal_start_failed",
                message = failed.message,
                bootId = bootId,
                fields = mapOf("exception" to error.javaClass.name),
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createTerminalSession(launch: ProotTerminalLaunch): TerminalTab<TerminalSession> {
        configureTerminalColors()
        val session =
            TerminalSession(
                launch.executable,
                launch.workingDirectory,
                launch.arguments,
                launch.environment,
                TRANSCRIPT_ROWS,
                terminalClient,
            )
        session.mSessionName = launch.rootfs.name
        val title =
            if (terminalTabs.all().none { it.rootfsName == launch.rootfs.name }) {
                terminalDistroTitle(launch.rootfs.name)
            } else {
                "Terminal ${nextTerminalNumber++}"
            }
        val tab =
            TerminalTab(
                id = session.mHandle,
                defaultTitle = title,
                rootfsName = launch.rootfs.name,
                value = session,
                workingDirectory = launch.guestWorkingDirectory,
            )
        terminalTabs.add(tab)
        try {
            session.updateSize(
                DEFAULT_COLUMNS,
                DEFAULT_ROWS,
                DEFAULT_CELL_WIDTH_PX,
                DEFAULT_CELL_HEIGHT_PX,
            )
            check(session.pid > 0) { "Termux did not return a terminal child PID" }
            tab.hostSessionId = session.pid
        } catch (error: Throwable) {
            terminalTabs.remove(tab.id)
            if (session.pid > 0) session.finishIfRunning()
            throw error
        }
        return tab
    }

    private fun attachActiveTerminalToViews() {
        val session = currentTerminalSession() ?: return
        attachedViews.forEach { view ->
            if (view.mTermSession !== session) view.attachSession(session)
            view.onScreenUpdated()
        }
    }

    private fun publishTerminalTabState(message: String) {
        val active = terminalTabs.active()
        val next =
            app.runtimeState.update {
                it.copy(
                    phase = if (active == null) it.phase else RuntimePhase.RUNNING,
                    desiredRunning = active != null || it.desiredRunning,
                    message = message,
                    childPid = active?.value?.pid?.takeIf { pid -> pid > 0 }?.toLong(),
                    rootfsName = active?.rootfsName ?: it.rootfsName,
                )
            }
        publishState(next)
    }

    private fun configureTerminalColors(
        profile: TerminalColorProfile = TerminalProfileStore(this).load().selectedProfile,
    ) {
        TerminalColors.COLOR_SCHEME.updateWith(
            Properties().apply {
                setProperty("foreground", formatTerminalColor(profile.foreground))
                setProperty("background", formatTerminalColor(profile.background))
                setProperty("cursor", formatTerminalColor(profile.cursor))
                profile.ansiColors.forEachIndexed { index, color ->
                    setProperty("color$index", formatTerminalColor(color))
                }
            },
        )
    }

    private fun handleSessionFinished(session: TerminalSession) {
        val tab = terminalTabs.findByValue(session) ?: return
        val individuallyClosed = tab.closeState != TerminalTabCloseState.OPEN
        if (individuallyClosed) signalHostSession(tab.hostSessionId, OsConstants.SIGKILL)
        terminalTabs.remove(tab.id)
        val exitCode = session.exitStatus
        val beforeExit = app.runtimeState.current()
        val expected = !beforeExit.desiredRunning || beforeExit.phase == RuntimePhase.STOPPING
        if (!expected && exitCode != 0) {
            val output = session.emulator?.screen?.transcriptText?.takeLast(4096).orEmpty().trim()
            if (output.isNotEmpty()) {
                app.journal.append(
                    component = "terminal",
                    severity = "error",
                    event = "session_output",
                    message = output,
                    bootId = beforeExit.bootId,
                    fields = mapOf("exit_code" to exitCode),
                )
            }
        }

        if (terminalTabs.size() > 0) {
            attachActiveTerminalToViews()
            val active = terminalTabs.active()
            val detail =
                if (individuallyClosed || expected) {
                    "${tab.title} closed · ${terminalTabs.size()} tab(s) remaining"
                } else {
                    "${tab.title} exited with code $exitCode · ${terminalTabs.size()} tab(s) remaining"
                }
            if (beforeExit.phase == RuntimePhase.STOPPING) {
                publishState(
                    app.runtimeState.update {
                        it.copy(
                            message = "Stopping ${terminalTabs.size()} remaining terminal tab(s)",
                            childPid = active?.value?.pid?.takeIf { pid -> pid > 0 }?.toLong(),
                        )
                    },
                )
            } else {
                publishTerminalTabState(detail)
            }
            app.journal.append(
                component = "terminal",
                severity = if (individuallyClosed || expected) "info" else "error",
                event = if (individuallyClosed || expected) "tab_closed" else "tab_crashed",
                message =
                    if (individuallyClosed || expected) {
                        "Terminal tab closed"
                    } else {
                        "Terminal tab exited unexpectedly with code $exitCode"
                    },
                bootId = beforeExit.bootId,
                fields =
                    mapOf(
                        "tab_id" to tab.id,
                        "title" to tab.title,
                        "exit_code" to exitCode,
                        "active_tab_id" to active?.id,
                        "remaining_tabs" to terminalTabs.size(),
                    ),
            )
            updateNotification("${terminalTabs.size()} Linux terminal tabs are running")
            return
        }

        attachedViews.forEach(TerminalView::onScreenUpdated)
        pendingDesktopRestart.set(null)
        stopDesktopProcess(restarting = false)
        val next =
            app.runtimeState.update { RuntimeStateMachine.afterProcessExit(it, exitCode) }
        stopApplicationProcesses()
        closeVirglHost()
        x11Controller.stop(beforeExit.bootId)
        stopWaylandSession()
        audioController.stop(beforeExit.bootId)
        publishState(next)
        app.journal.append(
            component = "terminal",
            severity = if (expected) "info" else "error",
            event = if (expected) "session_stopped" else "session_crashed",
            message = next.message,
            bootId = beforeExit.bootId,
            fields = mapOf("exit_code" to exitCode),
        )
        updateNotification(next.message)
        if (expected) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopRuntime(userRequested: Boolean) {
        val current = app.runtimeState.current()
        pendingDesktopRestart.set(null)
        stopDesktopProcess(restarting = false)
        stopApplicationProcesses()
        closeVirglHost()
        x11Controller.stop(current.bootId)
        stopWaylandSession()
        audioController.stop(current.bootId)
        val stopping =
            app.runtimeState.update {
                it.copy(
                    phase = RuntimePhase.STOPPING,
                    desiredRunning = false,
                    message =
                        if (userRequested) {
                            "Stopping the Linux terminal"
                        } else {
                            "Supervisor is shutting down"
                        },
                )
            }
        publishState(stopping)
        app.journal.append(
            component = "supervisor",
            severity = "info",
            event = "terminal_stop_requested",
            message = stopping.message,
            bootId = current.bootId,
            fields = mapOf("user_requested" to userRequested),
        )

        val sessions = terminalTabs.all()
        if (sessions.isEmpty()) {
            publishStoppedState()
            return
        }
        sessions.forEach { tab ->
            terminalTabs.beginClose(tab.id)
            terminateTerminalTab(tab)
        }
    }

    private fun terminateTerminalTab(tab: TerminalTab<TerminalSession>) {
        val session = tab.value
        if (!session.isRunning || session.pid < 1) {
            handleSessionFinished(session)
            return
        }
        signalHostSession(tab.hostSessionId, OsConstants.SIGTERM)
        try {
            Os.kill(session.pid, OsConstants.SIGTERM)
        } catch (error: ErrnoException) {
            app.journal.append(
                component = "supervisor",
                severity = "warning",
                event = "terminal_sigterm_failed",
                message = error.message ?: "Could not signal ${tab.title}",
                bootId = app.runtimeState.current().bootId,
                fields = mapOf("tab_id" to tab.id, "child_pid" to session.pid),
            )
            forceCloseTerminalTab(tab, session)
            return
        }
        mainHandler.postDelayed(
            {
                if (terminalTabs.get(tab.id)?.value === session && session.isRunning) {
                    forceCloseTerminalTab(tab, session)
                }
            },
            GRACEFUL_STOP_TIMEOUT_MS,
        )
    }

    private fun forceCloseTerminalTab(
        tab: TerminalTab<TerminalSession>,
        session: TerminalSession,
    ) {
        if (terminalTabs.get(tab.id)?.value !== session || !session.isRunning) return
        terminalTabs.markForceClosing(tab.id)
        publishTerminalCloseState("${tab.title} did not close; forcing it to stop")
        app.journal.append(
            component = "supervisor",
            severity = "warning",
            event = "terminal_force_stop",
            message = "${tab.title} did not exit after SIGTERM; forcing it to stop",
            bootId = app.runtimeState.current().bootId,
            fields = mapOf("tab_id" to tab.id, "child_pid" to session.pid),
        )
        signalHostSession(tab.hostSessionId, OsConstants.SIGKILL)
        session.finishIfRunning()
        mainHandler.postDelayed(
            {
                if (terminalTabs.get(tab.id)?.value === session && session.isRunning) {
                    val message = "${tab.title} is still running after force stop"
                    terminalTabs.markCloseFailed(tab.id, message)
                    publishTerminalCloseState(message)
                    app.journal.append(
                        component = "supervisor",
                        severity = "error",
                        event = "terminal_stop_failed",
                        message = message,
                        bootId = app.runtimeState.current().bootId,
                        fields = mapOf("tab_id" to tab.id, "child_pid" to session.pid),
                    )
                }
            },
            FORCE_STOP_TIMEOUT_MS,
        )
    }

    private fun publishTerminalCloseState(message: String) {
        publishState(app.runtimeState.update { it.copy(message = message) })
    }

    private fun scheduleTerminalTabsChanged() {
        if (terminalTabsRefreshPending) return
        terminalTabsRefreshPending = true
        mainHandler.postDelayed(
            {
                terminalTabsRefreshPending = false
                sendBroadcast(
                    Intent(ACTION_TERMINAL_TABS_CHANGED).setPackage(packageName),
                )
            },
            TERMINAL_TITLE_REFRESH_INTERVAL_MS,
        )
    }

    private fun publishStoppedState() {
        terminalTabs.clear()
        val stopped =
            app.runtimeState.update {
                it.copy(
                    phase = RuntimePhase.STOPPED,
                    desiredRunning = false,
                    message = "uDroid terminal is stopped",
                    childPid = null,
                    heartbeatSequence = null,
                    rootfsName = null,
                    desktop = DesktopSessionSnapshot(),
                )
            }
        publishState(stopped)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishState(snapshot: RuntimeSnapshot) {
        sendBroadcast(
            Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_PHASE, snapshot.phase.name)
                .putExtra(EXTRA_UPDATED_AT, snapshot.updatedAtEpochMs),
        )
    }

    private fun logTerminal(
        priority: Int,
        tag: String,
        message: String,
    ) {
        Log.println(priority, tag, message)
    }

    private fun drainApplicationOutput(
        appKey: Pair<String, String>,
        application: LinuxApplication,
        process: Process,
    ) {
        applicationExecutor.execute {
            var outputLines = 0
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
                    lines.forEach { line ->
                        when {
                            outputLines < MAX_APP_OUTPUT_LINES ->
                                app.journal.append(
                                    component = "linux-app",
                                    severity = "debug",
                                    event = "app_output",
                                    message = line.take(MAX_APP_OUTPUT_CHARS),
                                    bootId = app.runtimeState.current().bootId,
                                    fields = mapOf("desktop_id" to application.id),
                                )
                            outputLines == MAX_APP_OUTPUT_LINES ->
                                app.journal.append(
                                    component = "linux-app",
                                    severity = "warning",
                                    event = "app_output_suppressed",
                                    message = "Further ${application.name} output is suppressed",
                                    bootId = app.runtimeState.current().bootId,
                                    fields = mapOf("desktop_id" to application.id),
                                )
                        }
                        outputLines++
                    }
                }
            }.onFailure { error ->
                val replaced = applicationProcesses[appKey]?.process !== process
                if (!replaced && process.isAlive) {
                    runCatching {
                        app.journal.append(
                            component = "linux-app",
                            severity = "warning",
                            event = "app_output_failed",
                            message =
                                "Could not read ${application.name} output: " +
                                    (error.message ?: error.javaClass.simpleName),
                            bootId = app.runtimeState.current().bootId,
                            fields = mapOf("desktop_id" to application.id),
                        )
                    }
                }
            }
        }
        applicationExecutor.execute processWait@{
            val exitCode =
                try {
                    process.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@processWait
                }
            val owned = applicationProcesses[appKey]
            if (owned?.process === process && applicationProcesses.remove(appKey, owned)) {
                virglApplicationBackends -= appKey
                mainHandler.post { scheduleTerminalTabsChanged() }
            }
            app.journal.append(
                component = "linux-app",
                severity = if (exitCode == 0) "info" else "warning",
                event = "app_exited",
                message = "${application.name} exited with $exitCode",
                bootId = app.runtimeState.current().bootId,
                fields =
                    mapOf(
                        "desktop_id" to application.id,
                        "exit_code" to exitCode,
                    ),
            )
        }
    }

    private fun stopApplication(app: OwnedApplication) {
        if (app.process.isAlive) {
            signalHostSession(app.sessionId, OsConstants.SIGKILL)
            app.process.destroyForcibly()
        }
    }

    // A PTY session can have a separate process group for every shell job.
    private fun signalHostSession(sessionId: Int, signal: Int) {
        if (sessionId <= 1) return
        runCatching {
            val status = ProcessBuilder(
                "/system/bin/toybox", "pkill", "-s", sessionId.toString(), "-l",
                if (signal == OsConstants.SIGKILL) "KILL" else "TERM", ".*",
            ).start().waitFor()
            check(status == 0 || status == 1) { "pkill exited with status $status" }
        }.onFailure { Log.w("uDroidRuntime", "Could not signal Linux session $sessionId", it) }
    }

    private fun stopApplicationsForRootfs(rootfsName: String) {
        synchronized(applicationProcesses) {
            applicationProcesses.keys
                .filter { it.first == rootfsName }
                .forEach { key ->
                    applicationProcesses.remove(key)?.let(::stopApplication)
                }
        }
    }

    private fun stopApplicationProcesses() {
        synchronized(applicationProcesses) {
            applicationGeneration++
            applicationProcesses.values.forEach(::stopApplication)
            applicationProcesses.clear()
        }
        virglApplicationBackends.clear()
    }

    private fun shellQuote(argument: String): String =
        "'${argument.replace("'", "'\"'\"'")}'"

    private fun createNotificationChannel() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    "Linux sessions",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Terminal, desktop, and audio status"
                },
            )
    }

    private fun effectiveAudioConfiguration(
        rootfsName: String?,
        allowMicrophone: Boolean,
    ): AudioConfiguration {
        val resolvedName =
            rootfsName
                ?: runCatching { app.rootfsRegistry.active()?.name }.getOrNull()
                ?: return AudioConfiguration()
        val saved = audioConfigurationStore.load(resolvedName)
        val microphoneGranted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        return saved.copy(
            microphoneEnabled =
                saved.microphoneEnabled && allowMicrophone && microphoneGranted,
        )
    }

    private fun startRuntimeForeground(
        text: String,
        configuration: AudioConfiguration,
    ) {
        val type =
            when {
                Build.VERSION.SDK_INT >= 34 -> {
                    var value = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    if (configuration.outputEnabled) {
                        value = value or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    }
                    if (configuration.microphoneEnabled) {
                        value = value or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                    value
                }
                Build.VERSION.SDK_INT >= 30 -> {
                    var value = 0
                    if (configuration.outputEnabled) {
                        value = value or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    }
                    if (configuration.microphoneEnabled) {
                        value = value or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                    value
                }
                Build.VERSION.SDK_INT >= 29 -> {
                    if (configuration.outputEnabled) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    } else {
                        0
                    }
                }
                else -> 0
            }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(text),
            type,
        )
    }

    private fun notification(text: String): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val stopIntent =
            PendingIntent.getActivity(
                this,
                1,
                Intent(this, MainActivity::class.java)
                    .setAction(ACTION_CONFIRM_STOP)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Linux session")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Stop all sessions", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        if (
            android.os.Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(text))
        }
    }

    inner class RuntimeBinder : Binder() {
        fun service(): RuntimeSupervisorService = this@RuntimeSupervisorService
    }

    companion object {
        const val ACTION_STATE_CHANGED = "org.randomcoder.udroid.action.STATE_CHANGED"
        const val ACTION_TERMINAL_TABS_CHANGED =
            "org.randomcoder.udroid.action.TERMINAL_TABS_CHANGED"
        const val EXTRA_PHASE = "phase"
        const val EXTRA_UPDATED_AT = "updated-at"
        const val ACTION_CONFIRM_STOP = "org.randomcoder.udroid.action.CONFIRM_STOP"
        const val EXTRA_ROOTFS_NAME = "rootfs-name"

        private const val ACTION_START_RUNTIME =
            "org.randomcoder.udroid.action.START_RUNTIME"
        private const val ACTION_STOP_RUNTIME =
            "org.randomcoder.udroid.action.STOP_RUNTIME"
        private const val NOTIFICATION_CHANNEL = "runtime-supervisor"
        private const val NOTIFICATION_ID = 1001
        private const val GRACEFUL_STOP_TIMEOUT_MS = 3_000L
        private const val FORCE_STOP_TIMEOUT_MS = 3_000L
        private const val TERMINAL_TITLE_REFRESH_INTERVAL_MS = 50L
        private const val TRANSCRIPT_ROWS = 8_000
        private const val DEFAULT_COLUMNS = 80
        private const val DEFAULT_ROWS = 24
        private const val DEFAULT_CELL_WIDTH_PX = 10
        private const val DEFAULT_CELL_HEIGHT_PX = 20
        private const val MAX_APP_OUTPUT_CHARS = 2_000
        private const val MAX_APP_OUTPUT_LINES = 200
        private const val MAX_DESKTOP_OUTPUT_LINES = 400
        private const val DISPLAY_NUMBER = 0

        fun start(
            context: Context,
            rootfsName: String? = null,
        ) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RuntimeSupervisorService::class.java)
                    .setAction(ACTION_START_RUNTIME)
                    .apply {
                        if (rootfsName != null) putExtra(EXTRA_ROOTFS_NAME, rootfsName)
                    },
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, RuntimeSupervisorService::class.java)
                    .setAction(ACTION_STOP_RUNTIME),
            )
        }
    }

    private data class OwnedApplication(val process: Process, val sessionId: Int)

    private data class WaylandGuestProcess(val process: Process, val hostPid: Int)

    private data class DesktopLaunchRequest(
        val rootfsName: String,
        val environment: DesktopEnvironment,
        val configuration: DesktopConfiguration,
    )

    private data class OwnedDesktopProcess(
        val process: Process,
        val hostPid: Int,
        val pidFile: File,
        val rootfsName: String,
        val environment: DesktopEnvironment,
        val gfxstreamHost: GfxstreamHostController?,
        val graphicsProfile: DesktopGraphicsProfile,
        val mounts: List<ResolvedProotMount>,
    )
}

private fun TerminalCursorStyle.emulatorValue(): Int =
    when (this) {
        TerminalCursorStyle.BLOCK -> TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
        TerminalCursorStyle.BAR -> TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR
        TerminalCursorStyle.UNDERLINE -> TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE
    }
