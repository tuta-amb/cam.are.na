package lol.stag.camarena

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore

/** Used only by the isolated screenshot package. Production has no fixture assets. */
internal object Preview {
    private val lock = Any()
    fun seed(context: Context) = synchronized(lock) {
        if (!BuildConfig.DEMO) return@synchronized
        val settings = context.getSharedPreferences("preview-fixtures", Context.MODE_PRIVATE)
        if (settings.getBoolean("seeded", false)) return@synchronized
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
        check(settings.edit().putBoolean("seeded", true).commit())
    }
}
