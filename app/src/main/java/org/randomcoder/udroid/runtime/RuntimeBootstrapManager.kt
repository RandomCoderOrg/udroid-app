package org.randomcoder.udroid.runtime

import android.content.Context
import android.content.Intent
import android.util.Log

internal object RuntimeBootstrapManager {
    const val MANIFEST_ASSET = "runtime-pack.json"
    private const val LOG_TAG = "uDroid-RuntimePack"

    fun currentPack(context: Context): RuntimePackIndexEntry? =
        readIndex(context)?.packs?.get(runCatching { RuntimePackStore.currentAbi() }.getOrNull())

    fun currentState(context: Context): RuntimeBootstrapState {
        val abi =
            runCatching { RuntimePackStore.currentAbi() }.getOrElse {
                return RuntimeBootstrapState(
                    phase = RuntimeBootstrapPhase.UNAVAILABLE,
                    message = "This device ABI is not supported by the Linux runtime",
                    error = it.message,
                ).withLog("Unsupported device ABI: ${it.message ?: "unknown"}")
            }
        val index =
            readIndex(context)
                ?: return if (RuntimePackStore.hasLegacyRuntimeAssets(context)) {
                    RuntimeBootstrapState(
                        phase = RuntimeBootstrapPhase.READY,
                        message = "Using bundled Linux runtime components",
                    )
                } else {
                    RuntimeBootstrapState(
                        phase = RuntimeBootstrapPhase.UNAVAILABLE,
                        message = "This build has no Linux runtime pack manifest",
                    ).withLog("No runtime-pack.json manifest found in this build")
                }
        val pack =
            index.packs[abi]
                ?: return RuntimeBootstrapState(
                    phase = RuntimeBootstrapPhase.UNAVAILABLE,
                    message = "No Linux runtime pack is available for $abi",
                ).withLog("No Linux runtime pack is published for $abi")
        if (RuntimePackStore.isInstalled(context, pack)) {
            return RuntimeBootstrapState(
                phase = RuntimeBootstrapPhase.READY,
                completedBytes = pack.size,
                totalBytes = pack.size,
                message = "Linux runtime ready",
                version = pack.version,
            )
        }
        val stored = RuntimeBootstrapStateStore(context).current()
        if (
            stored.version == pack.version &&
            stored.phase in
                setOf(
                    RuntimeBootstrapPhase.DOWNLOADING,
                    RuntimeBootstrapPhase.VERIFYING,
                    RuntimeBootstrapPhase.EXTRACTING,
                    RuntimeBootstrapPhase.FAILED,
                )
        ) {
            return stored
        }
        return RuntimeBootstrapState(
            phase = RuntimeBootstrapPhase.IDLE,
            totalBytes = pack.size,
            message = "Downloading Linux runtime components",
            version = pack.version,
        ).withLog("Preparing runtime pack ${pack.version.take(12)} for $abi")
    }

    fun ensureStarted(context: Context) {
        when (currentState(context).phase) {
            RuntimeBootstrapPhase.IDLE,
            RuntimeBootstrapPhase.DOWNLOADING,
            RuntimeBootstrapPhase.VERIFYING,
            RuntimeBootstrapPhase.EXTRACTING,
            -> startBootstrapService(context)
            else -> Unit
        }
    }

    fun retry(context: Context) {
        val store = RuntimeBootstrapStateStore(context)
        val current = store.current()
        if (current.phase == RuntimeBootstrapPhase.FAILED) {
            store.save(
                current
                    .copy(
                        phase = RuntimeBootstrapPhase.IDLE,
                        error = null,
                        message = "Preparing Linux runtime download",
                    )
                    .withLog("Retry requested; resuming runtime setup"),
            )
            broadcastState(context)
        }
        startBootstrapService(context)
    }

    private fun startBootstrapService(context: Context) {
        val state = currentState(context)
        runCatching { RuntimeBootstrapService.start(context) }
            .onFailure { error ->
                val reason = error.message ?: error.javaClass.simpleName
                RuntimeBootstrapStateStore(context).save(
                    state
                        .copy(
                            phase = RuntimeBootstrapPhase.FAILED,
                            message = "Could not start Linux runtime download",
                            error = reason,
                        )
                        .withLog("ERROR: Could not start runtime download service: $reason"),
                )
                broadcastState(context)
            }
    }

    internal fun broadcastState(context: Context) {
        context.sendBroadcast(
            Intent(RuntimeBootstrapService.ACTION_STATE_CHANGED).setPackage(context.packageName),
        )
    }

    internal fun readIndex(context: Context): RuntimePackIndex? =
        runCatching {
            context.applicationContext.assets.open(MANIFEST_ASSET).bufferedReader().use {
                RuntimePackCodec.decodeIndex(it.readText())
            }
        }.onFailure { error ->
            Log.w(LOG_TAG, "Could not read $MANIFEST_ASSET", error)
        }.getOrNull()
}
