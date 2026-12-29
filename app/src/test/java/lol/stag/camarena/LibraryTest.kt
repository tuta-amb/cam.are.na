package lol.stag.camarena

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class LibraryTest {
    private fun media(name: String, id: Long = 1, size: Long = 1, folder: String = "DCIM/Camera/") =
        Media(id, "content://fake/$id", folder, name, if (name.endsWith("mp4")) "video/mp4" else "image/jpeg", size, 0, 1)

    @Test fun onlyFormatsAreNaRefusesAreUnselectable() {
        fun of(name: String, mime: String) = Media(1, "content://fake/1", "DCIM/", name, mime, 1, 0, 1)
        for ((name, mime) in listOf("a.jp2" to "image/jp2", "a.tga" to "image/x-tga", "a.ppm" to "image/x-portable-pixmap", "a.qoi" to "application/octet-stream", "a.TGA" to "image/*",
            "a.cr2" to "image/x-canon-cr2", "a.cr3" to "image/x-canon-cr3", "a.nef" to "image/x-nikon-nef", "a.arw" to "image/x-sony-arw", "a.raf" to "image/x-fuji-raf", "a.RW2" to "image/*",
            "a.mkv" to "video/x-matroska", "a.3gp" to "video/3gpp", "a.ts" to "video/mp2ts", "a.wmv" to "video/x-ms-wmv", "a.flv" to "video/x-flv", "a.mkv" to "video/*"))
            assertTrue(name, of(name, mime).refused)
        for ((name, mime) in listOf("a.jpg" to "image/jpeg", "a.bmp" to "image/bmp", "a.tif" to "image/tiff", "a.dng" to "image/x-adobe-dng",
            "a.heic" to "image/heic", "a.ico" to "image/x-icon", "a.mp4" to "video/mp4", "a.mov" to "video/quicktime", "a.webm" to "video/webm", "a.avi" to "video/avi", "a.mpg" to "video/mpeg", "no-extension" to "image/*"))
            assertFalse(name, of(name, mime).refused)
    }

    @Test fun aviUploadsUnderTheNameAreNaAccepts() {
        assertEquals("video/x-msvideo", Media(1, "content://fake/1", "DCIM/", "a.avi", "video/avi", 1, 0, 1).uploadMime)
    }

    @Test fun caps() {
        assertFalse(media("a.jpg", size = 25L shl 20).tooLarge)
        assertTrue(media("a.jpg", size = (25L shl 20)+1).tooLarge)
        assertFalse(media("a.mp4", size = 250L shl 20).tooLarge)
        assertTrue(media("a.mp4", size = (250L shl 20)+1).tooLarge)
    }
    @Test fun rawPairAndOriginalMetadata() {
        val root = "PXL_20261229_081000100.RAW-"
        val raw = media(root + "02.ORIGINAL.dng", 2)
        val cover = media(root + "01.COVER.jpg")
        assertEquals(listOf("COVER", "RAW"), stackMedia(listOf(raw, cover)).single().editions.map { it.label })
        assertEquals(root + "02.ORIGINAL.tiff", raw.uploadName)
        assertEquals(root + "02.ORIGINAL", raw.title)
        assertEquals("DCIM/Camera/" + raw.name, raw.path)
        assertEquals("1970-01-01 00:00:00", raw.description(ZoneOffset.UTC))
        assertEquals(2, stackMedia(listOf(raw.copy(directory = "Downloads/"), cover)).size)
    }
    @Test fun modes() {
        val root = "PXL_20261229_081000100."
        assertEquals("MOTION", stackMedia(listOf(media(root+"MP.jpg"))).single().editions.single().label)
        assertEquals("??", stackMedia(listOf(media(root+"FUTURE_MODE.jpg"))).single().editions.single().label)
        assertEquals(listOf("COVER", "BOOST"), stackMedia(listOf(media(root+"VB-02.MAIN.mp4", 2), media(root+"VB-01.COVER.mp4"))).single().editions.map { it.label })
    }
    @Test fun pixelCameraFamilies() {
        val root = "PXL_20261229_081000100."
        assertEquals("TOP SHOT", stackMedia(listOf(media(root + "TS-000.jpg"))).single().editions.single().label)
        assertEquals("TOP SHOT", stackMedia(listOf(media(root + "TS.mp4"))).single().editions.single().label)
        assertEquals("TIME LAPSE", stackMedia(listOf(media(root + "TIMELAPSE.mp4"))).single().editions.single().label)
        assertEquals("VIDEO NIGHT", stackMedia(listOf(media(root + "NS-02.MAIN.mp4"))).single().editions.single().label)
        assertEquals("EC", stackMedia(listOf(media(root + "EC-02.MAIN.mp4"))).single().editions.single().label)
        assertEquals(2, stackMedia(listOf(media(root + "TS-000.jpg"), media(root + "TS-001.jpg", 2))).single().editions.size)
        assertEquals(2, stackMedia(listOf(media(root + "PANO.jpg"), media(root + "NEW_UNKNOWN_MODE.jpg", 2))).size)
    }
    @Test fun rangesOnlyAdd() {
        val s = (1..5).map { Stack(listOf(Edition(media("$it.jpg", it.toLong()), null))) }
        val selected = setOf(5L) + addRange(s, 2, 0) + addRange(s, 1, 3)
        assertEquals((1L..5L).toSet(), selected)
        assertTrue(addRange(emptyList(), 0, -1).isEmpty())
    }
    @Test fun channelIdOrRealUrl() {
        assertEquals("1002", channelInput("1002"))
        assertEquals("alex", channelOwner("https://www.are.na/alex/film-scans"))
        assertEquals("film-scans", channelInput("https://www.are.na/alex/film-scans"))
        assertNull(channelInput("https://www.are.na.evil.test/alex/film-scans"))
        assertNull(channelInput("https://www.are.na@evil.test/alex/film-scans"))
    }

    @Test fun exactCallbackRoutes() {
        assertTrue(isCallbackRoute("https", "tuta-amb.github.io", "/cam.are.na/oauth-callback", false, false))
        assertTrue(isCallbackRoute("cam.are.na", "oauth", "", false, false))
        assertFalse(isCallbackRoute("https", "tuta-amb.github.io", "/cam.are.na/oauth-callback.html", false, false))
        assertFalse(isCallbackRoute("https", "tuta-amb.github.io:443", "/cam.are.na/oauth-callback", false, false))
        assertFalse(isCallbackRoute("cam.are.na", "oauth", "/extra", false, false))
        assertFalse(isCallbackRoute("cam.are.na", "oauth", "", false, true))
    }

    @Test fun uploadedHistoryRoundTripAndValidation() {
        val paths = setOf("DCIM/Camera/été.jpg", "Pictures/Edited/one.jpg")
        val bytes = HistoryBackup.write(paths)
        assertEquals(paths, HistoryBackup.read(bytes.inputStream()))
        assertFalse(String(bytes).contains("token"))
        assertThrows(IllegalArgumentException::class.java) { HistoryBackup.write(setOf("../hidden/one.jpg")) }
        assertThrows(IllegalArgumentException::class.java) { HistoryBackup.write(setOf("/storage/absolute.jpg")) }
        assertThrows(IllegalArgumentException::class.java) { HistoryBackup.read("{}".byteInputStream()) }
    }
    @Test fun unknownEditionsStayOutOfKnownStack() {
        val stem = "PXL_20261229_081000100."
        val editions = stackMedia(listOf(media(stem+"TS-000.jpg"), media(stem+"TS-001.jpg", 2), media(stem+"FUTURE.jpg", 3)))
        assertEquals(2, editions.size)
        assertEquals(listOf("TOP SHOT", "TOP SHOT"), editions.single { it.editions.size == 2 }.editions.map { it.label })
        assertEquals("??", editions.single { it.editions.size == 1 }.editions.single().label)
    }

    @Test fun onlyCanonicalOriginalForSupportedType() {
        fun parse(type: String, attachment: Boolean = false): Block {
            val image = org.json.JSONObject().put("src", "image-file")
            val payload = org.json.JSONObject().put("id", 77).put("state", "available").put("type", type).put("image", image)
            if (attachment) payload.put("attachment", org.json.JSONObject().put("url", "attachment-file"))
            return parseBlock(payload)
        }
        assertEquals("image-file", parse("Image", true).original)
        assertEquals("attachment-file", parse("Attachment", true).original)
        assertNull(parse("Attachment").original)
        assertNull(parse("Embed", true).original)
    }

    @Test fun comparatorRequiresAllBytesAndNoTrailingData() { kotlinx.coroutines.runBlocking {
        val bytes = ByteArray(65_545) { it.toByte() }
        suspend fun same(other: ByteArray) = originalsMatch(bytes.inputStream(), other.inputStream(), bytes.size.toLong())
        assertTrue(same(bytes))
        assertFalse(same(bytes.copyOf(bytes.size + 1)))
        assertFalse(same(bytes.copyOf(bytes.size - 1)))
        assertFalse(same(bytes.clone().apply { this[lastIndex] = 0 }))
    } }

    @Test fun averageSpeedCountsOnlyTimedTransfers() {
        fun entry(id: Long, status: Status, ms: Long) = Entry(Media(id, "", "DCIM/", "$id.jpg", "image/jpeg", 1_000_000, 0, 0), status, sendMs = ms)
        val entries = listOf(entry(1, Status.SENT, 500), entry(2, Status.SENT, 1500), entry(3, Status.SENT, 0), entry(4, Status.FAILED, 9000))
        assertEquals(1_000_000.0, averageSendSpeed(entries)!!, 0.001)
        assertNull(averageSendSpeed(listOf(entry(3, Status.SENT, 0))))
    }
}
