package org.randomcoder.udroid.wayland

/**
 * Converts Android drag MIME descriptions into the MIME types advertised to a
 * guest Wayland data source.
 *
 * File-manager drags frequently report only the file's concrete MIME type
 * (for example `text/plain` for a .txt URI). Always advertising
 * `text/uri-list` lets the guest receive the host-staged file URI even when the
 * source app exposes no generic URI MIME.
 */
object WaylandDragMime {
    fun advertisedMimes(offered: List<String>): List<String> {
        val normalized =
            offered
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
        return buildList {
                        if (
                            normalized.any {
                                it.startsWith("text/plain", ignoreCase = true)
                            }
                        ) {
                            add("text/plain")
                            add("text/plain;charset=utf-8")
                        }
                        if (
                            normalized.any {
                                it.startsWith("text/html", ignoreCase = true)
                            }
                        ) {
                            add("text/html")
                            add("text/html;charset=utf-8")
                        }
                        normalized
                            .filter { it.startsWith("image/", ignoreCase = true) }
                            .forEach(::add)
                        add("text/uri-list")
                    }
                    .distinct()
    }
}
