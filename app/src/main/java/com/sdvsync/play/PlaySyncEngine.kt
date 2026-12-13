package com.sdvsync.play

import android.content.Context
import com.sdvsync.R
import com.sdvsync.logging.AppLogger
import com.sdvsync.saves.SaveFileManager
import com.sdvsync.saves.SaveMetadata
import com.sdvsync.saves.SaveMetadataParser
import com.sdvsync.steam.CloudFile
import com.sdvsync.steam.SteamAuthenticator
import com.sdvsync.steam.SteamClientManager
import com.sdvsync.steam.SteamCloudService
import com.sdvsync.steam.SteamSessionStore
import com.sdvsync.sync.SyncEngine
import com.sdvsync.sync.SyncHistoryStore
import com.sdvsync.sync.SyncResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ConflictChoice { KEEP_DEVICE, KEEP_CLOUD }

data class PlayConflict(val saveFolderName: String, val device: SaveMetadata?, val cloud: SaveMetadata?)

data class PlaySyncReport(
    val transferred: List<String> = emptyList(),
    val conflicts: List<PlayConflict> = emptyList(),
    /** Saves that are newer on Steam but could not be pulled because the game may be running. */
    val waitingForPull: List<String> = emptyList(),
    val errors: List<String> = emptyList()
)

class SteamUnavailableException(message: String, val needsLogin: Boolean) : Exception(message)

/**
 * Syncs every Cinderbox save with Steam Cloud in whichever direction it changed.
 * [syncEngine] and [saveFileManager] must both point at Cinderbox's save folder.
 */
class PlaySyncEngine(
    private val context: Context,
    private val clientManager: SteamClientManager,
    private val authenticator: SteamAuthenticator,
    private val sessionStore: SteamSessionStore,
    private val cloudService: SteamCloudService,
    private val saveFileManager: SaveFileManager,
    private val syncEngine: SyncEngine,
    private val metadataParser: SaveMetadataParser,
    private val baselines: SyncBaselineStore,
    private val history: SyncHistoryStore
) {
    companion object {
        private const val TAG = "PlaySync"
        private const val INFO_FILE = "SaveGameInfo"
        private const val CONNECT_ATTEMPTS = 3
        private const val RECONNECT_DELAY_MS = 5_000L
    }

    private val mutex = Mutex()

    /**
     * @param allowPull false while the game may be running: it would not notice the new files and
     * would later save its old state over them.
     * @param backedUp cloud saves already backed up during this play session. Uploading every
     * in-game day would otherwise push the useful older backups out.
     */
    suspend fun sync(
        allowPull: Boolean,
        choices: Map<String, ConflictChoice> = emptyMap(),
        backedUp: MutableSet<String> = mutableSetOf(),
        onProgress: (String) -> Unit = {}
    ): PlaySyncReport = withContext(Dispatchers.IO) {
        mutex.withLock {
            onProgress(context.getString(R.string.play_progress_checking))
            val cloudSaves = listCloudSaves()
            val localNames = saveFileManager.listSaveFolders()

            var report = PlaySyncReport()
            for (name in (cloudSaves.keys + localNames).distinct().sorted()) {
                report = try {
                    syncSave(name, cloudSaves[name], allowPull, choices[name], backedUp, report, onProgress)
                } catch (e: Exception) {
                    if (!currentCoroutineContext().isActive) throw e
                    AppLogger.e(TAG, "Sync failed for $name", e)
                    report.copy(errors = report.errors + "${displayName(name)}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            AppLogger.i(
                TAG,
                "Synced: transferred=${report.transferred.size}, conflicts=${report.conflicts.size}, " +
                    "waiting=${report.waitingForPull.size}, errors=${report.errors.size}"
            )
            report
        }
    }

    private suspend fun syncSave(
        name: String,
        cloudFiles: List<CloudFile>?,
        allowPull: Boolean,
        choice: ConflictChoice?,
        backedUp: MutableSet<String>,
        report: PlaySyncReport,
        onProgress: (String) -> Unit
    ): PlaySyncReport {
        val local = localFingerprint(name)
        val cloud = cloudFiles?.let { cloudFingerprint(name, it) }
        val baseline = baselines.get(name)
        val planned = decidePlaySync(local, cloud, baseline)
        val action = if (wentBackInTime(name, planned, cloudFiles, baseline)) PlaySyncAction.CONFLICT else planned
        AppLogger.d(TAG, "$name: $action (planned=$planned, hasBaseline=${baseline != null})")

        val direction = when (action) {
            PlaySyncAction.NONE -> {
                if (local == cloud && local.isComplete) remember(name, local, cloud)
                return report
            }
            PlaySyncAction.PULL, PlaySyncAction.PUSH -> action
            PlaySyncAction.CONFLICT -> when (choice) {
                ConflictChoice.KEEP_DEVICE -> PlaySyncAction.PUSH
                ConflictChoice.KEEP_CLOUD -> PlaySyncAction.PULL
                null -> return report.copy(
                    conflicts = report.conflicts + PlayConflict(name, localMetadata(name), cloudMetadata(cloudFiles))
                )
            }
        }

        if (direction == PlaySyncAction.PULL && !allowPull) {
            return report.copy(waitingForPull = report.waitingForPull + displayName(name))
        }

        val progress = { message: String -> onProgress("${displayName(name)}: $message") }
        // force: the three-way comparison above replaces SyncEngine's day-based check.
        val result = if (direction == PlaySyncAction.PULL) {
            syncEngine.pullSave(name, force = true, onProgress = progress)
        } else {
            val backupCloud = cloud != baseline?.cloud || name !in backedUp
            syncEngine.pushSave(name, force = true, backupCloud = backupCloud, onProgress = progress)
                .also { if (it is SyncResult.Success) backedUp += name }
        }

        val error = when (result) {
            is SyncResult.Success -> verify(name, direction, local)
            is SyncResult.Error -> result.message
            is SyncResult.NeedsConflictResolution -> context.getString(R.string.sync_conflict_detected)
        }
        val message = error ?: (result as SyncResult.Success).message
        history.addEntry(name, if (direction == PlaySyncAction.PULL) "pull" else "push", error == null, message)

        return if (error == null) {
            report.copy(transferred = report.transferred + "${displayName(name)}: $message")
        } else {
            report.copy(errors = report.errors + "${displayName(name)}: $error")
        }
    }

    /** Re-reads both sides after a transfer and records the new baseline only if it really worked. */
    private suspend fun verify(name: String, direction: PlaySyncAction, localBefore: SaveFingerprint): String? {
        val cloud = listCloudSaves()[name]?.let { cloudFingerprint(name, it) }
        val local = localFingerprint(name)
        val ok = cloud != null && cloud.isComplete && local.isComplete
        if (!ok) return context.getString(R.string.play_error_unverified)

        if (direction == PlaySyncAction.PULL) {
            // Hashes differ only if Steam holds a compressed copy; pullSave has checked the contents.
            if (local != cloud) AppLogger.w(TAG, "$name: pulled copy hashes differently from Steam's")
            remember(name, local, cloud!!)
            return null
        }

        // The game may have saved again during the upload, so match either version. A newer local
        // save still differs from this baseline and is pushed next time.
        if (cloud != localBefore && cloud != local) return context.getString(R.string.play_error_unverified)
        remember(name, cloud!!, cloud)
        return null
    }

    private suspend fun remember(name: String, local: SaveFingerprint, cloud: SaveFingerprint) {
        baselines.put(name, SyncBaseline(local, cloud, localMetadata(name)?.millisecondsPlayed ?: 0L))
    }

    /**
     * True if the copy about to win has less play time than the last synced one: a restored backup,
     * or a game that was already running when a newer save was pulled underneath it.
     */
    private suspend fun wentBackInTime(
        name: String,
        action: PlaySyncAction,
        cloudFiles: List<CloudFile>?,
        baseline: SyncBaseline?
    ): Boolean {
        if (baseline == null) return false
        val winner = when (action) {
            PlaySyncAction.PUSH -> localMetadata(name)
            PlaySyncAction.PULL -> if (localFingerprint(name).isEmpty) null else cloudMetadata(cloudFiles)
            else -> null
        }
        return winner != null && winner.millisecondsPlayed < baseline.playedMs
    }

    private suspend fun localFingerprint(name: String) = SaveFingerprint(
        main = saveFileManager.readSaveFile(name, name)?.let(SaveFingerprint::sha1),
        info = saveFileManager.readSaveFile(name, INFO_FILE)?.let(SaveFingerprint::sha1)
    )

    private fun cloudFingerprint(name: String, files: List<CloudFile>) = SaveFingerprint(
        main = files.find { it.baseName == name }?.let { SaveFingerprint.hex(it.sha) },
        info = files.find { it.baseName == INFO_FILE }?.let { SaveFingerprint.hex(it.sha) }
    )

    private suspend fun localMetadata(name: String): SaveMetadata? =
        saveFileManager.readSaveFile(name, INFO_FILE)?.let(metadataParser::parseFromBytes)

    private suspend fun cloudMetadata(files: List<CloudFile>?): SaveMetadata? = files?.find { it.baseName == INFO_FILE }
        ?.let { metadataParser.parseFromBytes(cloudService.downloadFile(it.fullPath)) }

    /** Lists cloud saves, reconnecting first if needed. Steam often drops a fresh login once. */
    private suspend fun listCloudSaves(): Map<String, List<CloudFile>> {
        var lastError: Exception? = null
        repeat(CONNECT_ATTEMPTS) { attempt ->
            connect()
            try {
                // Other synced files, such as the game's settings, also sit in a folder.
                return cloudService.listCloudSaves().filter { (name, files) ->
                    files.any { it.baseName == name } || files.any { it.baseName == INFO_FILE }
                }
            } catch (e: Exception) {
                // JavaSteam cancels its own futures on disconnect, so check our job rather than the type.
                if (!currentCoroutineContext().isActive) throw e
                AppLogger.w(TAG, "Cloud listing failed (attempt ${attempt + 1}): ${e.javaClass.simpleName}")
                lastError = e
                delay(RECONNECT_DELAY_MS)
            }
        }
        throw SteamUnavailableException(
            context.getString(R.string.error_steam_connection) + " (${lastError?.javaClass?.simpleName})",
            needsLogin = false
        )
    }

    private suspend fun connect() {
        if (clientManager.isLoggedIn) return
        if (sessionStore.hasSession()) authenticator.loginWithSavedSession()
        if (clientManager.isLoggedIn) return
        val needsLogin = !sessionStore.hasSession()
        throw SteamUnavailableException(
            context.getString(if (needsLogin) R.string.error_not_connected else R.string.error_steam_connection),
            needsLogin
        )
    }

    private fun displayName(folder: String) = folder.substringBeforeLast('_')
}
