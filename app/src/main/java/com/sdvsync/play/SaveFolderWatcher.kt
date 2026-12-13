package com.sdvsync.play

import java.io.File

/**
 * Notices when the game has finished writing a save. The game saves at the end of each in-game day
 * and writes several files, so a change counts only once two polls in a row look the same.
 */
class SaveFolderWatcher(private val savesDir: File) {

    private var lastSeen: String? = null
    private var lastHandled: String? = null

    /** Saves have changed and the change has not been handled yet, even if still being written. */
    var hasPending: Boolean = false
        private set

    /** Returns a token for the settled change, or null if there is nothing to sync yet. */
    fun poll(): String? {
        val current = snapshot()
        val settled = current == lastSeen && TEMP_MARKER !in current
        lastSeen = current
        hasPending = current != lastHandled
        return current.takeIf { settled && hasPending }
    }

    /** Call after syncing. A save made during the sync has a new token and is picked up again. */
    fun markHandled(token: String) {
        lastHandled = token
        hasPending = lastSeen != lastHandled
    }

    private fun snapshot(): String = savesDir.listFiles().orEmpty()
        .filter { it.isDirectory }
        .flatMap { it.listFiles().orEmpty().toList() }
        .filter { it.isFile && !it.name.endsWith(".sdvsync_tmp") }
        .map { "${it.parentFile?.name}/${it.name}:${it.length()}:${it.lastModified()}" }
        .sorted()
        .joinToString("\n")

    private companion object {
        const val TEMP_MARKER = "_STARDEWVALLEYSAVETMP"
    }
}
