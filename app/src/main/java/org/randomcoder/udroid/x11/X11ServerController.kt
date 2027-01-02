package org.randomcoder.udroid.x11

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import org.randomcoder.udroid.runtime.EventJournal
import java.io.File

class X11ServerController(
    private val context: Context,
    private val journal: EventJournal,
) {
    private val replyMessenger =
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    X11ServerProtocol.MESSAGE_STATUS -> recordStatus(message.data)
                    X11ServerProtocol.MESSAGE_RENDERER -> receiveRenderer(message.data)
                    else -> return@Handler false
                }
                true
            },
        )
    private var server: Messenger? = null
    private var bound = false
    private var pendingStart: StartRequest? = null
    private var rendererCallback: ((ParcelFileDescriptor?) -> Unit)? = null
    private val readyCallbacks = mutableListOf<(File?) -> Unit>()
    private var rendererRequestInFlight = false
    var failureDetail: String? = null
        private set
    private var ready = false

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder,
            ) {
                server = Messenger(binder)
                pendingStart?.let(::sendStart)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                server = null
                ready = false
                rendererRequestInFlight = false
                rendererCallback?.invoke(null)
                rendererCallback = null
                pendingStart?.let { request ->
                    journal.append(
                        component = "x11",
                        severity = "error",
                        event = "server_process_lost",
                        message = "Embedded X11 process disconnected",
                        bootId = request.bootId,
                    )
                }
                // Fail any waiters so the owner can shut down cleanly instead of
                // hanging forever in STARTING.
                readyCallbacks.toList().also(readyCallbacks::removeAll).forEach { it(null) }
            }

            override fun onBindingDied(name: ComponentName) {
                onServiceDisconnected(name)
                stop(pendingStart?.bootId)
            }
        }

    fun start(
        rootfs: File,
        bootId: String,
    ): File {
        val runtimeDirectory = X11RuntimePaths.runtimeDirectory(context)
        val socketDirectory = X11RuntimePaths.socketDirectory(context)
        check(socketDirectory.mkdirs() || socketDirectory.isDirectory) {
            "Could not prepare the private X11 socket directory"
        }
        // Preferred XKB source; X11ServerService falls back to the bundled
        // xkeyboard-config tree when the distro does not ship one.
        val xkbRoot = File(rootfs, "usr/share/X11/xkb")
        val request = StartRequest(runtimeDirectory, xkbRoot, bootId)
        failureDetail = null
        ready = false
        pendingStart = request

        journal.append(
            component = "x11",
            severity = "info",
            event = "server_start_requested",
            message = "Requesting embedded Termux:X11 display :0",
            bootId = bootId,
            fields =
                mapOf(
                    "protocol_version" to X11ServerProtocol.VERSION,
                    "socket" to X11RuntimePaths.displaySocket(context).absolutePath,
                ),
        )

        if (server != null) {
            sendStart(request)
        } else if (!bound) {
            bound =
                context.bindService(
                    Intent(context, X11ServerService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
            check(bound) { "Android rejected the embedded X11 service binding" }
        }
        return socketDirectory
    }

    fun stop(bootId: String?) {
        server?.let { target ->
            runCatching {
                target.send(
                    Message.obtain(null, X11ServerProtocol.MESSAGE_STOP).apply {
                        arg1 = X11ServerProtocol.VERSION
                        replyTo = replyMessenger
                        data =
                            Bundle().apply {
                                putString(X11ServerProtocol.KEY_BOOT_ID, bootId)
                            }
                    },
                )
            }
        }
        if (bound) {
            runCatching { context.unbindService(connection) }
            bound = false
        }
        server = null
        pendingStart = null
        ready = false
        rendererRequestInFlight = false
        rendererCallback?.invoke(null)
        rendererCallback = null
        readyCallbacks.toList().also(readyCallbacks::removeAll).forEach { it(null) }
    }

    fun updateSurface(surface: android.view.Surface?) {
        sendSurfaceMessage(X11ServerProtocol.MESSAGE_SURFACE, X11ServerProtocol.KEY_SURFACE, surface)
    }

    fun updateCursorSurface(surface: android.view.Surface?) {
        sendSurfaceMessage(
            X11ServerProtocol.MESSAGE_CURSOR_SURFACE,
            X11ServerProtocol.KEY_CURSOR_SURFACE,
            surface,
        )
    }

    private fun sendSurfaceMessage(
        what: Int,
        key: String,
        surface: android.view.Surface?,
    ) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, what).apply {
                    arg1 = X11ServerProtocol.VERSION
                    data =
                        Bundle().apply {
                            putParcelable(key, surface)
                        }
                },
            )
        }
    }

    fun requestRendererConnection(callback: (ParcelFileDescriptor?) -> Unit) {
        rendererCallback = callback
        if (ready && !rendererRequestInFlight) sendRendererRequest()
    }

    fun activeSocketDirectory(): File? =
        pendingStart
            ?.takeIf { ready }
            ?.let { X11RuntimePaths.socketDirectory(context) }
            ?.takeIf(File::isDirectory)

    fun whenReady(rootfs: File, bootId: String?, callback: (File?) -> Unit) {
        // Start the shared display on demand when no generation has requested it yet.
        if (pendingStart == null && (bootId == null || runCatching { start(rootfs, bootId) }.isFailure)) {
            pendingStart = null
            callback(null)
            return
        }
        whenReady(callback)
    }

    fun whenReady(callback: (File?) -> Unit) {
        val socketDirectory = activeSocketDirectory()
        if (socketDirectory != null) {
            callback(socketDirectory)
        } else {
            readyCallbacks += callback
        }
    }

    private fun sendStart(request: StartRequest) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, X11ServerProtocol.MESSAGE_START).apply {
                    arg1 = X11ServerProtocol.VERSION
                    replyTo = replyMessenger
                    data =
                        Bundle().apply {
                            putString(
                                X11ServerProtocol.KEY_RUNTIME_DIRECTORY,
                                request.runtimeDirectory.absolutePath,
                            )
                            putString(
                                X11ServerProtocol.KEY_XKB_ROOT,
                                request.xkbRoot.absolutePath,
                            )
                            putString(X11ServerProtocol.KEY_BOOT_ID, request.bootId)
                        }
                },
            )
        }.onFailure { error ->
            journal.append(
                component = "x11",
                severity = "error",
                event = "server_command_failed",
                message = error.message ?: "Could not command embedded X11",
                bootId = request.bootId,
                fields = mapOf("exception" to error.javaClass.name),
            )
        }
    }

    private fun recordStatus(data: Bundle) {
        val state = data.getString(X11ServerProtocol.KEY_STATE).orEmpty()
        val detail = data.getString(X11ServerProtocol.KEY_DETAIL).orEmpty()
        val bootId = data.getString(X11ServerProtocol.KEY_BOOT_ID)
        val fields =
            buildMap<String, Any?> {
                put("protocol_version", X11ServerProtocol.VERSION)
                put("server_pid", data.getInt(X11ServerProtocol.KEY_PID))
                data.getString(X11ServerProtocol.KEY_SOCKET_PATH)?.let {
                    put("socket", it)
                }
                if (data.containsKey(X11ServerProtocol.KEY_STARTUP_MILLIS)) {
                    put(
                        "startup_ms",
                        data.getLong(X11ServerProtocol.KEY_STARTUP_MILLIS),
                    )
                }
            }
        journal.append(
            component = "x11",
            severity = if (state == X11ServerProtocol.STATE_FAILED) "error" else "info",
            event = "server_$state",
            message = detail,
            bootId = bootId,
            fields = fields,
        )
        if (state == X11ServerProtocol.STATE_READY) {
            ready = true
            val socketDirectory = activeSocketDirectory()
            readyCallbacks.toList().also(readyCallbacks::removeAll).forEach {
                it(socketDirectory)
            }
            if (rendererCallback != null && !rendererRequestInFlight) {
                sendRendererRequest()
            }
        }
        if (state == X11ServerProtocol.STATE_FAILED) {
            failureDetail = detail
            ready = false
            rendererRequestInFlight = false
            rendererCallback?.invoke(null)
            rendererCallback = null
            readyCallbacks.toList().also(readyCallbacks::removeAll).forEach { it(null) }
            pendingStart = null
            if (bound) {
                runCatching { context.unbindService(connection) }
                bound = false
            }
            server = null
        }
    }

    private fun sendRendererRequest() {
        if (rendererRequestInFlight) return
        val target = server ?: return
        val request = pendingStart ?: return
        rendererRequestInFlight = true
        runCatching {
            target.send(
                Message.obtain(null, X11ServerProtocol.MESSAGE_GET_RENDERER).apply {
                    arg1 = X11ServerProtocol.VERSION
                    replyTo = replyMessenger
                    data =
                        Bundle().apply {
                            putString(X11ServerProtocol.KEY_BOOT_ID, request.bootId)
                        }
                },
            )
        }.onFailure {
            rendererRequestInFlight = false
            rendererCallback?.invoke(null)
            rendererCallback = null
        }
    }

    @Suppress("DEPRECATION")
    private fun receiveRenderer(data: Bundle) {
        rendererRequestInFlight = false
        val descriptor =
            data.getParcelable<ParcelFileDescriptor>(
                X11ServerProtocol.KEY_RENDERER_FD,
            )
        val callback = rendererCallback
        rendererCallback = null
        if (callback != null) callback(descriptor) else descriptor?.close()
        journal.append(
            component = "x11",
            severity = if (descriptor == null) "error" else "info",
            event = if (descriptor == null) "renderer_connection_failed" else "renderer_connected",
            message =
                data.getString(X11ServerProtocol.KEY_DETAIL)
                    ?: "Renderer connection FD delivered to the Android UI",
            bootId = data.getString(X11ServerProtocol.KEY_BOOT_ID),
        )
    }

    private data class StartRequest(
        val runtimeDirectory: File,
        val xkbRoot: File,
        val bootId: String,
    )
}
