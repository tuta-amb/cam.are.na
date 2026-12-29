package lol.stag.camarena

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class ContainersTest {
    private fun fixture(name: String) = File("../ci/fixtures/mkv/$name")
    private fun mkv(name: String) = RandomAccessFile(fixture("$name.mkv"), "r").use { readMkv(it.channel) }
    private fun mp4(name: String) = RandomAccessFile(fixture("$name.mp4"), "r").use { readMp4(it.channel) }

    @Test fun copiesHoldingTheSameFramesPass() {
        for (name in listOf("h264-aac", "hevc-opus", "av1-opus", "vp9-opus")) checkSameContents(mkv(name), mp4(name))
    }

    @Test fun anythingAnMp4WouldLoseIsRefused() {
        for (name in listOf("subs", "two-audio", "attachment", "mp3", "custom-tag")) assertThrows(NotConvertible::class.java) { mkv(name) }
    }

    @Test fun missingOrChangedOrMovedFramesAreCaught() {
        val source = mkv("h264-aac")
        val (video, audio) = source.tracks.partition { it.video }.let { it.first.single() to it.second.single() }
        val bad = listOf(
            listOf(video),
            listOf(video, TrackFrames(false, audio.times.copyOf(audio.times.size - 1), audio.digest)),
            listOf(video, TrackFrames(false, audio.times, ByteArray(32))),
            listOf(video, TrackFrames(false, LongArray(audio.times.size) { audio.times[it] + 200_000 }, audio.digest)))
        for (made in bad) assertThrows(NotConvertible::class.java) { checkSameContents(source, Contents(made, emptyList())) }
    }

    @Test fun chaptersAreCarriedAndCompared() {
        val source = mkv("chapters")
        assertEquals(listOf("Intro", "Éclair"), source.chapters.map { it.title })
        val copy = File.createTempFile("chapters", ".mp4").apply { fixture("chapters.mp4").copyTo(this, overwrite = true); deleteOnExit() }
        assertThrows(NotConvertible::class.java) { checkSameContents(source, RandomAccessFile(copy, "r").use { readMp4(it.channel) }) }
        RandomAccessFile(copy, "rw").use { writeChapters(it.channel, chaptersFromStart(source)) }
        checkSameContents(source, RandomAccessFile(copy, "r").use { readMp4(it.channel) })
    }

    @Test fun mkvIsUploadedAsMp4() {
        val media = Media(1, "content://fake/1", "DCIM/", "a.mkv", "video/x-matroska", 1, 0, 1)
        assertFalse(media.refused)
        assertEquals("a.mp4", media.uploadName)
        assertEquals("video/mp4", media.uploadMime)
    }
}
