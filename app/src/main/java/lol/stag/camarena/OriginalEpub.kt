package lol.stag.camarena

import java.io.EOFException
import java.io.DataInputStream
import java.io.BufferedInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal const val EPUB_MIME = "application/epub+zip"
internal enum class WrappedImage(val extension: String, val mime: String, vararg val aliases: String) {
    HEIC("heic", "image/heic", "image/heic-sequence"),
    HEIF("heif", "image/heif", "image/heif-sequence"),
    AVIF("avif", "image/avif", "image/avif-sequence"),
    JXL("jxl", "image/jxl"),
    ICO("ico", "image/vnd.microsoft.icon", "image/x-icon");

    val payload get() = "original.$extension"
    // OCF requires the uncompressed mimetype first. Both ASCII local headers have no extra data.
    val payloadOffset get() = 30L + "mimetype".length + EPUB_MIME.length + 30L + payload.length
    companion object {
        fun of(name: String, mime: String): WrappedImage? {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return entries.firstOrNull { it.extension == ext } ?: (if (ext == "hif") HEIF else null)
                ?: entries.firstOrNull { it.mime == mime || mime in it.aliases }
        }
    }
}

internal val Media.wrapped get() = if (video || isRaw) null else WrappedImage.of(name, mime)
internal fun originalDownloadLink(url: String, kind: WrappedImage, name: String, size: Long): String {
    val uri = URI(url)
    require(uri.scheme == "https" && uri.rawAuthority == "attachments.are.na" && uri.rawFragment == null &&
        uri.path.endsWith(".epub", ignoreCase = true) && size in 1..(25L * 1024 * 1024))
    fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    val start = kind.payloadOffset
    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it == kind.extension || (kind == WrappedImage.HEIF && it == "hif") }
        ?: kind.extension
    // Keep the filename in the fragment, so the Pages server receives only the required URL and range.
    return "[Download original .$ext image](https://tuta-amb.github.io/cam.are.na/unepub.html?url=${encode(url)}&range=$start-${start + size - 1}#${encode(name)})"
}

/** BMP, TIFF and DNG are uploaded as they are. Are.na keeps the bytes but its own preview cannot show them. */
internal enum class DirectImage(val verb: String) { BMP("Preview"), TIFF("Preview"), DNG("Download") }

internal val Media.direct get() = when {
    video -> null
    isRaw -> DirectImage.DNG
    name.endsWith(".tif", true) || name.endsWith(".tiff", true) || mime == "image/tiff" -> DirectImage.TIFF
    name.endsWith(".bmp", true) || mime == "image/bmp" || mime == "image/x-ms-bmp" -> DirectImage.BMP
    else -> null
}

/** A .tif can be a DNG: only the DNGVersion tag (50706) in the first directory decides. */
internal fun hasDngTag(input: InputStream): Boolean {
    val data = DataInputStream(BufferedInputStream(input))
    fun skip(count: Long) { var left = count; while (left > 0) { val step = data.skip(left); if (step <= 0) { data.readByte(); left-- } else left -= step } }
    return try {
        val order = data.readUnsignedShort()
        if (order != 0x4949 && order != 0x4d4d) return false
        val little = order == 0x4949
        fun short() = data.readUnsignedShort().let { if (little) (it ushr 8) or ((it and 0xff) shl 8) else it }
        if (short() != 42) return false
        val at = data.readInt().let { if (little) Integer.reverseBytes(it) else it }.toLong() and 0xffffffffL
        if (at < 8) return false
        skip(at - 8)
        repeat(short()) {
            if (short() == 50706) return true
            skip(10)
        }
        false
    } catch (e: EOFException) { false }
}

internal fun directImageNote(url: String, kind: DirectImage, name: String): String {
    val uri = URI(url)
    require(uri.scheme == "https" && uri.rawAuthority == "d2w9rnfcy7mm78.cloudfront.net" && uri.rawFragment == null &&
        Regex("/\\d+/original_[0-9a-f]+\\.(bmp|tiff?)", RegexOption.IGNORE_CASE).matches(uri.rawPath))
    fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    val ext = when (kind) {
        DirectImage.DNG -> "dng"
        DirectImage.BMP -> "bmp"
        DirectImage.TIFF -> if (name.endsWith(".tiff", true)) "tiff" else "tif"
    }
    val link = "[${kind.verb} original .$ext image](https://tuta-amb.github.io/cam.are.na/unepub.html?url=${encode(url)}#${encode(name)})"
    return if (kind == DirectImage.DNG) "$link\n\n(originally .DNG, encapsulated as .TIFF for Are.na)" else link
}

internal const val EPUB_OVERHEAD_LIMIT = 16_384L
private const val CONTAINER = "META-INF/container.xml"
private const val PACKAGE = "package.opf"
private const val PAGE = "index.xhtml"
private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
private const val ENTRY_TIME = 315_619_200_000L // Even west of UTC the DOS ZIP date is in range.

private fun xmlText(value: String): String = buildString {
    for (cp in value.codePoints().toArray()) when (cp) {
        38 -> append("&amp;")
        60 -> append("&lt;")
        62 -> append("&gt;")
        in 32..0xd7ff, in 0xe000..0xfffd, in 0x10000..0x10ffff -> appendCodePoint(cp)
        else -> append('\ufffd')
    }
}

/** A minimal, single-page EPUB 3 with an unchanged image and no embedded cover copy. */
internal suspend fun writeOriginalEpub(file: File, kind: WrappedImage, name: String, size: Long, read: () -> InputStream) {
    require(size in 1..(25L * 1024 * 1024))
    val mime = EPUB_MIME.toByteArray()
    val title = xmlText(name)
    val modified = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    val actualCrc = CRC32()
    val buf = ByteArray(65_536)
    suspend fun readOriginal(consume: (ByteArray, Int) -> Unit) = read().buffered().use { source ->
        var left = size
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val n = source.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            check(n > 0) { "Original ended early" }
            consume(buf, n); left -= n
        }
        check(source.read() == -1) { "Original grew while reading" }
    }
    // ZIP STORE needs the CRC before the local header. Read twice instead of buffering the photo in memory.
    readOriginal { bytes, n -> actualCrc.update(bytes, 0, n) }
    ZipOutputStream(file.outputStream().buffered()).use { zip ->
        fun stored(path: String, length: Long, checksum: Long) = ZipEntry(path).apply {
            time = ENTRY_TIME; method = ZipEntry.STORED; this.size = length; compressedSize = length; crc = checksum
        }
        zip.putNextEntry(stored("mimetype", mime.size.toLong(), CRC32().apply { update(mime) }.value))
        zip.write(mime); zip.closeEntry()
        zip.putNextEntry(stored(kind.payload, size, actualCrc.value))
        readOriginal { bytes, n -> zip.write(bytes, 0, n) }
        zip.closeEntry()
        fun text(path: String, data: String) {
            zip.putNextEntry(ZipEntry(path).apply { time = ENTRY_TIME })
            zip.write((XML + data).toByteArray()); zip.closeEntry()
        }
        text(CONTAINER, """<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="$PACKAGE" media-type="application/oebps-package+xml"/></rootfiles></container>""")
        text(PACKAGE, """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">urn:uuid:${UUID.randomUUID()}</dc:identifier><dc:title>$title</dc:title><dc:language>en</dc:language><meta property="dcterms:modified">$modified</meta></metadata><manifest><item id="page" href="$PAGE" media-type="application/xhtml+xml" properties="nav"/><item id="original" href="${kind.payload}" media-type="${kind.mime}" fallback="page"/></manifest><spine><itemref idref="page"/></spine></package>""")
        text(PAGE, """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" lang="en" xml:lang="en"><head><title>$title</title></head><body><nav epub:type="toc"><h1>Contents</h1><ol><li><a href="#original">Original image</a></li></ol></nav><h2 id="original">$title</h2><p>The original bytes are in <code>${kind.payload}</code> inside this EPUB.</p></body></html>""")
    }
    check(file.length() <= size + EPUB_OVERHEAD_LIMIT && hasStoredHeader(file, kind, size, actualCrc.value))
}

/** Inspect without extracting paths or trusting ZIP sizes alone. Match the actual original bytes. */
internal suspend fun epubOriginalMatches(file: File, kind: WrappedImage, size: Long, local: () -> InputStream,
    progress: (Long) -> Unit = {}): Boolean {
    if (size !in 1..(25L * 1024 * 1024) || file.length() !in 1..(size + EPUB_OVERHEAD_LIMIT)) return false
    ZipFile(file).use { zip ->
        if (zip.size() != 5) return false
        val entries = zip.entries().toList()
        if (entries.map { it.name } != listOf("mimetype", kind.payload, CONTAINER, PACKAGE, PAGE)) return false
        val mime = entries.first()
        if (mime.method != ZipEntry.STORED || mime.size != EPUB_MIME.length.toLong() ||
            !zip.getInputStream(mime).use { originalsMatch(EPUB_MIME.byteInputStream(), it, mime.size) }) return false
        if (entries.subList(2, 5).any { it.size !in 1..EPUB_OVERHEAD_LIMIT }) return false
        val original = entries[1]
        if (original.method != ZipEntry.STORED || original.size != size || !hasStoredHeader(file, kind, size, original.crc)) return false
        // Read the same physical byte range used by the web downloader, not just the ZIP index.
        return RandomAccessFile(file, "r").use { raw ->
            raw.seek(kind.payloadOffset)
            val bounded = object : InputStream() {
                var remaining = size
                override fun read(): Int = if (remaining == 0L) -1 else raw.read().also { if (it >= 0) remaining-- }
                override fun read(b: ByteArray, off: Int, len: Int): Int = if (remaining == 0L) -1 else
                    raw.read(b, off, minOf(len.toLong(), remaining).toInt()).also { if (it > 0) remaining -= it }
            }
            val remote = CheckedInputStream(bounded, CRC32())
            local().buffered().use { originalsMatch(it, remote, size, progress) } && remote.checksum.value == original.crc
        }
    }
}

/** Check the on-disk offset independently of any offsets claimed by the central directory. */
private fun hasStoredHeader(file: File, kind: WrappedImage, size: Long, crc: Long): Boolean = RandomAccessFile(file, "r").use { zip ->
    fun short() = java.lang.Short.reverseBytes(zip.readShort()).toInt() and 0xffff
    fun word() = Integer.reverseBytes(zip.readInt()).toLong() and 0xffffffffL
    fun entry(name: String, length: Long, checksum: Long): Boolean {
        if (word() != 0x04034b50L) return false
        short() // minimum version
        if ((short() and 0x0800.inv()) != 0 || short() != ZipEntry.STORED) return false
        word() // timestamp
        if (word() != checksum || word() != length || word() != length || short() != name.length || short() != 0) return false
        return ByteArray(name.length).apply { zip.readFully(this) }.contentEquals(name.toByteArray())
    }
    val mime = EPUB_MIME.toByteArray()
    val checksum = CRC32().apply { update(mime) }.value
    if (!entry("mimetype", mime.size.toLong(), checksum)) return@use false
    if (!ByteArray(mime.size).apply { zip.readFully(this) }.contentEquals(mime)) return@use false
    entry(kind.payload, size, crc) && zip.filePointer == kind.payloadOffset && zip.length() >= kind.payloadOffset + size
}

internal suspend fun copyBounded(source: InputStream, file: File, limit: Long, progress: (Long) -> Unit = {}): Boolean {
    val buf = ByteArray(65_536)
    var left = limit
    file.outputStream().buffered().use { out ->
        while (left > 0) {
            currentCoroutineContext().ensureActive()
            val n = source.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n == -1) return true
            if (n == 0) return false
            out.write(buf, 0, n); left -= n
            progress(limit - left)
        }
    }
    return source.read() == -1
}
