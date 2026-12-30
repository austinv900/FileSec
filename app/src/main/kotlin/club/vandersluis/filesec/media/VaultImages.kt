package club.vandersluis.filesec.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import club.vandersluis.filesec.security.VaultManager
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.Options
import java.io.IOException

data class VaultThumb(val itemId: String)
data class VaultPhoto(val itemId: String)
data class DeviceThumb(val uri: Uri)

/** Loads vault images from memory only. There is no disk cache, and locking clears the memory cache. */
fun vaultImageLoader(context: Context, vaults: VaultManager): ImageLoader {
    fun vault() = vaults.open.value ?: throw IOException("Vault is locked")
    suspend fun item(id: String) = vault().dao.item(id) ?: throw IOException("Not in the vault")

    return ImageLoader.Builder(context)
        .diskCache(null)
        .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.2).build() }
        .components {
            add(bitmaps<VaultThumb> {
                val bytes = vault().readThumbnail(item(it.itemId))
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            })
            add(Keyer<VaultThumb> { data, _ -> "thumb:${data.itemId}" })
            add(bitmaps<VaultPhoto> {
                val item = item(it.itemId)
                Thumbnails.decodeImage(vault().openContent(item), item.size, MAX_PHOTO_PX)
            })
            add(bitmaps<DeviceThumb> { context.contentResolver.loadThumbnail(it.uri, Size(384, 384), null) })
            add(Keyer<DeviceThumb> { data, _ -> "device:${data.uri}" })
        }
        .build()
}

private const val MAX_PHOTO_PX = 4096

private inline fun <reified T : Any> bitmaps(noinline load: suspend (T) -> Bitmap?): Fetcher.Factory<T> =
    object : Fetcher.Factory<T> {
        override fun create(data: T, options: Options, imageLoader: ImageLoader) = object : Fetcher {
            override suspend fun fetch(): FetchResult {
                val bitmap = load(data) ?: throw IOException("This image cannot be displayed")
                return ImageFetchResult(bitmap.asImage(), isSampled = true, dataSource = DataSource.MEMORY)
            }
        }
    }
