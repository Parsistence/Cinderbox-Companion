package com.sdvsync.play

import java.security.MessageDigest

/**
 * SHA-1 of the two files that make up a save: the main file (named after the folder) and SaveGameInfo.
 * The game's own `_old` copies are ignored because they say nothing about which save is current.
 */
data class SaveFingerprint(val main: String?, val info: String?) {
    val isEmpty: Boolean get() = main == null && info == null
    val isComplete: Boolean get() = main != null && info != null

    internal fun hashes(): List<String?> = listOf(main, info)

    companion object {
        fun sha1(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-1").digest(data))

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}

/**
 * What both sides looked like the last time they were known to match.
 * The two fingerprints normally agree; they are kept apart in case Steam holds a compressed copy.
 */
data class SyncBaseline(val local: SaveFingerprint, val cloud: SaveFingerprint, val playedMs: Long)

enum class PlaySyncAction {
    /** Nothing to transfer. */
    NONE,

    /** Only the cloud copy moved on. */
    PULL,

    /** Only the device copy moved on. */
    PUSH,

    /** Both moved on, or there is no history to say which did. The player has to choose. */
    CONFLICT
}

/**
 * Three-way comparison of a save against its last synced state.
 *
 * Comparing only the two current copies cannot tell "the PC is ahead" from "both were played
 * separately", and picking the higher in-game day would silently throw away the other farm.
 */
fun decidePlaySync(local: SaveFingerprint?, cloud: SaveFingerprint?, baseline: SyncBaseline?): PlaySyncAction {
    val device = local?.takeUnless { it.isEmpty }
    val steam = cloud?.takeUnless { it.isEmpty }

    return when {
        device == null && steam == null -> PlaySyncAction.NONE

        device == null -> PlaySyncAction.PULL

        // Synced before and untouched here, so it was removed from Steam. Don't bring it back.
        steam == null && baseline != null && device == baseline.local -> PlaySyncAction.NONE

        steam == null -> PlaySyncAction.PUSH

        device == steam -> PlaySyncAction.NONE

        baseline == null -> when {
            isPartialCopy(steam, of = device) -> PlaySyncAction.PUSH
            isPartialCopy(device, of = steam) -> PlaySyncAction.PULL
            else -> PlaySyncAction.CONFLICT
        }

        else -> {
            val localChanged = hasOwnChanges(device, baseline.local, other = steam)
            val cloudChanged = hasOwnChanges(steam, baseline.cloud, other = device)
            when {
                localChanged && cloudChanged -> PlaySyncAction.CONFLICT
                localChanged -> PlaySyncAction.PUSH
                cloudChanged -> PlaySyncAction.PULL
                // Neither side has anything of its own, but they can still differ if a transfer
                // stopped between files. Finish it in the direction it was going.
                device != baseline.local -> PlaySyncAction.PULL
                steam != baseline.cloud -> PlaySyncAction.PUSH
                else -> PlaySyncAction.NONE
            }
        }
    }
}

/**
 * True if [side] holds a file that came from neither the baseline nor the [other] side.
 * A file matching the other side is the result of an interrupted transfer, not of playing.
 */
private fun hasOwnChanges(side: SaveFingerprint, base: SaveFingerprint, other: SaveFingerprint): Boolean =
    side.hashes().indices.any { i ->
        val hash = side.hashes()[i]
        hash != base.hashes()[i] && hash != other.hashes()[i]
    }

/** True if [part] is an incomplete copy of [of]: some files missing, the rest identical. */
private fun isPartialCopy(part: SaveFingerprint, of: SaveFingerprint): Boolean = !part.isComplete &&
    part.hashes().indices.all { i -> part.hashes()[i] == null || part.hashes()[i] == of.hashes()[i] }
