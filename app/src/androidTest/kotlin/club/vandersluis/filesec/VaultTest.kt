package club.vandersluis.filesec

import android.Manifest.permission.*
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore.MediaColumns
import android.provider.OpenableColumns
import android.system.Os
import androidx.core.content.IntentCompat
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import club.vandersluis.filesec.Fixtures.MARKER
import club.vandersluis.filesec.Fixtures.PIN
import club.vandersluis.filesec.Fixtures.app
import club.vandersluis.filesec.core.WrongKeyException
import club.vandersluis.filesec.data.Incoming
import club.vandersluis.filesec.data.Item
import club.vandersluis.filesec.media.EncryptedDataSource
import club.vandersluis.filesec.media.Thumbnails
import club.vandersluis.filesec.security.UnlockResult
import club.vandersluis.filesec.transfer.Exporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class VaultTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        *if (Build.VERSION.SDK_INT >= 33) arrayOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, ACCESS_MEDIA_LOCATION)
        else arrayOf(READ_EXTERNAL_STORAGE, ACCESS_MEDIA_LOCATION),
    )

    private val published = mutableListOf<Uri>()

    @Before fun emptyVault() = runBlocking {
        val vault = Fixtures.vault()
        vault.dao.itemsNow().forEach { vault.delete(it) }
        vault.dao.forgetOriginals()
        app.transfers.dismissReport()
    }

    @After fun removePublished() {
        published.forEach { runCatching { app.contentResolver.delete(it, null, null) } }
        app.shares.stopAll()
    }

    private fun publish(bytes: ByteArray, name: String, type: String, folder: String, modified: Long? = null) =
        Fixtures.publish(bytes, name, type, folder, modified).also { published += it }

    private fun import(vararg uris: Uri): List<Item> {
        assertTrue(app.transfers.import(Fixtures.vault(), uris.toList(), null))
        Fixtures.awaitIdle()
        return runBlocking { Fixtures.vault().dao.itemsNow() }
    }

    private fun report() = app.transfers.report.value?.let { it.title + ": " + it.lines.joinToString() }

    @Test fun roundTripKeepsEveryByteAndDetail() = runBlocking {
        val modified = 1_600_000_000_000
        val files = listOf(
            Triple("filesec-gps.jpg", "image/jpeg", Fixtures.jpegWithGps()) to "DCIM/FileSecTest/",
            Triple("filesec-motion.jpg", "image/jpeg", Fixtures.jpegWithGps(2) + Fixtures.mp4()) to "DCIM/Camera/",
            Triple("filesec-photo.heic", "image/heic", Fixtures.heicLike()) to "DCIM/Camera/",
            Triple("filesec-shot.png", "image/png", Fixtures.png()) to "Pictures/FileSecTest/",
            Triple("filesec-clip.mp4", "video/mp4", Fixtures.mp4()) to "Movies/FileSecTest/",
            Triple("filesec-notes.txt", "text/plain", "notes $MARKER".toByteArray()) to "Download/FileSecTest/",
        )
        val uris = files.map { (file, folder) -> publish(file.third, file.first, file.second, folder, modified) }
        val items = import(*uris.toTypedArray())
        assertEquals(report(), files.size, items.size)

        // Every media original can be offered for deletion, because it was read in full.
        assertEquals(files.size, Fixtures.vault().dao.originals().first().size)
        uris.forEach { app.contentResolver.delete(it, null, null) }

        assertTrue(app.transfers.export(Fixtures.vault(), items, null, remove = true))
        Fixtures.awaitIdle()
        assertTrue(report(), Fixtures.vault().dao.itemsNow().isEmpty())
        for ((file, folder) in files) {
            val out = Fixtures.find(file.first) ?: throw AssertionError("${file.first} missing. ${report()}")
            published += out
            val bytes = app.contentResolver.openInputStream(out)!!.use { it.readBytes() }
            assertArrayEquals(file.first, file.third, bytes)
            assertEquals(folder, Fixtures.column(out, MediaColumns.RELATIVE_PATH))
            assertEquals("modified date of ${file.first}", modified / 1000, Fixtures.column(out, MediaColumns.DATE_MODIFIED)!!.toLong())
        }
        val exif = ExifInterface(app.contentResolver.openInputStream(Fixtures.find("filesec-gps.jpg")!!)!!)
        assertEquals(48.8584, exif.latLong!![0], 0.001)
        assertEquals("FileSec Test Camera", exif.getAttribute(ExifInterface.TAG_MODEL))
    }

    @Test fun nothingReadableIsLeftOnStorage() = runBlocking {
        val uris = listOf(
            publish(Fixtures.jpegWithGps(), "filesec-leak.jpg", "image/jpeg", "Pictures/FileSecTest/"),
            publish(Fixtures.mp4(), "filesec-leak.mp4", "video/mp4", "Movies/FileSecTest/"),
        )
        // Proves the search works before relying on it finding nothing.
        assertEquals(2, Fixtures.filesContaining(MARKER).size)
        val items = import(*uris.toTypedArray())
        assertEquals(report(), 2, items.size)
        uris.forEach { app.contentResolver.delete(it, null, null) }

        val vault = Fixtures.vault()
        items.forEach { assertTrue("${it.name} has a thumbnail", it.hasThumbnail) }
        val photo = items.first { it.isImage }
        assertNotNull(Thumbnails.decodeImage(vault.openContent(photo), photo.size, 4096))
        play(items.first { it.isVideo })
        val shared = share(items)
        shared.forEach { uri -> app.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }

        assertEquals(emptyList<String>(), Fixtures.filesContaining(MARKER))
        assertEquals(emptyList<String>(), Fixtures.filesContaining("filesec-leak"))
        app.vaults.lock()
        assertEquals(emptyList<String>(), Fixtures.filesContaining("filesec-leak"))
    }

    private fun play(item: Item) {
        val vault = Fixtures.vault()
        val ended = CountDownLatch(1)
        var error: Exception? = null
        lateinit var player: ExoPlayer
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player = ExoPlayer.Builder(app).build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) ended.countDown() }
                    override fun onPlayerError(e: androidx.media3.common.PlaybackException) { error = e; ended.countDown() }
                })
                setMediaSource(ProgressiveMediaSource.Factory(EncryptedDataSource.Factory { vault.openContent(item) }).createMediaSource(MediaItem.fromUri("filesec://x")))
                prepare()
                play()
            }
        }
        assertTrue("video finished playing", ended.await(60, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().runOnMainSync { player.release() }
        error?.let { throw AssertionError("Playback failed", it) }
    }

    private fun share(items: List<Item>, clean: Boolean = false): List<Uri> {
        val chooser = app.shares.createIntent(Fixtures.vault(), items, clean)
        val send = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        return if (send.action == Intent.ACTION_SEND) listOf(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java)!!)
        else IntentCompat.getParcelableArrayListExtra(send, Intent.EXTRA_STREAM, Uri::class.java)!!
    }

    @Test fun sharedFilesAreSeekableSurviveLockingAndStop() = runBlocking {
        val bytes = Fixtures.jpegWithGps(3) + ByteArray(300_000) { it.toByte() }
        val item = Fixtures.vault().add(Incoming("shared.jpg", "image/jpeg", 1, open = { bytes.inputStream() }), null)
        val uri = share(listOf(item)).single()
        assertEquals("shared.jpg", Fixtures.column(uri, OpenableColumns.DISPLAY_NAME))
        assertEquals(bytes.size.toString(), Fixtures.column(uri, OpenableColumns.SIZE))

        app.vaults.lock()
        assertArrayEquals(bytes, app.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        app.contentResolver.openFileDescriptor(uri, "r")!!.use {
            val part = ByteArray(1000)
            assertEquals(1000, Os.pread(it.fileDescriptor, part, 0, 1000, 200_001))
            assertArrayEquals(bytes.copyOfRange(200_001, 201_001), part)
        }
        assertThrows(FileNotFoundException::class.java) { app.contentResolver.openFileDescriptor(uri, "w") }
        val guess = uri.buildUpon().path("/" + "0".repeat(32)).build()
        assertThrows(FileNotFoundException::class.java) { app.contentResolver.openInputStream(guess) }
        app.shares.stopAll()
        assertThrows(FileNotFoundException::class.java) { app.contentResolver.openInputStream(uri) }
        Unit
    }

    /** The shell runs as a different user, so it stands in for another app on the phone. */
    @Test fun anotherAppReadsOnlyWhatItWasGiven() = runBlocking {
        val item = Fixtures.vault().add(Incoming("other.txt", "text/plain", 1, open = { "for another app".byteInputStream() }), null)
        val uri = share(listOf(item)).single()
        assertFalse(shell("content read --uri $uri").contains("for another app"))
        app.grantUriPermission("com.android.shell", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals("for another app", shell("content read --uri $uri"))
        app.vaults.lock()
        assertEquals("for another app", shell("content read --uri $uri"))
        app.shares.stopAll()
        assertFalse(shell("content read --uri $uri").contains("for another app"))
    }

    private fun shell(command: String): String {
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() }
    }

    /** A killed move-out leaves a hidden, unfinished plaintext file. The next unlock must remove it. */
    @Test fun unfinishedMoveOutIsRemoved() = runBlocking {
        val uri = app.contentResolver.insert(
            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            android.content.ContentValues().apply {
                put(MediaColumns.DISPLAY_NAME, "filesec-unfinished.txt")
                put(MediaColumns.IS_PENDING, 1)
            },
        )!!
        published += uri
        app.contentResolver.openOutputStream(uri)!!.use { it.write("$MARKER unfinished".toByteArray()) }
        assertEquals(1, Fixtures.filesContaining("$MARKER unfinished").size)
        app.transfers.removeLeftovers(Fixtures.vault())
        assertEquals(emptyList<String>(), Fixtures.filesContaining("$MARKER unfinished"))
    }

    @Test fun cleanedShareHasNoLocationAndVaultCopyIsUntouched() = runBlocking {
        val bytes = Fixtures.jpegWithGps(4)
        val item = Fixtures.vault().add(Incoming("clean.jpg", "image/jpeg", 1, open = { bytes.inputStream() }), null)
        val shared = app.contentResolver.openInputStream(share(listOf(item), clean = true).single())!!.use { it.readBytes() }
        assertNull(ExifInterface(shared.inputStream()).latLong)
        assertFalse(shared.toString(Charsets.ISO_8859_1).contains(MARKER))
        assertArrayEquals(bytes, Fixtures.vault().readContent(item).use { it.readBytes() })
    }

    @Test fun failedImportLeavesNothingBehind() = runBlocking {
        val vault = Fixtures.vault()
        val broken = object : InputStream() {
            var left = 200_000
            override fun read() = if (left-- > 0) 1 else throw IOException("source went away")
        }
        assertThrows(IOException::class.java) { runBlocking { vault.add(Incoming("x.jpg", "image/jpeg", 1, open = { broken }), null) } }
        assertTrue(vault.dao.itemsNow().isEmpty())
        val folder = app.noBackupFilesDir.resolve("vault")
        assertEquals(emptyList<String>(), folder.list()!!.filterNot { it.startsWith("vault.db") })

        // What a killed import would leave is cleared at the next unlock.
        folder.resolve("a".repeat(32) + ".c.tmp").writeText("x")
        folder.resolve("b".repeat(32) + ".c").writeText("x")
        val kept = vault.add(Incoming("ok.txt", "text/plain", 1, open = { "ok".byteInputStream() }), null)
        app.transfers.removeLeftovers(vault)
        assertEquals(listOf("${kept.id}.c"), folder.list()!!.filterNot { it.startsWith("vault.db") })
    }

    /** Pressing Stop while the item is being saved must not leave an entry without its file. */
    @Test fun stoppingDuringTheFinalSaveKeepsTheFile() = runBlocking {
        val vault = Fixtures.vault()
        val import = launch(Dispatchers.IO) {
            val job = coroutineContext[Job]!!
            vault.add(
                Incoming("stopped.txt", "text/plain", 1, open = { "still here".byteInputStream() }), null,
                original = { job.cancel(); null },
            )
        }
        import.join()
        val item = vault.dao.itemsNow().single()
        assertEquals("still here", vault.readContent(item).use { it.readBytes().decodeToString() })
    }

    @Test fun cleanupDoesNotTouchAMoveOutInProgress() = runBlocking {
        val vault = Fixtures.vault()
        val bytes = ByteArray(3_000_000) { it.toByte() }
        val item = vault.add(Incoming("filesec-busy.bin", "application/octet-stream", 1, open = { bytes.inputStream() }), null)
        val exporter = Exporter(app)
        var cleanup: Job? = null
        val exported = exporter.export(vault, item, null) {
            if (cleanup == null) { cleanup = launch(Dispatchers.IO) { exporter.removeUnfinished() }; Thread.sleep(500) }
        }
        published += exported.uri
        cleanup!!.join()
        assertArrayEquals(bytes, app.contentResolver.openInputStream(exported.uri)!!.use { it.readBytes() })
    }

    @Test fun damagedVaultFileIsNeverMovedOut() = runBlocking {
        val vault = Fixtures.vault()
        val item = vault.add(Incoming("filesec-damaged.txt", "text/plain", 1, folder = "Download/FileSecTest/", open = { ByteArray(200_000).inputStream() }), null)
        val blob = vault.blobFile(item.id, club.vandersluis.filesec.core.BlobKind.CONTENT)
        blob.writeBytes(blob.readBytes().also { it[150_000] = (it[150_000] + 1).toByte() })
        app.transfers.export(vault, listOf(item), null, remove = true)
        Fixtures.awaitIdle()
        assertEquals(1, vault.dao.itemsNow().size)
        assertNull(Fixtures.find("filesec-damaged.txt"))
    }

    @Test fun lockWaitsForARunningTransfer() = runBlocking {
        val vault = Fixtures.vault()
        assertTrue(vault.retain())
        app.vaults.lock()
        assertNull(app.vaults.open.value)
        vault.add(Incoming("late.txt", "text/plain", 1, open = { "late".byteInputStream() }), null)
        assertSame("reuses the vault still in use", vault, Fixtures.vault())
        vault.release()
        app.vaults.lock()
        assertThrows(IllegalStateException::class.java) { vault.withMasterKey { } }
        assertEquals(1, Fixtures.vault().dao.itemsNow().size)
    }

    @Test fun pinRecoveryAndWrongAttempts() = runBlocking {
        Fixtures.vault()
        app.vaults.lock()
        assertEquals(UnlockResult.Wrong(0), app.vaults.unlock("00000000".toCharArray()))
        assertNull(app.vaults.open.value)
        assertThrows(WrongKeyException::class.java) { runBlocking { app.vaults.recover(ByteArray(32), "11223344".toCharArray()) } }
        app.vaults.recover(Fixtures.secret, "11223344".toCharArray())
        assertNotNull(app.vaults.open.value)
        app.vaults.lock()
        repeat(5) { app.vaults.unlock("00000000".toCharArray()) }
        assertTrue("must wait even with the right PIN", app.vaults.unlock("11223344".toCharArray()) is UnlockResult.Wait)
        app.vaults.recover(Fixtures.secret, PIN.toCharArray())
        assertNotNull(app.vaults.open.value)
    }
}
