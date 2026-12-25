package io.github.zawa356.romlogger.vehicle.obd

import java.io.IOException

/**
 * Lets a stop end a blocking connect or read of one run: the link classes hand over what has to be
 * closed for that before they block. After [abort] everything new is closed at once.
 */
class LinkGuard {
    private var aborted = false
    private var open: AutoCloseable? = null

    /** Replaces what was tracked before (a reconnect). */
    fun <T : AutoCloseable> track(link: T): T {
        val late = synchronized(this) { if (!aborted) open = link; aborted }
        if (late) {
            runCatching { link.close() }
            throw IOException("stopped")
        }
        return link
    }

    fun abort() {
        val link = synchronized(this) { aborted = true; open.also { open = null } }
        runCatching { link?.close() }
    }
}
