package com.sdvsync.play

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveFolderWatcherTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val save by lazy { temp.newFolder("Farmer_123") }
    private val watcher by lazy { SaveFolderWatcher(temp.root) }

    private fun write(name: String, text: String) = File(save, name).writeText(text)

    private fun settle(): String? {
        watcher.poll()
        return watcher.poll()
    }

    @Test
    fun `reports a save once it stops changing and only once`() {
        write("Farmer_123", "day 1")
        assertNull(watcher.poll())
        val token = watcher.poll()
        assertNotNull(token)
        watcher.markHandled(token!!)
        assertNull(settle())
        assertFalse(watcher.hasPending)
    }

    @Test
    fun `waits while files are still being written`() {
        watcher.markHandled(settle()!!)
        write("Farmer_123", "d")
        assertNull(watcher.poll())
        write("Farmer_123", "day 2")
        assertNull(watcher.poll())
        assertTrue(watcher.hasPending)
        assertNotNull(watcher.poll())
    }

    @Test
    fun `waits for the game's temporary files to go`() {
        write("Farmer_123_STARDEWVALLEYSAVETMP", "day 1")
        assertNull(settle())
        File(save, "Farmer_123_STARDEWVALLEYSAVETMP").delete()
        write("Farmer_123", "day 1")
        assertNotNull(settle())
    }

    @Test
    fun `a failed upload is offered again`() {
        write("Farmer_123", "day 1")
        assertNotNull(settle())
        assertNotNull(watcher.poll())
    }

    @Test
    fun `a save made during an upload is picked up afterwards`() {
        write("Farmer_123", "day 1")
        val first = settle()!!
        write("Farmer_123", "day two")
        watcher.markHandled(first)
        assertNotNull(settle())
    }
}
