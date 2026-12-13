package com.sdvsync.play

import android.content.Context
import com.sdvsync.fileaccess.AllFilesAccess
import com.sdvsync.logging.AppLogger
import com.sdvsync.saves.SaveBackupManager
import com.sdvsync.saves.SaveFileManager
import com.sdvsync.saves.SaveLocation
import com.sdvsync.saves.SaveMetadata
import com.sdvsync.saves.SaveMetadataParser
import com.sdvsync.saves.SaveValidator
import com.sdvsync.saves.ValidationResult
import com.sdvsync.steam.CloudFile
import com.sdvsync.steam.SteamClientManager
import com.sdvsync.steam.SteamCloudService
import com.sdvsync.steam.planCloudUploads
import com.sdvsync.sync.ConflictResolver
import com.sdvsync.sync.SyncEngine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs the real sync and file code against a temporary folder and an in-memory Steam Cloud. */
class PlaySyncEngineTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val farm = "Farmer_123"
    private val prefix = "%WinAppDataRoaming%StardewValley/Saves/$farm/"

    private val cloud = mutableMapOf<String, ByteArray>()
    private val baselines = mutableMapOf<String, SyncBaseline>()
    private val backups = mutableListOf<String>()
    private var failUploadAfter = Int.MAX_VALUE
    private var duringUpload: () -> Unit = {}
    private lateinit var engine: PlaySyncEngine

    @Before
    fun setUp() {
        mockkObject(AppLogger)
        every { AppLogger.d(any(), any()) } returns Unit
        every { AppLogger.i(any(), any()) } returns Unit
        every { AppLogger.w(any(), any()) } returns Unit
        every { AppLogger.w(any(), any(), any()) } returns Unit
        every { AppLogger.e(any(), any()) } returns Unit
        every { AppLogger.e(any(), any(), any()) } returns Unit

        val context = mockk<Context>(relaxed = true)
        val clientManager = mockk<SteamClientManager> { every { isLoggedIn } returns true }
        // Test saves are plain text: the info file holds the play time.
        val parser = mockk<SaveMetadataParser> {
            every { parseFromBytes(any()) } answers {
                val played = String(firstArg<ByteArray>()).substringAfter("played=").toLong()
                SaveMetadata("Farmer", "Farm", 1, 0, 1, "1.6.15", played, "123")
            }
        }
        val validator = mockk<SaveValidator> {
            every { validateSaveData(any(), any()) } returns ValidationResult(true)
        }
        val backupManager = mockk<SaveBackupManager> {
            every { backupSaveData(any(), any()) } answers {
                backups += String(secondArg<Map<String, ByteArray>>().getValue(farm))
                temp.root
            }
        }
        val cloudService = mockk<SteamCloudService> {
            coEvery { listCloudSaves() } answers { cloudFiles().groupBy { it.saveFolderName!! } }
            coEvery { downloadFile(any()) } answers { cloud.getValue(firstArg()) }
            coEvery { downloadSave(any(), any()) } answers {
                cloud.mapKeys { it.key.substringAfterLast('/') }
            }
            coEvery { uploadSave(any(), any(), any()) } answers {
                var uploaded = 0
                for ((path, data) in planCloudUploads(firstArg(), secondArg(), cloudFiles())) {
                    if (uploaded++ >= failUploadAfter) throw RuntimeException("connection lost")
                    cloud[path] = data
                }
                duringUpload()
            }
        }
        val store = mockk<SyncBaselineStore>()
        every { store.get(any()) } answers { baselines[firstArg()] }
        every { store.put(any(), any()) } answers { baselines[firstArg()] = secondArg() }
        val saves = SaveFileManager(parser) { SaveLocation(AllFilesAccess(), temp.root.path) }
        val syncEngine = SyncEngine(
            context,
            cloudService,
            saves,
            validator,
            backupManager,
            parser,
            mockk<ConflictResolver>(relaxed = true)
        )
        engine = PlaySyncEngine(
            context,
            clientManager,
            mockk(),
            mockk(),
            cloudService,
            saves,
            syncEngine,
            parser,
            store,
            mockk(relaxed = true)
        )
    }

    @After
    fun tearDown() = unmockkAll()

    private fun cloudFiles() = cloud.map { (path, data) ->
        CloudFile(path, data.size, MessageDigest.getInstance("SHA-1").digest(data), 0L, "")
    }

    private fun setCloud(version: String, played: Long) {
        cloud["$prefix$farm"] = version.toByteArray()
        cloud["${prefix}SaveGameInfo"] = "$version played=$played".toByteArray()
    }

    private fun setDevice(version: String, played: Long) {
        val dir = File(temp.root, farm).apply { mkdirs() }
        File(dir, farm).writeText(version)
        File(dir, "SaveGameInfo").writeText("$version played=$played")
    }

    private fun device() = File(temp.root, "$farm/$farm").takeIf { it.exists() }?.readText()
    private fun steam() = cloud["$prefix$farm"]?.let { String(it) }

    private fun sync(allowPull: Boolean = true, vararg choices: Pair<String, ConflictChoice>) =
        runBlocking { engine.sync(allowPull, choices.toMap()) }

    /** Both sides at day 10 with a recorded baseline. */
    private fun startInSync() {
        setCloud("day10", 1_000)
        setDevice("day10", 1_000)
        sync()
        assertEquals(1, baselines.size)
    }

    @Test
    fun `a new device gets the steam save`() {
        setCloud("day10", 1_000)
        val report = sync()
        assertEquals("day10", device())
        assertTrue(report.errors.isEmpty() && report.conflicts.isEmpty())
    }

    @Test
    fun `days travel both ways between pc and device`() {
        startInSync()
        setDevice("day11-thor", 1_100)
        sync(allowPull = false)
        assertEquals("day11-thor", steam())

        setCloud("day12-pc", 1_200)
        sync()
        assertEquals("day12-pc", device())
        assertEquals(emptyList<String>(), sync().transferred)
    }

    @Test
    fun `when both sides were played nothing is overwritten until the player chooses`() {
        startInSync()
        setDevice("day11-thor", 1_100)
        setCloud("day15-pc", 1_500)

        assertEquals(listOf(farm), sync().conflicts.map { it.saveFolderName })
        assertEquals("day11-thor", device())
        assertEquals("day15-pc", steam())

        assertTrue(sync(true, farm to ConflictChoice.KEEP_DEVICE).conflicts.isEmpty())
        assertEquals("day11-thor", steam())
        assertTrue("the losing copy is backed up", "day15-pc" in backups)
    }

    @Test
    fun `choosing steam keeps a backup of the device save`() {
        setDevice("thor", 1_100)
        setCloud("pc", 1_500)
        sync(true, farm to ConflictChoice.KEEP_CLOUD)
        assertEquals("pc", device())
        assertTrue("thor" in backups)
    }

    @Test
    fun `nothing is pulled while the game may be running`() {
        startInSync()
        setCloud("day12-pc", 1_200)
        assertEquals(listOf("Farmer"), sync(allowPull = false).waitingForPull)
        assertEquals("day10", device())
    }

    @Test
    fun `a game left running cannot overwrite the newer save pulled underneath it`() {
        startInSync()
        setCloud("day15-pc", 1_500)
        sync()
        // The game still had day 10 loaded and now saves day 11 over the pulled files.
        setDevice("day11-thor", 1_100)
        assertEquals(1, sync(allowPull = false).conflicts.size)
        assertEquals("day15-pc", steam())
    }

    @Test
    fun `an upload cut off halfway is reported and then finished`() {
        startInSync()
        setDevice("day11-thor", 1_100)
        failUploadAfter = 1
        assertEquals(1, sync().errors.size)

        failUploadAfter = Int.MAX_VALUE
        val report = sync()
        assertEquals(1, report.transferred.size)
        assertEquals("day11-thor", steam())
        assertEquals("day11-thor", device())
    }

    @Test
    fun `a day saved during an upload goes up next time`() {
        startInSync()
        setDevice("day11-thor", 1_100)
        duringUpload = { setDevice("day12-thor", 1_200) }
        assertTrue(sync(allowPull = false).errors.isEmpty())
        duringUpload = {}
        sync(allowPull = false)
        assertEquals("day12-thor", steam())
    }

    @Test
    fun `one session backs up the steam save once`() = runBlocking {
        startInSync()
        val backedUp = mutableSetOf<String>()
        for (day in 11..15) {
            setDevice("day$day-thor", day * 1_000L)
            engine.sync(allowPull = false, backedUp = backedUp)
        }
        assertEquals("day15-thor", steam())
        assertEquals(listOf("day10"), backups)
    }
}
