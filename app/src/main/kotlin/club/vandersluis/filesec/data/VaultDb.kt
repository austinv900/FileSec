package club.vandersluis.filesec.data

import android.content.Context
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import club.vandersluis.filesec.core.toHex
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

@Entity(tableName = "albums")
data class Album(@PrimaryKey val id: String, val name: String, val createdAt: Long)

data class AlbumSummary(val id: String, val name: String, val count: Int, val coverId: String?)

@Entity(tableName = "items", indices = [Index("albumId"), Index("takenAt")])
class Item(
    @PrimaryKey val id: String,
    val albumId: String?,
    val name: String,
    val mimeType: String,
    val size: Long,
    val sha256: ByteArray,
    val takenAt: Long,
    val addedAt: Long,
    /** Details Android keeps outside the file, saved so that moving out can restore them. */
    val modifiedAt: Long?,
    val folder: String?,
    val favorite: Boolean,
    val durationMs: Long?,
    val wrappedKey: ByteArray,
    val hasThumbnail: Boolean,
) {
    val isImage get() = mimeType.startsWith("image/")
    val isVideo get() = mimeType.startsWith("video/")

    // Everything except albumId is fixed once imported.
    override fun equals(other: Any?) = other is Item && other.id == id && other.albumId == albumId
    override fun hashCode() = id.hashCode()
}

/** An original that is safely in the vault but still present in main storage. */
@Entity(tableName = "originals")
data class Original(@PrimaryKey val uri: String, val itemId: String, val generation: Long?)

@Dao
interface VaultDao {
    @Query("SELECT * FROM items ORDER BY takenAt DESC, id")
    fun allItems(): Flow<List<Item>>

    @Query("SELECT * FROM items WHERE albumId = :albumId ORDER BY takenAt DESC, id")
    fun albumItems(albumId: String): Flow<List<Item>>

    @Query(
        """SELECT a.id, a.name,
             (SELECT COUNT(*) FROM items WHERE albumId = a.id) AS count,
             (SELECT id FROM items WHERE albumId = a.id AND hasThumbnail ORDER BY takenAt DESC LIMIT 1) AS coverId
           FROM albums a ORDER BY a.name COLLATE NOCASE""",
    )
    fun albumSummaries(): Flow<List<AlbumSummary>>

    @Query("SELECT * FROM items WHERE id = :id")
    suspend fun item(id: String): Item?

    @Query("SELECT * FROM items")
    suspend fun itemsNow(): List<Item>

    @Query("SELECT * FROM albums")
    suspend fun albumsNow(): List<Album>

    @Query("SELECT id FROM items")
    suspend fun itemIds(): List<String>

    @Insert suspend fun insertItem(item: Item)
    @Insert suspend fun insertItems(items: List<Item>)
    @Insert suspend fun insertAlbum(album: Album)
    @Insert suspend fun insertAlbums(albums: List<Album>)

    @Query("DELETE FROM items WHERE id = :id")
    suspend fun deleteItem(id: String)

    @Query("UPDATE items SET albumId = :albumId WHERE id = :id")
    suspend fun setAlbum(id: String, albumId: String?)

    @Query("UPDATE items SET albumId = NULL WHERE albumId = :albumId")
    suspend fun emptyAlbum(albumId: String)

    @Query("UPDATE albums SET name = :name WHERE id = :id")
    suspend fun renameAlbum(id: String, name: String)

    @Query("DELETE FROM albums WHERE id = :id")
    suspend fun deleteAlbumRow(id: String)

    /** Items stay in the vault, outside any album. */
    @Transaction
    suspend fun deleteAlbum(id: String) {
        emptyAlbum(id)
        deleteAlbumRow(id)
    }

    @Transaction
    suspend fun moveItems(ids: List<String>, albumId: String?) = ids.forEach { setAlbum(it, albumId) }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOriginal(original: Original)

    /** The item and the note about its original are saved together or not at all. */
    @Transaction
    suspend fun insertImported(item: Item, original: Original?) {
        insertItem(item)
        original?.let { insertOriginal(it) }
    }

    @Transaction
    suspend fun insertRestored(albums: List<Album>, items: List<Item>) {
        insertAlbums(albums)
        insertItems(items)
    }

    @Query("SELECT o.* FROM originals o JOIN items i ON i.id = o.itemId")
    fun originals(): Flow<List<Original>>

    @Query("DELETE FROM originals WHERE uri = :uri")
    suspend fun forgetOriginal(uri: String)

    @Query("DELETE FROM originals")
    suspend fun forgetOriginals()
}

@Database(entities = [Album::class, Item::class, Original::class], version = 1)
abstract class VaultDb : RoomDatabase() {
    abstract fun dao(): VaultDao

    companion object {
        fun open(context: Context, file: File, key: ByteArray): VaultDb {
            System.loadLibrary("sqlcipher")
            // The x'..' form hands SQLCipher the key directly instead of a password to stretch.
            val factory = SupportOpenHelperFactory("x'${key.toHex()}'".toByteArray(), null, false)
            return Room.databaseBuilder(context, VaultDb::class.java, file.path)
                .openHelperFactory(factory)
                // Originals are deleted once a row is committed, so commits must survive power loss.
                // Write-ahead logging can lose the latest ones.
                .setJournalMode(JournalMode.TRUNCATE)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        db.execSQL("PRAGMA synchronous = FULL")
                    }
                })
                .build()
        }
    }
}
