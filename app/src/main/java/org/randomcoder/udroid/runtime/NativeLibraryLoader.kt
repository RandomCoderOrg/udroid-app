package org.randomcoder.udroid.runtime

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object NativeLibraryLoader {
    private val loaded = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun load(
        context: Context,
        name: String,
    ) {
        if (name in loaded) return
        val appContext = context.applicationContext
        val abi = runCatching { RuntimePackStore.currentAbi() }.getOrNull()
        if (abi != null) {
            val packaged = RuntimePackStore.installedFile(appContext, "runtime/$abi/jni/lib$name.so")
            if (packaged != null && packaged.isFile) {
                System.load(packaged.absolutePath)
                loaded += name
                return
            }
        }
        val extracted = File(appContext.applicationInfo.nativeLibraryDir, "lib$name.so")
        if (extracted.isFile && extracted.canExecute()) {
            System.load(extracted.absolutePath)
            loaded += name
            return
        }
        System.loadLibrary(name)
        loaded += name
    }
}
