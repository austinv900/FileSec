package club.vandersluis.filesec

import android.net.Uri
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import club.vandersluis.filesec.core.RecoveryPhrase
import club.vandersluis.filesec.core.VaultCipher
import club.vandersluis.filesec.core.WrongKeyException
import club.vandersluis.filesec.data.Album
import club.vandersluis.filesec.data.Incoming
import club.vandersluis.filesec.passkey.PasskeyManager
import club.vandersluis.filesec.security.VaultManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BackupTest {
    private val app = Fixtures.app

    @Test fun backupRestoresIntoAnEmptyVault() = runBlocking {
        val vault = Fixtures.vault()
        vault.dao.itemsNow().forEach { vault.delete(it) }
        val album = Album(VaultCipher.newId(), "Backup album", 1)
        vault.dao.insertAlbum(album)
        val photo = Fixtures.jpegWithGps(6)
        val item = vault.add(Incoming("backup.jpg", "image/jpeg", 5, 6000, "DCIM/Camera/", true, { photo.inputStream() }), album.id)

        val file = File(app.cacheDir, "test.fsvault")
        assertTrue(app.backups.create(vault, Uri.fromFile(file)))
        Fixtures.awaitIdle()
        assertEquals("Backup complete", app.transfers.report.value?.title + app.transfers.report.value?.lines?.takeIf { !file.exists() }.orEmpty().joinToString())
        assertThrows(WrongKeyException::class.java) { app.backups.check(Uri.fromFile(file), RecoveryPhrase.newSecret()) }

        // Restore as a new phone would: a fresh configuration folder and no existing vault.
        val other = object : android.content.ContextWrapper(app) {
            val root = File(app.cacheDir, "other-phone").apply { deleteRecursively(); mkdirs() }
            override fun getNoBackupFilesDir() = root
            override fun getApplicationContext() = this
        }
        val vaults = VaultManager(other)
        val backups = club.vandersluis.filesec.backup.BackupManager(other, vaults, app.transfers)
        try {
            // A damaged backup must leave no vault behind.
            val damaged = File(app.cacheDir, "damaged.fsvault").apply { writeBytes(file.readBytes().let { it.copyOf(it.size - 10) }) }
            backups.restore(Uri.fromFile(damaged), Fixtures.secret, "55667788".toCharArray())
            Fixtures.awaitIdle()
            assertNull(vaults.config.value)
            assertEquals("Restoring failed", app.transfers.report.value?.title)
            damaged.delete()

            backups.restore(Uri.fromFile(file), Fixtures.secret, "55667788".toCharArray())
            Fixtures.awaitIdle()
            assertEquals("Vault restored", app.transfers.report.value?.title)
            val restored = checkNotNull(vaults.open.value)
            val copy = checkNotNull(restored.dao.item(item.id))
            assertArrayEquals(photo, restored.readContent(copy).use { it.readBytes() })
            assertTrue(restored.readThumbnail(copy).isNotEmpty())
            assertEquals(listOf(album.id, "DCIM/Camera/", 6000L, true), listOf(copy.albumId, copy.folder, copy.modifiedAt, copy.favorite))
            assertEquals("Backup album", restored.dao.albumsNow().single { it.id == album.id }.name)
        } finally {
            vaults.lock()
            other.root.deleteRecursively()
            file.delete()
            app.transfers.dismissReport()
        }
    }

    /** Real passkeys need a signed build and a Google account, so this checks everything around them. */
    @Test fun passkeyMessagesAndKeySlot() = runBlocking {
        val salt = ByteArray(32) { it.toByte() }
        val encoded = Base64.encodeToString(salt, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val request = JSONObject(PasskeyManager.requestJson("abc", salt))
        assertEquals("filesec.vandersluis.club", request.getString("rpId"))
        assertEquals(encoded, request.getJSONObject("extensions").getJSONObject("prf").getJSONObject("eval").getString("first"))
        assertEquals("required", JSONObject(PasskeyManager.creationJson(salt)).getJSONObject("authenticatorSelection").getString("userVerification"))

        val reply = JSONObject("""{"clientExtensionResults":{"prf":{"results":{"first":"$encoded"}}}}""")
        assertArrayEquals(salt, PasskeyManager.prfOutput(reply))
        assertNull(PasskeyManager.prfOutput(JSONObject("""{"clientExtensionResults":{"prf":{"enabled":true}}}""")))

        Fixtures.vault()
        app.vaults.enablePasskey("abc", salt, salt)
        app.vaults.lock()
        assertThrows(WrongKeyException::class.java) { runBlocking { app.vaults.unlockPasskey(ByteArray(32)) } }
        app.vaults.unlockPasskey(salt)
        assertNotNull(app.vaults.open.value)
        app.vaults.disablePasskey()
    }
}
