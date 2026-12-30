package org.randomcoder.udroid.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.randomcoder.udroid.MainActivity
import org.randomcoder.udroid.install.ArtifactRequest
import org.randomcoder.udroid.install.ByteProgress
import org.randomcoder.udroid.install.ResumableArtifactPipeline
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

class RuntimeBootstrapService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val activeTask = AtomicReference<Future<*>?>(null)
    private val store by lazy { RuntimeBootstrapStateStore(this) }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_START,
            ACTION_RETRY,
            -> startBootstrap()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeTask.getAndSet(null)?.cancel(true)
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun startBootstrap() {
        if (activeTask.get()?.isDone == false) return
        startForeground(
            NOTIFICATION_ID,
            notification("Preparing Linux runtime download", null),
        )
        val pack = RuntimeBootstrapManager.currentPack(this)
        if (pack == null) {
            publishFailure("No Linux runtime pack is available for this build")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (RuntimePackStore.isInstalled(this, pack)) {
            publishReady(pack)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val task = executor.submit { downloadAndInstall(pack) }
        if (!activeTask.compareAndSet(null, task)) {
            task.cancel(true)
        }
    }

    private fun downloadAndInstall(pack: RuntimePackIndexEntry) {
        try {
            val abi = RuntimePackStore.currentAbi()
            val base = RuntimePackStore.baseDirectory(this)
            val downloads = File(base, "downloads").apply {
                check(mkdirs() || isDirectory) { "Could not create runtime download directory" }
            }
            val finalZip =
                File(downloads, "udroid-runtime-${pack.version}-${pack.sha256.take(12)}-$abi.zip")
            val partialZip = File(downloads, "${finalZip.name}.part")
            val partialBytes = partialZip.length()
            val resuming = partialBytes > 0L && partialBytes < pack.size
            val initial =
                store.save(
                    store
                        .current()
                        .copy(
                            phase = RuntimeBootstrapPhase.DOWNLOADING,
                            completedBytes = partialBytes,
                            totalBytes = pack.size,
                            message =
                                if (resuming) {
                                    "Resuming Linux runtime download"
                                } else {
                                    "Downloading Linux runtime components"
                                },
                            error = null,
                            version = pack.version,
                        )
                        .withLog(
                            if (resuming) {
                                "Resuming runtime pack ${pack.version.take(12)} from " +
                                    "${formatBytes(partialBytes)} / ${formatBytes(pack.size)}"
                            } else {
                                "Downloading runtime pack ${pack.version.take(12)} " +
                                    "for $abi (${formatBytes(pack.size)})"
                            },
                        ),
                )
            RuntimeBootstrapManager.broadcastState(this)
            val progress = DownloadProgress(initial)
            val result =
                ResumableArtifactPipeline()
                    .execute(
                        request =
                            ArtifactRequest(
                                url = pack.url,
                                expectedSha256 = pack.sha256,
                                stagingFile = partialZip,
                                finalFile = finalZip,
                            ),
                        onDownloadProgress = progress::publishDownload,
                        onVerifyProgress = progress::publishVerify,
                    )
            store.save(
                store
                    .current()
                    .copy(
                        phase = RuntimeBootstrapPhase.EXTRACTING,
                        completedBytes = result.byteCount,
                        totalBytes = result.byteCount,
                        message = "Installing Linux runtime components",
                        error = null,
                        version = pack.version,
                    )
                    .withLog("SHA-256 verified; extracting ${formatBytes(result.byteCount)}"),
            )
            RuntimeBootstrapManager.broadcastState(this)
            val manifest = RuntimePackArchive.readManifest(result.file)
            check(manifest.abi == abi) {
                "Runtime pack ABI mismatch: found ${manifest.abi}, expected $abi"
            }
            check(manifest.version == pack.version) {
                "Runtime pack version mismatch"
            }
            RuntimePackStore.install(this, manifest, result.file)
            runCatching { result.file.delete() }
            runCatching { partialZip.delete() }
            publishReady(pack)
            stopForeground(STOP_FOREGROUND_REMOVE)
            notifyReady()
        } catch (error: Throwable) {
            val interrupted =
                error is InterruptedException ||
                    error is InterruptedIOException ||
                    Thread.currentThread().isInterrupted
            publishFailure(
                if (interrupted) {
                    "Runtime download was interrupted; tap Retry to resume"
                } else {
                    error.message ?: "Could not install the Linux runtime"
                },
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
        } finally {
            activeTask.set(null)
            stopSelf()
        }
    }

    private fun publishReady(pack: RuntimePackIndexEntry) {
        store.save(
            store
                .current()
                .copy(
                    phase = RuntimeBootstrapPhase.READY,
                    completedBytes = pack.size,
                    totalBytes = pack.size,
                    message = "Linux runtime ready",
                    error = null,
                    version = pack.version,
                )
                .withLog("Linux runtime ready (${pack.version.take(12)})"),
        )
        RuntimeBootstrapManager.broadcastState(this)
    }

    private fun publishFailure(message: String) {
        val current = store.current()
        store.save(
            current
                .copy(
                    phase = RuntimeBootstrapPhase.FAILED,
                    message = "Linux runtime download failed",
                    error = message,
                )
                .withLog("ERROR: $message"),
        )
        RuntimeBootstrapManager.broadcastState(this)
    }

    private fun notifyReady() {
        post(
            NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Linux runtime ready")
                .setContentText("uDroid can now install and run Linux systems")
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun notification(
        detail: String,
        progress: Int?,
    ): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Preparing Linux runtime")
            .setContentText(detail)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply {
                if (progress == null) {
                    setProgress(0, 0, true)
                } else {
                    setProgress(100, progress, false)
                }
            }
            .build()

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun createChannel() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    "Linux runtime setup",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Downloading the Linux runtime components uDroid needs"
                },
            )
    }

    private fun post(
        id: Int,
        notification: Notification,
    ) {
        val manager = getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(id, notification) }
    }

    private inner class DownloadProgress(initial: RuntimeBootstrapState) {
        private var lastPublishedAt = 0L
        private var lastState = initial
        private var lastMilestone = (initial.percentage / LOG_PROGRESS_MILESTONE) * LOG_PROGRESS_MILESTONE
        private var verifyLogged = false

        fun publishDownload(progress: ByteProgress) {
            val now = System.currentTimeMillis()
            if (now - lastPublishedAt < PROGRESS_INTERVAL_MS) return
            lastPublishedAt = now
            val total = progress.totalBytes.takeIf { it > 0L } ?: lastState.totalBytes
            val next =
                lastState.copy(
                    phase = RuntimeBootstrapPhase.DOWNLOADING,
                    completedBytes = progress.completedBytes,
                    totalBytes = total,
                    message =
                        if (progress.resumed) {
                            "Resuming Linux runtime download"
                        } else {
                            "Downloading Linux runtime components"
                        },
                    error = null,
                    version = lastState.version,
                )
            val milestone = (next.percentage / LOG_PROGRESS_MILESTONE) * LOG_PROGRESS_MILESTONE
            val updated =
                if (total > 0L && milestone > lastMilestone) {
                    lastMilestone = milestone
                    next.withLog(
                        "Downloaded $milestone% " +
                            "(${formatBytes(next.completedBytes)} / ${formatBytes(total)})",
                    )
                } else {
                    next
                }
            lastState = store.save(updated)
            RuntimeBootstrapManager.broadcastState(this@RuntimeBootstrapService)
            if (total > 0L) {
                post(
                    NOTIFICATION_ID,
                    notification(
                        "${lastState.percentage}% · ${formatBytes(progress.completedBytes)} / ${formatBytes(total)}",
                        lastState.percentage,
                    ),
                )
            }
        }

        fun publishVerify(progress: ByteProgress) {
            val total = progress.totalBytes.takeIf { it > 0L } ?: lastState.totalBytes
            val next =
                lastState.copy(
                    phase = RuntimeBootstrapPhase.VERIFYING,
                    completedBytes = progress.completedBytes,
                    totalBytes = total,
                    message = "Verifying Linux runtime components",
                    error = null,
                    version = lastState.version,
                )
            val updated =
                if (!verifyLogged) {
                    verifyLogged = true
                    next.withLog("Download complete; verifying SHA-256 digest")
                } else {
                    next
                }
            lastState = store.save(updated)
            RuntimeBootstrapManager.broadcastState(this@RuntimeBootstrapService)
            post(
                NOTIFICATION_ID,
                notification("Verifying Linux runtime components", null),
            )
        }
    }

    companion object {
        const val ACTION_STATE_CHANGED = "org.randomcoder.udroid.action.RUNTIME_BOOTSTRAP_STATE_CHANGED"
        private const val ACTION_START = "org.randomcoder.udroid.action.START_RUNTIME_BOOTSTRAP"
        private const val ACTION_RETRY = "org.randomcoder.udroid.action.RETRY_RUNTIME_BOOTSTRAP"
        private const val CHANNEL = "udroid-runtime-bootstrap"
        private const val NOTIFICATION_ID = 4200
        private const val PROGRESS_INTERVAL_MS = 500L
        private const val LOG_PROGRESS_MILESTONE = 25

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RuntimeBootstrapService::class.java).setAction(ACTION_START),
            )
        }

        private fun formatBytes(bytes: Long): String {
            val mib = bytes.toDouble() / (1024.0 * 1024.0)
            return if (mib >= 1.0) "%.1f MiB".format(mib) else "$bytes B"
        }
    }
}
