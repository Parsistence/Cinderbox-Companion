package com.sdvsync.play

import com.sdvsync.play.PlaySyncAction.CONFLICT
import com.sdvsync.play.PlaySyncAction.NONE
import com.sdvsync.play.PlaySyncAction.PULL
import com.sdvsync.play.PlaySyncAction.PUSH
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaySyncPlanTest {
    private fun save(version: String) = SaveFingerprint("main-$version", "info-$version")
    private fun baseline(version: String) = SyncBaseline(save(version), save(version), 1_000L)

    private val old = save("old")
    private val pc = save("pc")
    private val thor = save("thor")
    private val base = baseline("old")

    @Test
    fun `only the side that moved on is copied`() {
        assertEquals(PULL, decidePlaySync(local = old, cloud = pc, baseline = base))
        assertEquals(PUSH, decidePlaySync(local = thor, cloud = old, baseline = base))
        assertEquals(NONE, decidePlaySync(local = old, cloud = old, baseline = base))
    }

    @Test
    fun `playing on both sides is a conflict`() {
        assertEquals(CONFLICT, decidePlaySync(local = thor, cloud = pc, baseline = base))
    }

    @Test
    fun `different saves with no history are a conflict`() {
        assertEquals(CONFLICT, decidePlaySync(local = thor, cloud = pc, baseline = null))
    }

    @Test
    fun `identical saves need nothing whatever the history says`() {
        assertEquals(NONE, decidePlaySync(local = pc, cloud = pc, baseline = null))
        assertEquals(NONE, decidePlaySync(local = pc, cloud = pc, baseline = base))
    }

    @Test
    fun `a save on one side only is copied across`() {
        assertEquals(PULL, decidePlaySync(local = null, cloud = pc, baseline = null))
        assertEquals(PUSH, decidePlaySync(local = thor, cloud = null, baseline = null))
        assertEquals(NONE, decidePlaySync(local = null, cloud = null, baseline = null))
    }

    @Test
    fun `an untouched save deleted from steam is not uploaded again`() {
        assertEquals(NONE, decidePlaySync(local = old, cloud = null, baseline = base))
        assertEquals(PUSH, decidePlaySync(local = thor, cloud = null, baseline = base))
    }

    @Test
    fun `an interrupted upload resumes as an upload`() {
        for (half in listOf(SaveFingerprint(thor.main, old.info), SaveFingerprint(old.main, thor.info))) {
            assertEquals(PUSH, decidePlaySync(local = thor, cloud = half, baseline = base))
        }
        assertEquals(PUSH, decidePlaySync(thor, SaveFingerprint(thor.main, null), baseline = null))
    }

    @Test
    fun `an interrupted download resumes as a download`() {
        for (half in listOf(SaveFingerprint(pc.main, old.info), SaveFingerprint(old.main, pc.info))) {
            assertEquals(PULL, decidePlaySync(local = half, cloud = pc, baseline = base))
        }
        assertEquals(PULL, decidePlaySync(SaveFingerprint(null, pc.info), pc, baseline = null))
    }

    @Test
    fun `a compressed cloud copy with a different hash still counts as synced`() {
        val compressed = SyncBaseline(local = old, cloud = pc, playedMs = 1_000L)
        assertEquals(NONE, decidePlaySync(local = old, cloud = pc, baseline = compressed))
        assertEquals(PUSH, decidePlaySync(local = thor, cloud = pc, baseline = compressed))
        assertEquals(PULL, decidePlaySync(local = old, cloud = save("new"), baseline = compressed))
    }

    @Test
    fun `sha1 matches steam's format`() {
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", SaveFingerprint.sha1("abc".toByteArray()))
    }
}
