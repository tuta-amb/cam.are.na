package lol.stag.camarena

import android.content.ContentResolver
import android.media.MediaCodec
import android.media.MediaExtractor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.media3.muxer.MediaMuxerCompat
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

private fun <T> ContentResolver.channel(uri: Uri, use: (FileChannel) -> T): T =
    ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(openFileDescriptor(uri, "r"))).use { use(it.channel) }

/**
 * Moves the video and audio of an MKV into an MP4 without re-encoding. [out] is good only if this
 * returns: every frame and chapter of the source must be in it, unchanged and on time. Throws
 * [NotConvertible] when the file cannot be converted like that; other IO errors are worth retrying.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun remuxToMp4(resolver: ContentResolver, uri: Uri, out: File, progress: () -> Unit = {}) {
    val source = resolver.channel(uri) { readMkv(it) }
    try {
    val extractor = MediaExtractor()
    try {
        checkNotNull(resolver.openFileDescriptor(uri, "r")).use { extractor.setDataSource(it.fileDescriptor) }
        if (extractor.trackCount != source.tracks.size) throw NotConvertible("a track Android cannot read")
        val muxer = MediaMuxerCompat(out.path, MediaMuxerCompat.OUTPUT_FORMAT_MP4)
        try {
            val tracks = IntArray(extractor.trackCount) { muxer.addTrack(extractor.getTrackFormat(it)).also { _ -> extractor.selectTrack(it) } }
            muxer.start()
            val buffer = ByteBuffer.allocateDirect(16 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                progress()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val key = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, extractor.sampleTime, key)
                muxer.writeSampleData(tracks[extractor.sampleTrackIndex], buffer, info)
                extractor.advance()
            }
            muxer.stop()
        } finally { muxer.release() }
    } finally { extractor.release() }
    java.io.RandomAccessFile(out, "rw").use { writeChapters(it.channel, chaptersFromStart(source)) }
    out.inputStream().use { checkSameContents(source, readMp4(it.channel)) }
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (e: RuntimeException) { throw NotConvertible("Android could not convert it: ${e.message}") }
}
