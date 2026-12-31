package org.randomcoder.udroid.wayland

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
import android.util.Log
import android.view.Surface
import org.randomcoder.udroid.runtime.EventJournal
import java.io.File

class WaylandServerController(
    private val context: Context,
    private val journal: EventJournal,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val replyMessenger =
        Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    WaylandServerProtocol.MESSAGE_STATUS -> {
                        recordStatus(message.data)
                        true
                    }
                    else -> false
                }
            },
        )
    private var server: Messenger? = null
    private var bound = false
    private var pendingStart: StartRequest? = null
    private var ready = false
    private var readyRuntimeDirectory: File? = null
    private var pendingSurface: Surface? = null
    private var pendingWidth = 0
    private var pendingHeight = 0
    private val readyCallbacks = mutableListOf<(File?) -> Unit>()
    var failureDetail: String? = null
        private set
    private var stoppingForBootId: String? = null

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder,
            ) {
                Log.d(TAG, "Wayland service connected")
                server = Messenger(binder)
                pendingStart?.let(::sendStart)
                sendSurfaceIfReady()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                server = null
                bound = false
                fail("Embedded Wayland process disconnected")
            }

            override fun onBindingDied(name: ComponentName) {
                onServiceDisconnected(name)
                stop(pendingStart?.bootId)
            }
        }

    fun start(
        rootfs: File,
        bootId: String,
        width: Int,
        height: Int,
    ): File {
        val runtimeDirectory = WaylandRuntimePaths.runtimeDirectory(context)
        check(runtimeDirectory.mkdirs() || runtimeDirectory.isDirectory) {
            "Could not prepare the Wayland runtime directory"
        }
        val xkbRoot = WaylandRuntimePaths.xkbRoot(context, rootfs)
        val request = StartRequest(runtimeDirectory, xkbRoot, width, height, bootId)
        pendingStart = request
        ready = false
        readyRuntimeDirectory = null
        failureDetail = null
        stoppingForBootId = null
        journal.append(
            component = "wayland",
            severity = "info",
            event = "server_start_requested",
            message = "Requesting embedded Weston Wayland display",
            bootId = bootId,
            fields =
                mapOf(
                    "protocol_version" to WaylandServerProtocol.VERSION,
                    "socket" to WaylandRuntimePaths.displaySocket(context).absolutePath,
                ),
        )
        if (server != null) {
            sendStart(request)
            sendSurfaceIfReady()
        } else if (!bound) {
            bound =
                context.bindService(
                    Intent(context, WaylandServerService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
            check(bound) { "Android rejected the embedded Wayland service binding" }
        }
        return runtimeDirectory
    }


    fun pointerMotion(dx: Double, dy: Double) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_POINTER_MOTION).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    data =
                        Bundle().apply {
                            putDouble(WaylandServerProtocol.KEY_DELTA_X, dx)
                            putDouble(WaylandServerProtocol.KEY_DELTA_Y, dy)
                        }
                },
            )
        }
    }

    fun pointerButton(button: Int, pressed: Boolean) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_POINTER_BUTTON).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    data =
                        Bundle().apply {
                            putInt(WaylandServerProtocol.KEY_BUTTON, button)
                            putBoolean(WaylandServerProtocol.KEY_PRESSED, pressed)
                        }
                },
            )
        }
    }

    fun key(keycode: Int, pressed: Boolean) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_KEY).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    data =
                        Bundle().apply {
                            putInt(WaylandServerProtocol.KEY_KEYCODE, keycode)
                            putBoolean(WaylandServerProtocol.KEY_PRESSED, pressed)
                        }
                },
            )
        }
    }

    fun updateSurface(
        surface: Surface?,
        width: Int,
        height: Int,
    ) {
        pendingSurface = surface
        pendingWidth = width
        pendingHeight = height
        sendSurfaceIfReady()
    }

    fun stop(bootId: String?) {
        stoppingForBootId = bootId
        server?.let { target ->
            runCatching {
                target.send(
                    Message.obtain(null, WaylandServerProtocol.MESSAGE_STOP).apply {
                        arg1 = WaylandServerProtocol.VERSION
                        replyTo = replyMessenger
                        data =
                            Bundle().apply {
                                putString(WaylandServerProtocol.KEY_BOOT_ID, bootId)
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
        readyRuntimeDirectory = null
        pendingSurface = null
        pendingWidth = 0
        pendingHeight = 0
        val callbacks = readyCallbacks.toList()
        readyCallbacks.clear()
        callbacks.forEach { it(null) }
    }

    fun whenReady(callback: (File?) -> Unit) {
        if (ready) {
            val directory = readyRuntimeDirectory?.takeIf { it.isDirectory }
            callback(directory)
            return
        }
        val detail = failureDetail
        if (detail != null && server == null) {
            callback(null)
            return
        }
        readyCallbacks += callback
    }

    fun activeRuntimeDirectory(): File? =
        readyRuntimeDirectory?.takeIf { ready && it.isDirectory }

    private fun sendStart(request: StartRequest) {
        val target = server ?: return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_START).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    replyTo = replyMessenger
                    data =
                        Bundle().apply {
                            putString(
                                WaylandServerProtocol.KEY_RUNTIME_DIRECTORY,
                                request.runtimeDirectory.absolutePath,
                            )
                            putString(
                                WaylandServerProtocol.KEY_XKB_ROOT,
                                request.xkbRoot.absolutePath,
                            )
                            putString(WaylandServerProtocol.KEY_BOOT_ID, request.bootId)
                            putInt(WaylandServerProtocol.KEY_WIDTH, request.width)
                            putInt(WaylandServerProtocol.KEY_HEIGHT, request.height)
                            putInt(WaylandServerProtocol.KEY_REFRESH, 60_000)
                        }
                },
            )
        }.onFailure { fail("Could not request embedded Weston start", error = it) }
    }

    private fun sendSurfaceIfReady() {
        val target = server ?: return
        if (pendingStart == null) return
        runCatching {
            target.send(
                Message.obtain(null, WaylandServerProtocol.MESSAGE_SURFACE).apply {
                    arg1 = WaylandServerProtocol.VERSION
                    data =
                        Bundle().apply {
                            putParcelable(WaylandServerProtocol.KEY_SURFACE, pendingSurface)
                            putInt(WaylandServerProtocol.KEY_WIDTH, pendingWidth)
                            putInt(WaylandServerProtocol.KEY_HEIGHT, pendingHeight)
                        }
                },
            )
        }.onFailure { fail("Could not update Wayland surface", error = it) }
    }

    private fun recordStatus(data: Bundle) {
        val state = data.getString(WaylandServerProtocol.KEY_STATE).orEmpty()
        val detail = data.getString(WaylandServerProtocol.KEY_DETAIL).orEmpty()
        val socketPath = data.getString(WaylandServerProtocol.KEY_SOCKET_PATH)
        when (state) {
            WaylandServerProtocol.STATE_STARTING -> {
                failureDetail = null
                ready = false
            }
            WaylandServerProtocol.STATE_READY -> {
                val socket = socketPath?.let(::File)
                val directory =
                    socket?.parentFile?.takeIf { it.isDirectory }
                        ?: WaylandRuntimePaths.runtimeDirectory(context)
                ready = true
                readyRuntimeDirectory = directory
                failureDetail = null
                journal.append(
                    component = "wayland",
                    severity = "info",
                    event = "server_ready",
                    message = detail.ifBlank { "Embedded Weston display is ready" },
                    bootId = pendingStart?.bootId,
                    fields =
                        mapOf(
                            "socket" to (socketPath ?: WaylandRuntimePaths.displaySocket(context).absolutePath),
                        ),
                )
                val callbacks = readyCallbacks.toList()
                readyCallbacks.clear()
                callbacks.forEach { it(directory) }
            }
            WaylandServerProtocol.STATE_FAILED -> fail(detail.ifBlank { "Embedded Weston failed" })
            WaylandServerProtocol.STATE_STOPPING -> {
                ready = false
                readyRuntimeDirectory = null
            }
        }
    }

    private fun fail(
        detail: String,
        error: Throwable? = null,
    ) {
        failureDetail = detail
        ready = false
        readyRuntimeDirectory = null
        journal.append(
            component = "wayland",
            severity = "error",
            event = "server_failed",
            message = detail,
            bootId = pendingStart?.bootId,
            fields =
                error?.let { mapOf("exception" to it.javaClass.name) }
                    ?: emptyMap(),
        )
        val callbacks = readyCallbacks.toList()
        readyCallbacks.clear()
        mainHandler.post { callbacks.forEach { it(null) } }
    }

    private companion object {
        const val TAG = "uDroid-WaylandController"
    }

    private data class StartRequest(
        val runtimeDirectory: File,
        val xkbRoot: File,
        val width: Int,
        val height: Int,
        val bootId: String,
    )
}
