package lol.stag.camarena

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/** Only the path history is portable. Never accept backup data as removal evidence. */
internal object HistoryBackup {
    private const val MAX_BYTES = 32 * 1024 * 1024
    private const val MAX_PATHS = 200_000
    private const val FORMAT = "cam.are.na.uploaded-paths"
    private fun valid(path: String) = path.length in 3..2048 && '/' in path && '\u0000' !in path &&
        path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    fun read(source: InputStream): Set<String> {
        val raw = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            require(raw.size() + count <= MAX_BYTES) { "History file is too large" }
            if (count > 0) raw.write(buffer, 0, count)
        }
        val data = JSONObject(raw.toByteArray().decodeToString(throwOnInvalidSequence = true))
        require(data.opt("format") == FORMAT && data.opt("version") == 1) { "Unsupported history file" }
        val paths = data.getJSONArray("paths")
        require(paths.length() <= MAX_PATHS) { "Too many paths" }
        return buildSet {
            for (i in 0 until paths.length()) {
                val path = paths.get(i) as? String ?: error("Invalid path")
                require(valid(path)) { "Invalid path" }
                add(path)
            }
        }
    }
    fun write(paths: Set<String>): ByteArray {
        require(paths.size <= MAX_PATHS && paths.all(::valid))
        return JSONObject().put("format", FORMAT).put("version", 1).put("paths", JSONArray(paths.sorted()))
            .toString().encodeToByteArray().also { require(it.size <= MAX_BYTES) }
    }
}
