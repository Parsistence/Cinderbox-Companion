package com.sdvsync.play

import android.content.Context
import com.sdvsync.logging.AppLogger
import com.sdvsync.steam.SteamSessionStore
import org.json.JSONObject

/** Remembers the last synced state of each save, separately for each Steam account. */
class SyncBaselineStore(context: Context, private val sessionStore: SteamSessionStore) {

    private val prefs = context.getSharedPreferences("play_sync_baselines", Context.MODE_PRIVATE)

    fun get(saveFolderName: String): SyncBaseline? {
        val json = prefs.getString(key(saveFolderName), null) ?: return null
        return try {
            val obj = JSONObject(json)
            SyncBaseline(
                local = obj.getJSONObject("local").toFingerprint(),
                cloud = obj.getJSONObject("cloud").toFingerprint(),
                playedMs = obj.getLong("playedMs")
            )
        } catch (e: Exception) {
            // Without a baseline a difference is reported as a conflict, which is the safe outcome.
            AppLogger.e("SyncBaselineStore", "Ignoring unreadable baseline for $saveFolderName", e)
            null
        }
    }

    fun put(saveFolderName: String, baseline: SyncBaseline) {
        val json = JSONObject()
            .put("local", baseline.local.toJson())
            .put("cloud", baseline.cloud.toJson())
            .put("playedMs", baseline.playedMs)
        // commit, not apply: the game may be launched, and this process killed, right after a sync.
        prefs.edit().putString(key(saveFolderName), json.toString()).commit()
    }

    private fun key(saveFolderName: String) = "${sessionStore.steamId}/$saveFolderName"

    private fun SaveFingerprint.toJson() = JSONObject().putOpt("main", main).putOpt("info", info)

    private fun JSONObject.toFingerprint() = SaveFingerprint(
        main = if (has("main")) getString("main") else null,
        info = if (has("info")) getString("info") else null
    )
}
