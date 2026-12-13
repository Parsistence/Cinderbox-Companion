package com.sdvsync.ui.viewmodels

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sdvsync.R
import com.sdvsync.cinderbox.CinderboxLayout
import com.sdvsync.cinderbox.CinderboxPaths
import com.sdvsync.fileaccess.AllFilesAccess
import com.sdvsync.logging.AppLogger
import com.sdvsync.play.ConflictChoice
import com.sdvsync.play.PlayConflict
import com.sdvsync.play.PlaySessionService
import com.sdvsync.play.PlaySyncEngine
import com.sdvsync.play.PlaySyncReport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlayState(
    /** Progress text while syncing, or null when idle. */
    val progress: String? = null,
    /** The save the player is being asked about. */
    val conflict: PlayConflict? = null,
    val problem: String? = null,
    val canPlayAnyway: Boolean = false,
    val needsStoragePermission: Boolean = false,
    /** Set when the game should open. The screen does it, because Android only allows it in the foreground. */
    val launchGame: Boolean = false,
    val message: String? = null,
    /** Goes up after each sync so the save list can reload. */
    val syncCount: Int = 0
)

class PlayViewModel(private val context: Context, private val engine: PlaySyncEngine) : ViewModel() {

    companion object {
        private const val TAG = "PlayVM"
        private const val CINDERBOX_PACKAGE = "com.game.cinderbox"
    }

    private enum class Goal { PLAY, RESUME, FINISH }

    private val _state = MutableStateFlow(PlayState())
    val state: StateFlow<PlayState> = _state.asStateFlow()
    val sessionActive: StateFlow<Boolean> = PlaySessionService.active

    private var goal = Goal.PLAY
    private var remaining: List<PlayConflict> = emptyList()
    private val choices = mutableMapOf<String, ConflictChoice>()

    /** Sync both ways, then open the game. */
    fun play() = begin(Goal.PLAY)

    /** Return to a game that may still be running, so never change its saves. */
    fun resume() = begin(Goal.RESUME)

    /** Upload the last save and stop watching. */
    fun finish() = begin(Goal.FINISH)

    private fun begin(newGoal: Goal) {
        if (_state.value.progress != null) return
        goal = newGoal
        choices.clear()
        if (goal != Goal.FINISH && launchIntent() == null) {
            showProblem(context.getString(R.string.play_error_not_installed))
            return
        }
        if (!AllFilesAccess.isPermissionGranted()) {
            _state.update { it.copy(needsStoragePermission = true) }
            return
        }
        if (CinderboxLayout().legacySavesDir.list()?.isNotEmpty() == true) {
            showProblem(context.getString(R.string.play_error_legacy_layout, CinderboxPaths.LEGACY_SAVES_DIR))
            return
        }
        sync()
    }

    private fun sync() {
        _state.update {
            it.copy(
                progress = context.getString(R.string.play_progress_checking),
                conflict = null,
                problem = null,
                message = null
            )
        }
        viewModelScope.launch {
            try {
                // When finishing, the game is closed, so a deliberate choice of Steam's copy can be honoured.
                val allowPull = goal == Goal.PLAY ||
                    (goal == Goal.FINISH && ConflictChoice.KEEP_CLOUD in choices.values)
                val report = engine.sync(allowPull = allowPull, choices = choices.toMap()) { text ->
                    _state.update { it.copy(progress = text) }
                }
                _state.update { it.copy(progress = null, syncCount = it.syncCount + 1) }
                handle(report)
            } catch (e: Exception) {
                // JavaSteam also throws CancellationException, so check our own job instead of the type.
                if (!currentCoroutineContext().isActive) throw e
                AppLogger.e(TAG, "Sync failed", e)
                _state.update { it.copy(progress = null) }
                showProblem(e.message ?: e.javaClass.simpleName, canPlayAnyway = goal != Goal.FINISH)
            }
        }
    }

    private fun handle(report: PlaySyncReport) {
        when {
            report.conflicts.isNotEmpty() -> {
                remaining = report.conflicts
                _state.update { it.copy(conflict = remaining.first()) }
            }
            report.errors.isNotEmpty() ->
                showProblem(report.errors.joinToString("\n"), canPlayAnyway = goal != Goal.FINISH)
            goal == Goal.RESUME && report.waitingForPull.isNotEmpty() -> showProblem(
                context.getString(R.string.play_error_cloud_newer, report.waitingForPull.joinToString(", ")),
                canPlayAnyway = true
            )
            goal == Goal.FINISH -> {
                PlaySessionService.stop(context)
                val text = report.transferred.joinToString("\n")
                    .ifEmpty { context.getString(R.string.play_finished) }
                _state.update { it.copy(message = text) }
            }
            else -> _state.update { it.copy(launchGame = true) }
        }
    }

    fun resolveConflict(choice: ConflictChoice) {
        val current = remaining.firstOrNull() ?: return
        choices[current.saveFolderName] = choice
        remaining = remaining.drop(1)
        val next = remaining.firstOrNull()
        if (next != null) {
            _state.update { it.copy(conflict = next) }
            return
        }
        // Taking Steam's copy is the player's explicit choice, but not while the game may be running.
        if (goal == Goal.RESUME && ConflictChoice.KEEP_CLOUD in choices.values) {
            _state.update { it.copy(conflict = null) }
            showProblem(context.getString(R.string.play_error_cloud_newer, current.saveFolderName))
            return
        }
        sync()
    }

    fun cancelConflict() {
        remaining = emptyList()
        choices.clear()
        _state.update { it.copy(conflict = null) }
    }

    fun retry() {
        _state.update { it.copy(problem = null) }
        begin(goal)
    }

    fun playAnyway() = _state.update { it.copy(problem = null, launchGame = true) }

    fun dismissProblem() = _state.update { it.copy(problem = null) }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun onStoragePermissionGranted() {
        _state.update { it.copy(needsStoragePermission = false) }
        begin(goal)
    }

    fun dismissStoragePermission() = _state.update { it.copy(needsStoragePermission = false) }

    /** Called by the screen while it is in the foreground. */
    fun launchNow() {
        if (!_state.value.launchGame) return
        _state.update { it.copy(launchGame = false) }
        val intent = launchIntent() ?: return
        try {
            PlaySessionService.start(context)
            context.startActivity(intent)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Could not open Cinderbox", e)
            showProblem(context.getString(R.string.play_error_launch, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun launchIntent(): Intent? = context.packageManager.getLaunchIntentForPackage(CINDERBOX_PACKAGE)
        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun showProblem(text: String, canPlayAnyway: Boolean = false) =
        _state.update { it.copy(problem = text, canPlayAnyway = canPlayAnyway) }
}
