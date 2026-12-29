package lol.stag.camarena

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val MIB = 1_048_576L
internal data class Media(
    val id: Long, val uri: String, val directory: String, val name: String,
    val mime: String, val bytes: Long, val taken: Long, val modified: Long, val generation: Long = 0, val volumeVersion: String = "", val addedGeneration: Long = 0
) {
    val path get() = directory.trimEnd('/') + "/" + name
    val isRaw get() = name.endsWith(".dng", true)
    val video get() = mime.startsWith("video/")
    /** Formats Are.na's upload service was tested to refuse. The gallery shows them but cannot select them. */
    /** Converted to MP4 just before upload. One that would lose anything is reported as unsupported instead. */
    val matroska get() = mime.lowercase(Locale.ROOT) in MATROSKA_TYPES ||
        (mime.endsWith("/*") || mime == "application/octet-stream") && name.endsWith(".mkv", true)
    val refused get() = !matroska && !isRaw && (mime.lowercase(Locale.ROOT) in REFUSED_TYPES ||
        (mime.endsWith("/*") || mime == "application/octet-stream") && name.substringAfterLast('.', "").lowercase(Locale.ROOT) in REFUSED_EXTENSIONS)
    val tooLarge get() = bytes > (if (video) 250L else 25L) * MIB
    val uploadName get() = if (isRaw) name.dropLast(4) + ".tiff" else if (matroska) "$title.mp4" else name
    // Are.na takes AVI only under its x-msvideo name; the bytes are the same.
    val uploadMime get() = if (isRaw) "image/tiff" else if (matroska) "video/mp4" else if (mime.equals("video/avi", true)) "video/x-msvideo" else mime
    val title get() = name.substringBeforeLast('.', name).ifEmpty { name }
    fun date(zone: ZoneId = ZoneId.systemDefault()): LocalDate = Instant.ofEpochMilli(taken).atZone(zone).toLocalDate()
    fun description(zone: ZoneId = ZoneId.systemDefault()): String = stamp.withZone(zone).format(Instant.ofEpochMilli(taken))
    companion object { private val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT) }
}

private val MATROSKA_TYPES = setOf("video/x-matroska", "video/x-mkv")
private val REFUSED_TYPES = setOf("image/jp2", "image/x-tga", "image/x-targa", "image/tga",
    "image/x-portable-pixmap", "image/qoi", "image/x-qoi",
    // Camera raws other than DNG.
    "image/x-canon-cr2", "image/x-canon-cr3", "image/x-nikon-nef", "image/x-nikon-nrw", "image/x-sony-arw", "image/x-fuji-raf",
    "image/x-olympus-orf", "image/x-panasonic-rw2", "image/x-panasonic-raw", "image/x-pentax-pef", "image/x-samsung-srw",
    // Videos whose upload is refused.
    "video/3gpp", "video/3gpp2", "video/mp2t", "video/mp2ts", "video/mp2p",
    "video/x-ms-wmv", "video/x-ms-asf", "video/x-flv")
private val REFUSED_EXTENSIONS = setOf("jp2", "tga", "ppm", "qoi",
    "cr2", "cr3", "nef", "nrw", "arw", "raf", "orf", "rw2", "pef", "srw",
    "3gp", "3g2", "ts", "wmv", "flv")

internal data class Edition(val media: Media, val label: String?, val cover: Boolean = false)
internal data class Stack(val editions: List<Edition>) {
    val cover get() = editions.first().media
    val key get() = cover.id
}

private val pixels = Regex("^(PXL_[0-9]{8}_[0-9]{6,9}|(?:IMG|MVIMG|VID|PANO)_[0-9]{8}_[0-9]{6}(?:[0-9]{3}|_[0-9]{3})?)([._~].*)?$", RegexOption.IGNORE_CASE)
private val burst = Regex("BURST[_-]?0*([0-9]+)")
private val modes = listOf("ACTION_PAN" to "ACTION PAN", "LONG_EXPOSURE" to "LONG EXP", "MACRO_FOCUS" to "MACRO",
    "PORTRAIT" to "PORTRAIT", "PHOTOSPHERE" to "SPHERE", "PANO" to "PANO", "NIGHT" to "NIGHT",
    "SLOW_MOTION" to "SLOW MO", "SLOMO" to "SLOW MO", "CINEMATIC" to "CINEMATIC", "ADD_ME" to "ADD ME",
    "VIDEO_NIGHT_SIGHT" to "VIDEO NIGHT", "NS" to "VIDEO NIGHT", "EC" to "EC",
    "MOTION" to "MOTION", "MP" to "MOTION", "TIMELAPSE" to "TIME LAPSE", "TS" to "TOP SHOT", "VB" to "BOOST")
private fun word(value: String) = Regex("(?:^|[^A-Z])$value(?:[^A-Z]|$)")
private val knownModes = modes.map { (mode, label) -> word(mode) to label }
private val covers = word("COVER")
private val originals = word("ORIGINA[L]?")
private val edits = word("EDIT(?:ED)?")
private val family = Regex("(?:^|[._])(?:TS-[0-9]{3}|RAW(?:$|[.-])|(?:VB|NS|EC)-[0-9]{2})(?:$|[.-])?")

internal fun stackMedia(media: List<Media>): List<Stack> = media.groupBy { item ->
    val prefix = pixels.matchEntire(item.title)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
    // Do not join unrelated photos with similar timestamps or duplicate filenames in copies/downloads.
    if (prefix != null) item.directory + "|" + prefix else item.directory + "|" + item.title
}.values.flatMap { candidates ->
    val editions = candidates.map { item ->
        val parsed = pixels.matchEntire(item.title)
        val suffix = parsed?.groupValues?.get(2).orEmpty().uppercase(Locale.ROOT)
        val isCover = covers.containsMatchIn(suffix)
        val label = when {
            item.isRaw -> "RAW"
            isCover -> "COVER"
            originals.containsMatchIn(suffix) -> "OG"
            suffix.contains('~') || edits.containsMatchIn(suffix) -> "EDIT"
            burst.containsMatchIn(suffix) -> burst.find(suffix)?.groupValues?.get(1)
            item.name.startsWith("MVIMG_", true) -> "MOTION"
            item.name.startsWith("PANO_", true) -> "PANO"
            else -> knownModes.firstOrNull { it.first.containsMatchIn(suffix) }?.second ?: if (suffix.isNotBlank()) "??" else null
        }
        Edition(item, label, isCover)
    }.sortedWith(compareByDescending<Edition> { it.cover }.thenBy { it.media.isRaw }.thenBy { it.label == "EDIT" }.thenBy { it.media.name })
    val knownPair = editions.any { it.cover || it.label == "RAW" || it.label == "OG" || it.label == "EDIT" || it.label?.toIntOrNull() != null ||
        family.containsMatchIn(pixels.matchEntire(it.media.title)?.groupValues?.get(2).orEmpty().uppercase(Locale.ROOT)) }
    val (recognized, unknown) = editions.partition { it.label != "??" }
    if (knownPair && recognized.isNotEmpty()) listOf(Stack(recognized)) + unknown.map { Stack(listOf(it)) }
    else editions.map { Stack(listOf(it)) }
}.sortedWith(compareByDescending<Stack> { it.cover.taken }.thenByDescending { it.key })

private val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
internal fun scanMedia(context: Context): List<Media> {
    val resolver = context.contentResolver
    val version = MediaStore.getVersion(context, volume)
    val cols = arrayOf("_id", "relative_path", "_display_name", "mime_type", "_size", "datetaken", "date_modified", "date_added", "media_type", "generation_modified", "generation_added")
    val table = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val items = resolver.query(table, cols, "(media_type=1 OR media_type=3) AND is_pending=0 AND is_trashed=0", null, "datetaken DESC")?.use { cur ->
        buildList {
            while (cur.moveToNext()) {
                val id = cur.getLong(0)
                val directory = cur.getString(1)?.takeIf(String::isNotBlank) ?: continue
                val name = cur.getString(2)?.takeIf(String::isNotBlank) ?: continue
                val image = cur.getInt(8) == 1
                val typed = if (image) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val mime = cur.getString(3) ?: if (image) "image/*" else "video/*"
                val modified = cur.getLong(6)
                val taken = cur.getLong(5).takeIf { it > 0 } ?: (modified.takeIf { it > 0 } ?: cur.getLong(7)) * 1000
                val item = Media(id, ContentUris.withAppendedId(typed, id).toString(), directory, name, mime, cur.getLong(4), taken, modified, cur.getLong(9), version, cur.getLong(10))
                add(item)
            }
        }
    } ?: emptyList()
    check(version == MediaStore.getVersion(context, volume))
    return items
}

internal fun matchesMedia(context: Context, item: Media): Boolean = runCatching {
    if (item.volumeVersion.isBlank() || item.volumeVersion != MediaStore.getVersion(context, volume)) return false
    val equal = context.contentResolver.query(Uri.parse(item.uri), arrayOf("relative_path", "_display_name", "_size", "date_modified", "is_trashed", "generation_modified"), null, null, null)?.use { c ->
        c.moveToFirst() && c.getString(0) == item.directory && c.getString(1) == item.name && c.getLong(2) == item.bytes && c.getLong(3) == item.modified && c.getInt(4) == 0 && item.generation != 0L && c.getLong(5) == item.generation
    } ?: false
    equal && item.volumeVersion == MediaStore.getVersion(context, volume)
}.getOrDefault(false)

internal enum class LocalRemovalState { PRESENT, GONE, TRASHED, UNCHECKED }

internal fun removalState(context: Context, item: Media): LocalRemovalState = runCatching {
    val permission = if (Build.VERSION.SDK_INT < 33) Manifest.permission.READ_EXTERNAL_STORAGE
        else if (item.video) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_MEDIA_IMAGES
    if (item.volumeVersion.isBlank() || item.volumeVersion != MediaStore.getVersion(context, volume)) return LocalRemovalState.UNCHECKED
    val options = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
    val state = context.contentResolver.query(Uri.parse(item.uri),
        arrayOf("relative_path", "_display_name", "_size", "is_trashed", "generation_added"), options, null)?.use { c ->
        when {
            !c.moveToFirst() -> if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
                LocalRemovalState.GONE else LocalRemovalState.UNCHECKED
            item.addedGeneration <= 0 || c.getLong(4) != item.addedGeneration -> LocalRemovalState.UNCHECKED
            c.getInt(3) != 0 -> LocalRemovalState.TRASHED
            else -> LocalRemovalState.PRESENT
        }
    } ?: LocalRemovalState.UNCHECKED
    if (item.volumeVersion == MediaStore.getVersion(context, volume)) state else LocalRemovalState.UNCHECKED
}.getOrDefault(LocalRemovalState.UNCHECKED)
