package lol.stag.camarena

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.PreferredColorConfig
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt

private const val COVER_SIDE = 1280
private const val MAX_JXL_PIXELS = 32_000_000L

/** Decode only a representative still for the Are.na cover; never substitute these bytes for the original. */
internal fun wrappedBitmap(resolver: ContentResolver, uri: Uri, kind: WrappedImage, size: Long, side: Int,
    read: () -> InputStream = { checkNotNull(resolver.openInputStream(uri)) }): Bitmap {
    if (kind == WrappedImage.JXL) {
        require(size in 1..(25L * 1024 * 1024))
        val bytes = ByteArray(size.toInt())
        read().buffered().use { input ->
            var offset = 0
            while (offset < bytes.size) {
                val n = input.read(bytes, offset, bytes.size - offset)
                check(n > 0)
                offset += n
            }
            check(input.read() == -1)
        }
        val dimensions = checkNotNull(JxlCoder.getSize(bytes))
        check(dimensions.width > 0 && dimensions.height > 0 && dimensions.width.toLong() * dimensions.height <= MAX_JXL_PIXELS) {
            "JPEG XL is too large to decode for a cover"
        }
        return JxlCoder.decodeSampled(bytes, minOf(side, dimensions.width), minOf(side, dimensions.height), PreferredColorConfig.RGBA_8888)
    }
    return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        val width = info.size.width
        val height = info.size.height
        val longest = maxOf(width, height)
        if (longest > side) {
            val ratio = side.toDouble() / longest
            decoder.setTargetSize((width * ratio).roundToInt().coerceAtLeast(1), (height * ratio).roundToInt().coerceAtLeast(1))
        }
    }
}

internal fun writeWrappedCover(file: File, resolver: ContentResolver, uri: Uri, kind: WrappedImage, size: Long, read: () -> InputStream) {
    val bitmap = wrappedBitmap(resolver, uri, kind, size, COVER_SIDE, read)
    try {
        val opaque = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(opaque).apply {
                drawColor(Color.WHITE)
                drawBitmap(bitmap, 0f, 0f, null)
            }
            file.outputStream().buffered().use { check(opaque.compress(Bitmap.CompressFormat.JPEG, 88, it)) }
        } finally { opaque.recycle() }
    } finally { bitmap.recycle() }
}
