package lol.stag.camarena

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import android.net.Uri
import java.io.File
import kotlinx.coroutines.runBlocking

/** Used only by the isolated screenshot package. Production has no fixture assets. */
internal object Preview {
    private val lock = Any()
    fun seed(context: Context) = synchronized(lock) {
        if (!BuildConfig.DEMO) return@synchronized
        val settings = context.getSharedPreferences("preview-fixtures", Context.MODE_PRIVATE)
        if (settings.getBoolean("seeded", false)) return@synchronized
        verifyWrappedFixtures(context)
        val resolver = context.contentResolver
        val target = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val fixtures = listOf(
            "DCIM/Camera" to "PXL_20261210_104819492.PORTRAIT-01.COVER.jpg",
            "DCIM/Camera" to "PXL_20261210_104819492.PORTRAIT-02.ORIGINAL.jpg",
            "DCIM/Camera" to "PXL_20261210_104901914.MP.jpg",
            "DCIM/Camera" to "PXL_20261210_104920010.jpg",
            "Pictures/Screenshots" to "Screenshot_20261210-110000.png",
            "Pictures/WhatsApp Images" to "IMG-20261210-WA0001.jpg",
            "Pictures/Travel" to "holiday.jpg",
            "DCIM/Camera" to "PXL_20261209_170208114.jpg",
            "DCIM/Camera" to "PXL_20261208_170208114.jpg"
        )
        for ((index, pair) in fixtures.withIndex()) {
            val (folder, name) = pair
            val ext = name.substringAfterLast('.')
            val row = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/")
                put(MediaStore.MediaColumns.MIME_TYPE, if (ext == "png") "image/png" else "image/jpeg")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(target, row))
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { out ->
                    context.assets.open("${index.coerceAtMost(7)}.$ext").use { it.copyTo(out) }
                    if (index == 8) {
                        val padding = ByteArray(1 shl 20)
                        repeat(25) { out.write(padding) }
                    }
                }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        }
        // A format Are.na refuses, shown in the gallery but not selectable.
        val refused = checkNotNull(resolver.insert(target, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "scan.jp2")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Travel/")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jp2")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        checkNotNull(resolver.openOutputStream(refused)).use { out -> context.assets.open("0.jpg").use { it.copyTo(out) } }
        check(resolver.update(refused, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
        check(settings.edit().putBoolean("seeded", true).commit())
    }

    // No network. Run the production codecs, MediaStore access and verification on emulator fixtures.
    private fun verifyWrappedFixtures(context: Context) {
        val resolver = context.contentResolver
        val table = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val directory = "Pictures/CamFormatCheck/"
        val tests = listOf("cover.heic", "cover.heif", "cover.avif", "cover.jxl", "cover.ico", "cover-dib.ico")
        for (name in tests) {
            val type = checkNotNull(WrappedImage.of(name, ""))
            val bytes = context.assets.open("wrapped/$name").use { it.readBytes() }
            val uri = checkNotNull(resolver.insert(table, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
                put(MediaStore.MediaColumns.MIME_TYPE, type.mime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            val jpg = File.createTempFile("cam-cover-fixture-", ".jpg", context.cacheDir)
            val epub = File.createTempFile("cam-send-fixture-", ".epub", context.cacheDir)
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
                val media = scanMedia(context).single { it.name == name && it.directory == directory }
                check(media.wrapped == type && matchesMedia(context, media)) { "Not indexed: $name" }
                val original = MediaStore.setRequireOriginal(uri)
                val read = { checkNotNull(resolver.openInputStream(original)) }
                writeWrappedCover(jpg, resolver, original, type, media.bytes, read)
                val cover = BitmapFactory.decodeFile(jpg.path)
                checkNotNull(cover) { "Cover could not be opened: $name" }
                try {
                    val pixel = cover.getPixel(cover.width / 4, cover.height / 2)
                    check(cover.width >= 16 && cover.height >= 16 && Color.green(pixel) > Color.red(pixel)) { "Wrong cover: $name" }
                } finally { cover.recycle() }
                runBlocking {
                    writeOriginalEpub(epub, type, name, media.bytes, read)
                    check(epubOriginalMatches(epub, type, media.bytes, { bytes.inputStream() })) { "Original changed: $name" }
                }
                Log.i("CamFormatCheck", "Verified $name: MediaStore, JPEG, EPUB")
            } catch (e: Throwable) {
                Log.e("CamFormatCheck", "Failed $name", e)
                throw e
            } finally {
                jpg.delete(); epub.delete(); resolver.delete(uri, null, null)
            }
        }
        verifyHistory(context)
        verifyRemux(context)
    }

    /** The real converter on real Android. Copies stay readable for the CI job to collect. */
    private fun verifyRemux(context: Context) {
        val kept = checkNotNull(context.getExternalFilesDir("converted"))
        for (name in context.assets.list("mkv").orEmpty().filter { it.endsWith(".mkv") }) {
            val source = File(context.cacheDir, name)
            val out = File(kept, name.removeSuffix(".mkv") + ".mp4")
            try {
                context.assets.open("mkv/$name").use { input -> source.outputStream().use { input.copyTo(it) } }
                remuxToMp4(context.contentResolver, Uri.fromFile(source), out)
                Log.i("CamFormatCheck", "Remux converted $name")
            } catch (e: NotConvertible) {
                Log.i("CamFormatCheck", "Remux refused $name: ${e.message}")
                out.delete()
            } catch (e: Exception) {
                Log.e("CamFormatCheck", "Remux crashed $name", e)
                out.delete()
            } finally { source.delete() }
        }
    }

    private fun verifyHistory(context: Context) {
        val name = "preview-history-test.sqlite"
        val account = 77L
        val channel = Channel(3, "Fixture", "fixture", "test", 0, "private")
        val media = Media(1, "content://fixture/1", "DCIM/", "converted.heic", "image/heic", 1, 0, 0)
        try {
            JobDb(context, name).use { db ->
                check(db.importPaths(account, setOf("DCIM/older.jpg")) == 1)
                db.newBatch(account, channel, listOf(media))
                db.creating(account, channel.id, media, "marker")
                db.received(account, media, 18)
                db.success(account, media, false)
                db.finish(0)
                check(media.path !in db.paths(account) && !db.entries().single().verified)
                db.recordRecheck(checkNotNull(db.batch()), db.entries().single())
                check(db.paths(account) == setOf(media.path, "DCIM/older.jpg") && db.entries().single().verified)
            }
            Log.i("CamFormatCheck", "Verified uploaded history and manual recheck")
        } finally { context.deleteDatabase(name) }
    }

}
