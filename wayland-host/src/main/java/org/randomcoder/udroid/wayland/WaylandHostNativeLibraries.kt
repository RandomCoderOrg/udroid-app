package org.randomcoder.udroid.wayland

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * App-agnostic entry point for loading the native Wayland host libraries.
 *
 * Host applications can provide their own packaging/loading policy (runtime
 * packs, extracted libraries, custom linker paths) by assigning [loader]. When
 * unset, standard Android `System.loadLibrary` lookup is used.
 */
object WaylandHostNativeLibraries {
    @Volatile
    var loader: ((Context, String) -> Unit)? = null

    private val defaultLoaded = ConcurrentHashMap.newKeySet<String>()

    fun load(
        context: Context,
        name: String,
    ) {
        val custom = loader
        if (custom != null) {
            custom(context.applicationContext, name)
            return
        }
        if (defaultLoaded.contains(name)) return
        synchronized(defaultLoaded) {
            if (defaultLoaded.contains(name)) return
            System.loadLibrary(name)
            defaultLoaded += name
        }
    }
}
