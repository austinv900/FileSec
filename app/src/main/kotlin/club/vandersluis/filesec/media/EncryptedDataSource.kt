package club.vandersluis.filesec.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/** Feeds the video player straight from the encrypted file. Seeking decrypts only what is needed. */
@OptIn(UnstableApi::class)
class EncryptedDataSource(private val openChannel: () -> SeekableByteChannel) : BaseDataSource(false) {
    private var channel: SeekableByteChannel? = null
    private var uri: Uri? = null
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val opened = try {
            openChannel()
        } catch (e: Exception) {
            throw DataSourceException(e, androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        channel = opened
        uri = dataSpec.uri
        val available = opened.size() - dataSpec.position
        if (available < 0) throw DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        opened.position(dataSpec.position)
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(dataSpec.length, available)
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val source = channel ?: throw IOException("Not open")
        val read = source.read(ByteBuffer.wrap(buffer, offset, minOf(length.toLong(), remaining).toInt()))
        if (read < 0) throw IOException("Unexpected end of file")
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val open = channel ?: return
        channel = null
        uri = null
        open.close()
        transferEnded()
    }

    class Factory(private val openChannel: () -> SeekableByteChannel) : DataSource.Factory {
        override fun createDataSource() = EncryptedDataSource(openChannel)
    }
}
