package lol.stag.camarena

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class OriginalEpubTest {
    @Test fun onlyChosenFormatsAreWrapped() {
        for (kind in WrappedImage.entries) {
            assertEquals(kind, WrappedImage.of("A.${kind.extension.uppercase()}", "application/octet-stream"))
            assertEquals(kind, WrappedImage.of("A", kind.mime))
        }
        assertEquals(WrappedImage.HEIF, WrappedImage.of("a.hif", "image/heif"))
        assertEquals(WrappedImage.ICO, WrappedImage.of("an icon", "image/x-icon"))
        for (name in listOf("a.jpg", "a.png", "a.dng", "a.qoi", "a.jp2", "a.tga", "a.ppm"))
            assertNull(WrappedImage.of(name, "image/*"))
    }

    @Test fun directImagesGetPreviewLinksAndDngKeepsDownload() {
        val url = "https://d2w9rnfcy7mm78.cloudfront.net/12/original_ab12.bmp"
        assertEquals("[Preview original .bmp image](https://tuta-amb.github.io/cam.are.na/unepub.html?url=https%3A%2F%2Fd2w9rnfcy7mm78.cloudfront.net%2F12%2Foriginal_ab12.bmp#a%20b.bmp)",
            directImageNote(url, DirectImage.BMP, "a b.bmp"))
        assertTrue(directImageNote(url.replace("bmp", "tiff"), DirectImage.TIFF, "a.tif").startsWith("[Preview original .tif image]("))
        val dng = directImageNote(url.replace("bmp", "tiff"), DirectImage.DNG, "a.dng")
        assertTrue(dng.startsWith("[Download original .dng image]("))
        assertTrue(dng.endsWith("#a.dng)\n\n(originally .DNG, encapsulated as .TIFF for Are.na)"))
    }

    @Test fun dngIsDecidedByItsTagInEitherByteOrder() {
        fun tiff(little: Boolean, tag: Int): ByteArray {
            val buffer = java.nio.ByteBuffer.allocate(40).order(if (little) java.nio.ByteOrder.LITTLE_ENDIAN else java.nio.ByteOrder.BIG_ENDIAN)
            buffer.put(if (little) "II".toByteArray() else "MM".toByteArray()).putShort(42).putInt(12).position(12)
            buffer.putShort(2).putShort(256).position(26)
            buffer.putShort(tag.toShort())
            return buffer.array()
        }
        for (little in listOf(true, false)) {
            assertTrue(hasDngTag(tiff(little, 50706).inputStream()))
            assertFalse(hasDngTag(tiff(little, 257).inputStream()))
        }
        assertFalse(hasDngTag(ByteArray(3).inputStream()))
    }

    @Test fun archiveIncludesOnlyRequiredBookFilesAndExactOriginal() { runBlocking {
        val original = ByteArray(150_021) { it.toByte() }
        val name = "où & <y> \uD83D\uDCF7.ico"
        val file = File.createTempFile("cam-epub-test", ".epub")
        try {
            writeOriginalEpub(file, WrappedImage.ICO, name, original.size.toLong()) { original.inputStream() }
            assertTrue(file.length() - original.size in 1..2048)
            ZipFile(file).use { zip ->
                assertEquals(listOf("mimetype", "original.ico", "META-INF/container.xml", "package.opf", "index.xhtml"),
                    zip.entries().toList().map { it.name })
                assertEquals(EPUB_MIME, zip.getInputStream(zip.getEntry("mimetype")).reader().use { it.readText() })
                assertNull(zip.getEntry("mimetype").extra)
                val page = zip.getInputStream(zip.getEntry("index.xhtml")).reader().use { it.readText() }
                assertTrue(page.contains("où &amp; &lt;y&gt; \uD83D\uDCF7.ico"))
                assertEquals(java.util.zip.ZipEntry.STORED, zip.getEntry("original.ico").method)
                assertArrayEquals(original, zip.getInputStream(zip.getEntry("original.ico")).use { it.readBytes() })
                val offset = WrappedImage.ICO.payloadOffset.toInt()
                assertArrayEquals(original, file.readBytes().copyOfRange(offset, offset + original.size))
            }
            assertTrue(epubOriginalMatches(file, WrappedImage.ICO, original.size.toLong(), { original.inputStream() }))
            assertFalse(epubOriginalMatches(file, WrappedImage.JXL, original.size.toLong(), { original.inputStream() }))
            assertFalse(epubOriginalMatches(file, WrappedImage.ICO, original.size.toLong(), { original.copyOf(original.size + 1).inputStream() }))
            original[65_537] = 100
            assertFalse(epubOriginalMatches(file, WrappedImage.ICO, original.size.toLong(), { original.inputStream() }))
        } finally { file.delete() }
    } }

    @Test fun originalLinkKeepsItsFilenameAndExactInclusiveRange() {
        val src = "https://attachments.are.na/123/hash.epub?17"
        val link = originalDownloadLink(src, WrappedImage.HEIC, "a (b).HEIC", 120L)
        assertEquals("[Download original .heic image](https://tuta-amb.github.io/cam.are.na/unepub.html?url=https%3A%2F%2Fattachments.are.na%2F123%2Fhash.epub%3F17&range=101-220#a%20%28b%29.HEIC)", link)
        assertThrows(IllegalArgumentException::class.java) {
            originalDownloadLink("https://attachments.are.na@example.com/123/hash.epub", WrappedImage.HEIC, "a.heic", 1L)
        }
    }

    @Test fun oversizedTransportStopsAtTheBound() { runBlocking {
        val file = File.createTempFile("cam-epub-limit", ".epub")
        try {
            assertTrue(copyBounded(byteArrayOf(1, 2).inputStream(), file, 2))
            assertFalse(copyBounded(byteArrayOf(1, 2, 3).inputStream(), file, 2))
            assertArrayEquals(byteArrayOf(1, 2), file.readBytes())
        } finally { file.delete() }
    } }
}
