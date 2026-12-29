package lol.stag.camarena

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlin.math.abs

/*
 * Readers for the two containers, independent of the library that converts between them. An MKV is
 * converted only when everything in it is on the lists here, and the MP4 is used only when every
 * track holds the same frames, byte for byte, at the same times.
 */

/** One track: its frames in storage order, hashed, and when each is shown (microseconds). */
internal class TrackFrames(val video: Boolean, val times: LongArray, val digest: ByteArray)

/** A chapter: when it starts, in microseconds, and its name. */
internal data class Chapter(val start: Long, val title: String)

/** What has to arrive intact: the tracks and the chapters. */
internal class Contents(val tracks: List<TrackFrames>, val chapters: List<Chapter>)

/** Something in the file would not survive as an MP4. The message names it. */
internal class NotConvertible(reason: String) : IOException(reason)

private fun require(ok: Boolean, reason: () -> String) { if (!ok) throw NotConvertible(reason()) }

private class Frames(val video: Boolean) {
    private val times = ArrayList<Long>()
    private val hash = MessageDigest.getInstance("SHA-256")
    fun add(time: Long, data: ByteBuffer) {
        hash.update(ByteBuffer.allocate(4).putInt(data.remaining()).apply { flip() })
        hash.update(data)
        times.add(time)
    }
    fun finish() = TrackFrames(video, times.toLongArray(), hash.digest())
}

private class Reader(private val file: FileChannel) {
    val size = file.size()
    private val small = ByteBuffer.allocate(8)
    var at = 0L
    fun bytes(count: Int): ByteBuffer {
        require(count >= 0 && count <= MAX_ELEMENT && at + count <= size) { "a truncated or oversized element" }
        val out = ByteBuffer.allocate(count)
        while (out.hasRemaining()) require(file.read(out, at + out.position()) > 0) { "a truncated file" }
        at += count
        out.flip()
        return out
    }
    fun number(count: Int): Long {
        require(count in 0..8 && at + count <= size) { "a truncated file" }
        small.clear().limit(count)
        while (small.hasRemaining()) require(file.read(small, at + small.position()) > 0) { "a truncated file" }
        at += count
        var value = 0L
        for (i in 0 until count) value = (value shl 8) or (small.get(i).toLong() and 0xff)
        return value
    }
    companion object { const val MAX_ELEMENT = 64 shl 20 }
}

private fun Reader.vint(keepMarker: Boolean): Long {
    val first = number(1).toInt()
    require(first != 0) { "a damaged element" }
    val length = Integer.numberOfLeadingZeros(first) - 23
    var value = (if (keepMarker) first else first and ((1 shl (8 - length)) - 1)).toLong()
    for (i in 1 until length) value = (value shl 8) or number(1)
    // All ones means "size unknown".
    return if (!keepMarker && value == (1L shl (7 * length)) - 1) -1 else value
}

/** Calls [child] for each element up to [end]; [child] may read any part of it. */
private inline fun Reader.elements(end: Long, child: (id: Long, end: Long) -> Unit) {
    while (at < end) {
        val id = vint(true)
        val length = vint(false)
        require(length >= 0 && at + length <= end) { "an element of unknown or wrong size" }
        val next = at + length
        if (id != VOID && id != CRC) child(id, next)
        at = next
    }
}

private const val VOID = 0xECL
private const val CRC = 0xBFL

private class MkvTrack {
    var number = 0L
    var type = 0L
    var codec = ""
    var width = 0L
    var height = 0L
    var displayWidth = 0L
    var displayHeight = 0L
    var frameNanos = 0L
}

private val MKV_VIDEO = setOf("V_MPEG4/ISO/AVC", "V_MPEGH/ISO/HEVC", "V_AV1", "V_VP9")
private val MKV_AUDIO = setOf("A_AAC", "A_OPUS")

/**
 * The contents of a convertible Matroska file: one video, at most one audio, plain chapters and
 * writer or title tags. Throws [NotConvertible] for anything an MP4 copy would not carry.
 */
internal fun readMkv(file: FileChannel): Contents {
    val input = Reader(file)
    require(input.size > 4 && input.vint(true) == 0x1A45DFA3L) { "not a Matroska file" }
    val header = input.vint(false)
    input.at += header
    require(input.vint(true) == 0x18538067L) { "no segment" }
    val declared = input.vint(false)
    val end = if (declared < 0) input.size else input.at + declared
    require(end <= input.size) { "a truncated file" }

    var scale = 1_000_000L // nanoseconds per timestamp tick
    val tracks = LinkedHashMap<Long, Pair<MkvTrack, Frames>>()
    val chapters = ArrayList<Chapter>()
    var editions = 0
    input.elements(end) { id, next ->
        when (id) {
            0x1549A966L -> input.elements(next) { info, infoEnd -> // Info
                if (info == 0x2AD7B1L) scale = input.number((infoEnd - input.at).toInt())
                // Linked segments continue in another file.
                require(info != 0x3CB923L && info != 0x3EB923L && info != 0x4444L) { "linked segments" }
            }
            0x1654AE6BL -> input.elements(next) { entry, entryEnd ->
                require(entry == 0xAEL) { "an unknown track element" }
                val track = input.track(entryEnd)
                require(track.number > 0 && tracks.put(track.number, track to Frames(track.type == 1L)) == null) { "a repeated track" }
            }
            0x1F43B675L -> input.cluster(next, scale, tracks)
            0x1941A469L -> throw NotConvertible("attached files")
            0x1043A770L -> input.elements(next) { edition, editionEnd ->
                require(edition == 0x45B9L && ++editions == 1) { "more than one chapter edition" }
                input.edition(editionEnd, chapters)
            }
            0x1254C367L -> input.tags(next)
            0x114D9B74L, 0x1C53BB6BL -> Unit // SeekHead, Cues
            else -> throw NotConvertible("an unknown element")
        }
    }
    val list = tracks.values.map { it.first }
    require(list.count { it.type == 1L } == 1) { "not exactly one video track" }
    require(list.count { it.type == 2L } <= 1) { "more than one audio track" }
    for (track in list) when (track.type) {
        1L -> require(track.codec in MKV_VIDEO) { "video codec ${track.codec}" }
        2L -> require(track.codec in MKV_AUDIO) { "audio codec ${track.codec}" }
        else -> throw NotConvertible(if (track.type == 17L) "subtitles" else "an extra track")
    }
    val out = tracks.values.map { it.second.finish() }
    require(out.all { it.times.isNotEmpty() }) { "an empty track" }
    require(chapters.size <= 255 && chapters.zipWithNext().all { (x, y) -> x.start < y.start }) { "chapters out of order or too many" }
    return Contents(out, chapters)
}

private fun Reader.text(end: Long): String = String(bytes((end - at).toInt()).array(), Charsets.UTF_8).trimEnd('\u0000')

/** A flat list of named start points is all an MP4 chapter list can hold. */
private fun Reader.edition(end: Long, out: MutableList<Chapter>) {
    val ends = ArrayList<Long?>()
    elements(end) { id, next ->
        when (id) {
            0xB6L -> {
                var start = -1L
                var stop: Long? = null
                var title: String? = null
                elements(next) { atom, atomEnd ->
                    when (atom) {
                        0x91L -> start = number((atomEnd - at).toInt()) / 1000
                        0x92L -> stop = number((atomEnd - at).toInt()) / 1000
                        0x80L -> {
                            require(title == null) { "chapters named in several languages" }
                            elements(atomEnd) { display, displayEnd ->
                                when (display) {
                                    0x85L -> title = text(displayEnd)
                                    0x437CL, 0x437DL -> require(text(displayEnd) in setOf("und", "eng", "en")) { "chapter languages" }
                                    else -> throw NotConvertible("an unsupported chapter property")
                                }
                            }
                        }
                        0x98L -> require(number((atomEnd - at).toInt()) == 0L) { "hidden chapters" }
                        0x4598L -> require(number((atomEnd - at).toInt()) == 1L) { "disabled chapters" }
                        0x73C4L -> Unit
                        else -> throw NotConvertible("nested or linked chapters")
                    }
                }
                require(start >= 0 && (title?.toByteArray()?.size ?: 0) <= 255) { "an unsupported chapter" }
                out.add(Chapter(start, title.orEmpty()))
                ends.add(stop)
            }
            0x45DDL -> require(number((next - at).toInt()) == 0L) { "ordered chapters" }
            0x45BDL -> require(number((next - at).toInt()) == 0L) { "hidden chapters" }
            0x45BCL, 0x45DBL -> Unit
            else -> throw NotConvertible("an unsupported chapter property")
        }
    }
    // An MP4 chapter lasts until the next one, so an end elsewhere would be lost.
    for (i in 0 until ends.size - 1) ends[i]?.let { require(abs(it - out[i + 1].start) <= 1_000) { "gaps between chapters" } }
}

/** Tags that only say which program wrote the file, its title, or its own statistics. */
private val PLAIN_TAGS = setOf("ENCODER", "ENCODING_TOOL", "DURATION", "TITLE", "MAJOR_BRAND", "MINOR_VERSION", "COMPATIBLE_BRANDS",
    "HANDLER_NAME", "VENDOR_ID", "BPS", "NUMBER_OF_FRAMES", "NUMBER_OF_BYTES", "SOURCE_ID")

private fun Reader.tags(end: Long): Unit = elements(end) { id, next ->
    require(id == 0x7373L) { "unknown tags" }
    elements(next) { part, partEnd ->
        if (part == 0x67C8L) elements(partEnd) { field, fieldEnd ->
            when (field) {
                0x45A3L -> {
                    val name = text(fieldEnd).uppercase(java.util.Locale.ROOT)
                    require(name.startsWith("_STATISTICS_") || name.substringBefore('-') in PLAIN_TAGS) { "other tags, such as $name" }
                }
                0x4487L, 0x447AL, 0x447BL, 0x4484L -> Unit // value, language, default
                else -> throw NotConvertible("unsupported tags")
            }
        } else require(part == 0x63C0L) { "unknown tags" }
    }
}

private fun Reader.track(end: Long): MkvTrack {
    val track = MkvTrack()
    fun uint(next: Long) = number((next - at).toInt())
    elements(end) { id, next ->
        when (id) {
            0xD7L -> track.number = uint(next)
            0x83L -> track.type = uint(next)
            0x86L -> track.codec = String(bytes((next - at).toInt()).array(), Charsets.US_ASCII).trimEnd('\u0000')
            0x23E383L -> track.frameNanos = uint(next)
            0x55EEL -> require(uint(next) == 0L) { "extra per-frame data" }
            0xE0L -> elements(next) { video, videoEnd ->
                when (video) {
                    0xB0L -> track.width = uint(videoEnd)
                    0xBAL -> track.height = uint(videoEnd)
                    0x54B0L -> track.displayWidth = uint(videoEnd)
                    0x54BAL -> track.displayHeight = uint(videoEnd)
                    0x54B2L -> require(uint(videoEnd) == 0L) { "a display aspect override" }
                    0x53B8L -> require(uint(videoEnd) == 0L) { "stereo 3D" }
                    0x53C0L -> require(uint(videoEnd) == 0L) { "transparency" }
                    0x54AAL, 0x54BBL, 0x54CCL, 0x54DDL -> require(uint(videoEnd) == 0L) { "cropping" }
                    0x55B0L -> elements(videoEnd) { colour, colourEnd ->
                        require(colour != 0x55BCL && colour != 0x55BDL && colour != 0x55D0L) { "HDR metadata" }
                        if (colour == 0x55BAL) require(uint(colourEnd).let { it != 16L && it != 18L }) { "HDR video" }
                    }
                    0x9AL, 0x9DL, 0x54B3L, 0x2383E3L -> Unit
                    else -> throw NotConvertible("an unsupported video property")
                }
            }
            0x73C5L, 0xB9L, 0x88L, 0x55AAL, 0x9CL, 0x6DE7L, 0x6DF8L, 0x234E7AL, 0x536EL, 0x22B59CL, 0x22B59DL,
            0x63A2L, 0x258688L, 0x56AAL, 0x56BBL, 0xE1L, 0xAAL, 0x55ABL, 0x55ACL, 0x55ADL, 0x55AEL, 0x55AFL -> Unit
            else -> throw NotConvertible("an unsupported track property")
        }
    }
    require(track.displayWidth == 0L || track.displayWidth == track.width) { "a display size override" }
    require(track.displayHeight == 0L || track.displayHeight == track.height) { "a display size override" }
    return track
}

private fun Reader.cluster(end: Long, scale: Long, tracks: Map<Long, Pair<MkvTrack, Frames>>) {
    var base = 0L
    fun block(blockEnd: Long) {
        val (track, frames) = tracks[vint(false)] ?: throw NotConvertible("a frame for an unlisted track")
        val time = (base + number(2).toShort()) * scale / 1000
        val lacing = (number(1).toInt() shr 1) and 3
        val sizes: List<Long> = if (lacing == 0) listOf(blockEnd - at) else {
            val count = number(1).toInt() + 1
            val first = ArrayList<Long>(count)
            when (lacing) {
                1 -> repeat(count - 1) { // Xiph
                    var total = 0L
                    do { val part = number(1); total += part } while (part == 255L)
                    first.add(total)
                }
                3 -> if (count > 1) { // EBML: first size, then signed differences
                    var previous = vint(false)
                    first.add(previous)
                    repeat(count - 2) {
                        val start = at
                        val raw = vint(false)
                        val length = (at - start).toInt()
                        previous += raw - ((1L shl (7 * length - 1)) - 1)
                        first.add(previous)
                    }
                }
            }
            val rest = blockEnd - at - first.sum()
            if (lacing == 2) { require(rest % count == 0L) { "damaged lacing" }; List(count) { rest / count } }
            else first + rest
        }
        // A block has one time; frames laced into it follow one frame duration apart.
        sizes.forEachIndexed { i, length -> frames.add(time + i * track.frameNanos / 1000, bytes(length.toInt())) }
    }
    elements(end) { id, next ->
        when (id) {
            0xE7L -> base = number((next - at).toInt())
            0xA3L -> block(next)
            0xA0L -> elements(next) { child, childEnd ->
                when (child) {
                    0xA1L -> block(childEnd)
                    0x9BL, 0xFBL, 0xFAL, 0x75A2L -> Unit // duration, references, priority, end padding
                    else -> throw NotConvertible("extra per-frame data")
                }
            }
            0xA7L, 0xABL, 0x5854L -> Unit
            else -> throw NotConvertible("an unknown cluster element")
        }
    }
}

/** The tracks and chapter list of an ordinary (not fragmented) MP4. */
internal fun readMp4(file: FileChannel): Contents {
    val input = Reader(file)
    fun boxes(start: Long, end: Long): List<Triple<String, Long, Long>> {
        val out = ArrayList<Triple<String, Long, Long>>()
        var at = start
        while (at + 8 <= end) {
            input.at = at
            var length = input.number(4)
            val type = String(input.bytes(4).array(), Charsets.ISO_8859_1)
            if (length == 1L) length = input.number(8) else if (length == 0L) length = end - at
            require(length >= input.at - at && at + length <= end) { "a damaged MP4" }
            out.add(Triple(type, input.at, at + length))
            at += length
        }
        return out
    }
    fun List<Triple<String, Long, Long>>.box(type: String) = firstOrNull { it.first == type }
    fun inside(box: Triple<String, Long, Long>) = boxes(box.second, box.third)
    fun body(box: Triple<String, Long, Long>): ByteBuffer { input.at = box.second; return input.bytes((box.third - box.second).toInt()) }
    fun ByteBuffer.uint() = int.toLong() and 0xffffffffL

    val moov = boxes(0, input.size).box("moov") ?: throw NotConvertible("an MP4 with no index")
    val movie = inside(moov)
    val movieScale = movie.box("mvhd")?.let { body(it) }?.let { b -> b.position(if (b.get(0).toInt() == 1) 20 else 12); b.uint() } ?: 1000L
    val chapters = ArrayList<Chapter>()
    movie.box("udta")?.let { inside(it).box("chpl") }?.let { box ->
        val b = body(box); b.position(8)
        repeat(b.get().toInt() and 0xff) {
            val start = b.long / 10
            val title = ByteArray(b.get().toInt() and 0xff).also { b.get(it) }
            chapters.add(Chapter(start, String(title, Charsets.UTF_8)))
        }
    }
    val tracks = movie.filter { it.first == "trak" }.map { trak ->
        val parts = inside(trak)
        val mdia = inside(parts.box("mdia")!!)
        val timescale = body(mdia.box("mdhd")!!).let { b -> b.position(if (b.get(0).toInt() == 1) 20 else 12); b.uint() }
        val handler = body(mdia.box("hdlr")!!).let { b -> String(ByteArray(4).also { b.position(8); b.get(it) }, Charsets.ISO_8859_1) }
        val table = inside(inside(mdia.box("minf")!!).box("stbl")!!)
        val sizes = body(table.box("stsz")!!).let { b -> b.position(4); val fixed = b.uint(); val count = b.uint().toInt()
            require(count in 0..5_000_000) { "too many frames" }; LongArray(count) { if (fixed != 0L) fixed else b.uint() } }
        val offsets = (table.box("stco") ?: table.box("co64"))!!.let { box -> body(box).let { b -> b.position(4)
            LongArray(b.uint().toInt()) { if (box.first == "co64") b.long else b.uint() } } }
        val runs = body(table.box("stsc")!!).let { b -> b.position(4); List(b.uint().toInt()) { val first = b.uint(); val per = b.uint(); b.uint(); first to per } }
        fun expand(box: Triple<String, Long, Long>?): LongArray {
            val out = LongArray(sizes.size)
            if (box == null) return out
            val b = body(box); b.position(4)
            var i = 0
            repeat(b.uint().toInt()) { val count = b.uint(); val value = b.int.toLong(); for (n in 0 until count) if (i < out.size) out[i++] = value }
            return out
        }
        val deltas = expand(table.box("stts"))
        val composition = expand(table.box("ctts"))
        // An edit list can delay a track or skip its start.
        var shift = 0L
        parts.box("edts")?.let { inside(it).box("elst") }?.let { box ->
            val b = body(box); val long = b.get(0).toInt() == 1; b.position(4)
            repeat(b.uint().toInt()) {
                val duration = if (long) b.long else b.uint()
                val media = if (long) b.long else b.int.toLong()
                b.int
                shift += if (media == -1L) duration * 1_000_000 / movieScale else -media * 1_000_000 / timescale
            }
        }
        val frames = Frames(handler == "vide")
        var sample = 0
        var decode = 0L
        var run = 0
        for (chunk in offsets.indices) {
            while (run + 1 < runs.size && runs[run + 1].first <= chunk + 1) run++
            input.at = offsets[chunk]
            for (n in 0 until runs[run].second) {
                if (sample >= sizes.size) break
                frames.add((decode + composition[sample]) * 1_000_000 / timescale + shift, input.bytes(sizes[sample].toInt()))
                decode += deltas[sample]
                sample++
            }
        }
        require(sample == sizes.size && (handler == "vide" || handler == "soun")) { "an unexpected MP4 track" }
        frames.finish()
    }
    return Contents(tracks, chapters)
}

/**
 * Adds a chapter list (the "chpl" box that ffmpeg, mpv and VLC read) to a finished MP4. The index is
 * rewritten at the end of the file and the old one blanked, so no frame moves.
 */
internal fun writeChapters(file: FileChannel, chapters: List<Chapter>) {
    if (chapters.isEmpty()) return
    fun read(at: Long, count: Int): ByteBuffer {
        val out = ByteBuffer.allocate(count)
        while (out.hasRemaining()) require(file.read(out, at + out.position()) > 0) { "a damaged MP4" }
        out.flip()
        return out
    }
    fun box(type: String, body: ByteArray) = ByteBuffer.allocate(8 + body.size).putInt(8 + body.size)
        .put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()
    var at = 0L
    while (at + 8 <= file.size()) {
        val head = read(at, 8)
        val length = head.int.toLong() and 0xffffffffL
        val type = String(ByteArray(4).also { head.get(it) }, Charsets.ISO_8859_1)
        val size = when (length) { 1L -> read(at + 8, 8).long; 0L -> file.size() - at; else -> length }
        require(size >= 8 && at + size <= file.size()) { "a damaged MP4" }
        if (type != "moov") { at += size; continue }
        require(length > 1) { "an oversized MP4 index" }
        val old = read(at + 8, (size - 8).toInt())
        val children = java.io.ByteArrayOutputStream()
        var user = ByteArray(0)
        while (old.remaining() >= 8) {
            val start = old.position()
            val childSize = old.int
            val name = String(ByteArray(4).also { old.get(it) }, Charsets.ISO_8859_1)
            require(childSize >= 8 && start + childSize <= old.limit()) { "a damaged MP4" }
            val child = old.array().copyOfRange(start, start + childSize)
            if (name == "udta") user = child.copyOfRange(8, child.size) else children.write(child)
            old.position(start + childSize)
        }
        val list = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(list).run {
            writeInt(0x01000000); writeInt(0); writeByte(chapters.size)
            for (chapter in chapters) {
                val title = chapter.title.toByteArray(Charsets.UTF_8)
                writeLong(chapter.start * 10); writeByte(title.size); write(title)
            }
        }
        children.write(box("udta", user + box("chpl", list.toByteArray())))
        val moov = ByteBuffer.wrap(box("moov", children.toByteArray()))
        var end = file.size()
        while (moov.hasRemaining()) end += file.write(moov, end)
        file.write(ByteBuffer.wrap("free".toByteArray()), at + 4)
        return
    }
    throw NotConvertible("an MP4 with no index")
}

/** Where the source's chapters belong in a copy that starts at its first picture. */
internal fun chaptersFromStart(source: Contents): List<Chapter> {
    val start = source.tracks.single { it.video }.times.min()
    return source.chapters.map { Chapter(it.start - start, it.title).also { c -> require(c.start >= 0) { "a chapter before the picture" } } }
}

/** Throws unless [made] holds exactly the frames and chapters of [source]. Times may differ by rounding only. */
internal fun checkSameContents(source: Contents, made: Contents) {
    require(source.tracks.size == made.tracks.size) { "a track went missing" }
    // Everything is timed from the first picture, so sound that moved against it is caught.
    fun start(contents: Contents) = contents.tracks.single { it.video }.times.min()
    val a = start(source); val b = start(made)
    for (track in source.tracks) {
        val other = made.tracks.singleOrNull { it.video == track.video } ?: throw NotConvertible("a track went missing")
        require(track.times.size == other.times.size) { "frames went missing" }
        require(track.digest.contentEquals(other.digest)) { "frames changed" }
        val before = track.times.sortedArray()
        val after = other.times.sortedArray()
        // Matroska times are whole milliseconds, and the MP4 records the encoder's lead-in (about 20 to 50 ms) for audio.
        val slack = if (track.video) 2_000L else 50_000L
        for (i in before.indices) require(abs((before[i] - a) - (after[i] - b)) <= slack) { "timing changed" }
    }
    val chapters = chaptersFromStart(source)
    require(chapters.size == made.chapters.size && chapters.indices.all {
        chapters[it].title == made.chapters[it].title && abs(chapters[it].start - made.chapters[it].start) <= 1_000 }) { "chapters changed" }
}
