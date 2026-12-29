package lol.stag.camarena

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val CLIENT = "UUIL1sSBPh5kfcllReCefJVo5x7IuxNFSu8FUxMiuOo"
private const val REDIRECT = "https://tuta-amb.github.io/cam.are.na/oauth-callback"
private const val API = "https://api.are.na/v3"
private const val TEMP = "https://s3.amazonaws.com/arena_images-temp/"
private fun String.encoded() = URLEncoder.encode(this, "UTF-8").replace("+", "%20")
internal fun JSONObject.stringOrNull(key: String) = optString(key).takeIf { !isNull(key) && it.isNotBlank() }

internal fun isCallbackRoute(scheme: String?, host: String?, path: String?, opaque: Boolean, hasFragment: Boolean) =
    !opaque && !hasFragment && ((scheme == "https" && host == "tuta-amb.github.io" && path == "/cam.are.na/oauth-callback") ||
        (scheme == "cam.are.na" && host == "oauth" && path.isNullOrEmpty()))

internal enum class AuthResult { SUCCESS, IGNORED, EXPIRED, CANCELED, ERROR }

internal class Auth(context: Context) {
    private val preferences = context.getSharedPreferences("sign-in", Context.MODE_PRIVATE)
    private fun random() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("arena-session", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("arena-session", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun token(): String? = runCatching {
        val parts = preferences.getString("session", null)?.split(":", limit = 2) ?: return null
        val decoder = Base64.getDecoder()
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, decoder.decode(parts[0])))
        }.doFinal(decoder.decode(parts[1])).decodeToString()
    }.getOrNull()
    fun clear() { preferences.edit().clear().apply() }
    @Synchronized fun start(): Uri {
        val state = random()
        val verifier = random()
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
        check(preferences.edit().putString("state", state).putString("verifier", verifier)
            .putLong("started", System.currentTimeMillis()).commit())
        return Uri.parse("https://www.are.na/oauth/authorize").buildUpon()
            .appendQueryParameter("client_id", CLIENT).appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("response_type", "code").appendQueryParameter("scope", "write")
            .appendQueryParameter("state", state).appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256").build()
    }
    @Synchronized private fun consumeState(state: String, verifier: String): Boolean {
        if (preferences.getString("state", null) != state || preferences.getString("verifier", null) != verifier) return false
        return preferences.edit().remove("state").remove("verifier").remove("started").commit()
    }
    @Synchronized fun cancelStart() { preferences.edit().remove("state").remove("verifier").remove("started").apply() }
    suspend fun finish(uri: Uri) = withContext(Dispatchers.IO) {
        if (!isCallbackRoute(uri.scheme, uri.encodedAuthority, uri.encodedPath, uri.isOpaque, uri.fragment != null)) return@withContext AuthResult.IGNORED
        val state = preferences.getString("state", null) ?: return@withContext AuthResult.IGNORED
        val expectedAge = System.currentTimeMillis() - preferences.getLong("started", 0)
        if (state != uri.getQueryParameters("state").singleOrNull()) return@withContext AuthResult.IGNORED
        val verifier = preferences.getString("verifier", null) ?: return@withContext AuthResult.IGNORED
        val code = uri.getQueryParameters("code").singleOrNull()?.takeIf { it.length in 1..2048 }
        if (!consumeState(state, verifier)) return@withContext AuthResult.IGNORED
        if (expectedAge !in 0..600_000) return@withContext AuthResult.EXPIRED
        if (uri.getQueryParameters("error").isNotEmpty()) return@withContext if (uri.getQueryParameter("error") == "access_denied") AuthResult.CANCELED else AuthResult.ERROR
        if (code == null) return@withContext AuthResult.ERROR
        val form = mapOf("grant_type" to "authorization_code", "client_id" to CLIENT, "code" to code,
            "redirect_uri" to REDIRECT, "code_verifier" to verifier).entries.joinToString("&") { "${it.key}=${it.value.encoded()}" }
        val value = response("$API/oauth/token", "POST", mime = "application/x-www-form-urlencoded", data = form.encodeToByteArray()).body.getString("access_token")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val enc = Base64.getEncoder()
        check(preferences.edit().putString("session", enc.encodeToString(cipher.iv) + ":" + enc.encodeToString(cipher.doFinal(value.encodeToByteArray()))).commit())
        AuthResult.SUCCESS
    }
}

internal data class Profile(val id: Long, val name: String, val slug: String, val username: String?, val avatar: String?)
internal data class Channel(val id: Long, val title: String, val slug: String, val owner: String, val count: Int, val visibility: String) {
    val url get() = "https://www.are.na/${owner.encoded()}/${slug.encoded()}"
    fun json() = JSONObject().put("id", id).put("title", title).put("slug", slug).put("owner", owner).put("count", count).put("visibility", visibility)
    companion object {
        fun restore(o: JSONObject) = Channel(o.getLong("id"), o.getString("title"), o.getString("slug"), o.getString("owner"), o.getInt("count"), o.getString("visibility"))
        fun parse(o: JSONObject) = Channel(o.getLong("id"), o.getString("title"), o.getString("slug"),
            o.getJSONObject("owner").getString("slug"), o.getJSONObject("counts").getInt("contents"), o.getString("visibility"))
    }
}

private val channelPart = Regex("[a-zA-Z0-9_-]{1,200}")
private fun urlChannelParts(input: String): List<String> {
    val text = input.trim()
    val url = runCatching { URI(if (text.startsWith("are.na/") || text.startsWith("www.are.na/")) "https://$text" else text) }.getOrNull() ?: return emptyList()
    if (url.scheme != "https" || url.host !in listOf("www.are.na", "are.na") || url.userInfo != null || url.port != -1) return emptyList()
    return url.path.trim('/').split('/').takeIf { it.size == 2 && it.all(channelPart::matches) }.orEmpty()
}
internal fun channelInput(input: String): String? = input.trim().takeIf { it.matches(Regex("[0-9]{1,18}")) } ?: urlChannelParts(input).getOrNull(1)
internal fun channelOwner(input: String): String? = urlChannelParts(input).firstOrNull()

internal data class Budget(val bucket: String?, val remaining: Int?, val reset: Long?, val cost: Int?)
internal class HttpError(val status: Int, val retryAfter: Long?, val budget: Budget? = null, val storage: Boolean = false, val missingBlock: Boolean = false) : IOException("Request failed ($status)")
private data class Reply(val body: JSONObject, val budget: Budget, val sendMs: Long = 0)
private fun retrySeconds(value: String?) = value?.toLongOrNull() ?: value?.let {
    runCatching { (ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis() + 999) / 1000 }.getOrNull()
}
private fun response(url: String, method: String, token: String? = null, mime: String? = null, data: ByteArray? = null,
    stream: (() -> InputStream)? = null, size: Long = 0, progress: (Long) -> Unit = {}): Reply {
    var sendingSince = 0L
    val c = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        instanceFollowRedirects = false
        connectTimeout = 20_000
        readTimeout = 40_000
        token?.let { setRequestProperty("Authorization", "Bearer $it") }
        mime?.let { setRequestProperty("Content-Type", it) }
    }
    try {
        if (data != null || stream != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(data?.size?.toLong() ?: size)
            // Open the local stream before sending request headers.
            if (data != null) c.outputStream.use { it.write(data) }
            else checkNotNull(stream).invoke().use { input ->
                c.outputStream.use { out ->
                    sendingSince = System.nanoTime()  // connected; bytes start now
                    val buf = ByteArray(65_536)
                    var sent = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("Upload stopped")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        progress(sent)
                    }
                }
            }
        }
        val code = c.responseCode
        val sendMs = if (stream == null) 0L else ((System.nanoTime() - sendingSince) / 1_000_000).coerceAtLeast(1)
        val after = retrySeconds(c.getHeaderField("Retry-After"))
        val budget = Budget(c.getHeaderField("X-RateLimit-Bucket"), c.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull(),
            c.getHeaderField("X-RateLimit-Reset")?.toLongOrNull(), c.getHeaderField("X-RateLimit-Cost")?.toIntOrNull())
        if (code !in 200..299) throw HttpError(code, after, budget, storage = stream != null)
        val body = if (stream != null) JSONObject() else c.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        return Reply(body, budget, sendMs)
    } finally { c.disconnect() }
}

internal data class Ticket(val url: String, val key: String, val mime: String) {
    val source get() = TEMP + key.split('/').joinToString("/") { it.encoded() }
}
internal data class Block(val id: Long, val state: String, val type: String, val original: String? = null, val hasCover: Boolean = false, val description: String? = null)
internal fun parseBlock(o: JSONObject): Block {
    val type = o.getString("type")
    val image = o.optJSONObject("image")
    val original = when (type) {
        "Image" -> image?.stringOrNull("src")
        "Attachment" -> o.optJSONObject("attachment")?.stringOrNull("url")
        else -> null
    }
    val hasCover = image?.stringOrNull("src") != null || image?.optJSONObject("medium")?.stringOrNull("src") != null
    return Block(o.getLong("id"), o.getString("state"), type, original, hasCover, o.optJSONObject("description")?.stringOrNull("markdown"))
}

internal class Arena(private val auth: Auth, private val previewCache: File) {
    private val previewUnavailable = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val readGate = Mutex()
    private val writeGate = Mutex()
    private val blocked = mutableMapOf<String, Long>()
    private val writeTimes = ArrayDeque<Pair<Long, Int>>()
    @Volatile private var limit = 300
    @Volatile private var minute = 30
    private fun now() = android.os.SystemClock.elapsedRealtime()
    private fun waitForReset(budget: Budget?) = budget?.reset?.let { (it * 1000 - System.currentTimeMillis()).coerceIn(0L, 3_600_000L) }
    private fun pause(bucket: String, until: Long) = synchronized(blocked) { blocked[bucket] = maxOf(blocked[bucket] ?: 0, until) }
    suspend fun request(path: String, data: JSONObject? = null, onWait: (Long) -> Unit = {}, units: Int = 1,
        beforePost: () -> Unit = {}, refused: () -> Unit = {}, method: String = if (data == null) "GET" else "POST"): JSONObject =
        (if (data == null) readGate else writeGate).withLock {
        val write = data != null
        val buckets = if (write) listOf("write-minute", "write-hour") else listOf("read-minute")
        var tries = 0
        fun localUntil(window: Long, allowance: Int, at: Long): Long {
            var used = writeTimes.filter { it.first > at - window }.sumOf { it.second }
            if (used + units <= allowance) return 0
            for ((time, count) in writeTimes) if (time > at - window) {
                used -= count
                if (used + units <= allowance) return time + window
            }
            return at + window
        }
        while (true) {
            val at = now()
            if (write) while (writeTimes.firstOrNull()?.first?.let { it <= at - 3_600_000 } == true) writeTimes.removeFirst()
            val remote = synchronized(blocked) { buckets.maxOf { blocked[it] ?: 0 } }
            val wait = maxOf(remote, if (write) localUntil(60_000, minute, at) else 0,
                if (write) localUntil(3_600_000, limit, at) else 0) - at
            if (wait > 0) { onWait(wait); delay(wait); onWait(0); continue }
            val token = auth.token() ?: throw HttpError(401, null)
            if (write) writeTimes.addLast(at to units)
            try {
                val reply = withContext(Dispatchers.IO) {
                    val body = data?.toString()?.encodeToByteArray()
                    currentCoroutineContext().ensureActive()
                    if (write) beforePost()
                    try {
                        response(API + path, method, token,
                            mime = data?.let { "application/json" }, data = body)
                    } catch (e: HttpError) {
                        if (write && e.status in setOf(400, 401, 403, 404, 422, 429)) refused()
                        throw e
                    }
                }
                if (write && reply.budget.cost != null) { writeTimes.removeLast(); writeTimes.addLast(at to reply.budget.cost) }
                if (reply.budget.remaining == 0) pause(reply.budget.bucket?.takeIf { it in buckets } ?: buckets.first(), now() + (waitForReset(reply.budget) ?: 1000))
                return@withLock reply.body
            } catch (e: HttpError) {
                if (e.status != 429) throw e
                val ms = e.retryAfter?.coerceIn(1, 3600)?.times(1000) ?: waitForReset(e.budget) ?: ((2L shl tries) * 1000)
                pause(e.budget?.bucket?.takeIf { it in buckets } ?: buckets.first(), now() + ms.coerceAtLeast(1000))
                if (write) writeTimes.removeLast()
                if (tries >= 3) throw e
                tries++
            }
        }
        @Suppress("UNREACHABLE_CODE") error("Unreachable")
    }
    suspend fun me(): Profile = if (BuildConfig.DEMO) Profile(42, "Alex", "alex", "alex", null) else request("/me").let { o ->
        when (o.optString("tier")) { "supporter" -> { limit = 3000; minute = 120 }; "premium" -> { limit = 1500; minute = 60 }; else -> { limit = 300; minute = 30 } }
        val avatar = o.optJSONObject("avatar")
        Profile(o.getLong("id"), o.getString("name"), o.getString("slug"), o.stringOrNull("username"),
            if (avatar == null) o.stringOrNull("avatar") else avatar.stringOrNull("thumb") ?: avatar.stringOrNull("src"))
    }
    suspend fun channels(id: Long, emit: (List<Channel>) -> Unit) {
        if (BuildConfig.DEMO) { emit(demoChannels()); return }
        var page = 1
        while (page in 1..100) {
            val o = request("/users/$id/contents?type=Channel&per=100&page=$page")
            val data = o.getJSONArray("data")
            emit((0 until data.length()).map { Channel.parse(data.getJSONObject(it)) })
            val next = o.optJSONObject("meta")?.optInt("next_page") ?: 0
            if (next <= page) break
            delay(300)
            page = next
        }
    }
    suspend fun channel(id: String): Channel = if (BuildConfig.DEMO) demoChannels().first { it.id.toString() == id || it.slug == id }
        else Channel.parse(request("/channels/${id.encoded()}"))
    private fun demoChannels() = listOf(Channel(101, "Field notes", "field-notes", "alex", 1204, "private"),
        Channel(102, "street", "street", "alex", 342, "public"), Channel(103, "film scans", "film-scans", "alex", 86, "closed"),
        Channel(104, "skies", "skies", "alex", 233, "public"))
    suspend fun presign(id: Long, name: String, mime: String, onWait: (Long) -> Unit, cover: Boolean = false): Ticket {
        if (BuildConfig.DEMO) return Ticket("", "cam-fixture-$id" + if (cover) "-cover" else "", mime)
        val files = JSONArray().put(JSONObject().put("filename", name).put("content_type", mime))
        val list = request("/uploads/presign", JSONObject().put("files", files), onWait, units = 1).getJSONArray("files")
        if (list.length() != 1) throw IOException("Upload could not start")
        return list.getJSONObject(0).let { Ticket(it.getString("upload_url"), it.getString("key"), it.getString("content_type")) }
    }
    /** Returns the milliseconds spent sending the file, without connection setup. */
    suspend fun put(ticket: Ticket, size: Long, read: () -> InputStream, progress: (Long) -> Unit): Long = withContext(Dispatchers.IO) {
        if (BuildConfig.DEMO) {
            val stored = File(previewCache, ticket.key)
            stored.outputStream().use { file -> read().use { check(it.copyTo(file) == size) } }
            repeat(30) { i -> delay(200); progress(size * (i + 1) / 30) }
            return@withContext 6000L
        }
        val u = URI(ticket.url)
        check(u.scheme == "https" && u.userInfo == null && u.port == -1 &&
            (u.host == "s3.amazonaws.com" || u.host.matches(Regex("(?:arena_images-temp\\.)?s3[.-][a-z0-9-]+\\.amazonaws\\.com")) || u.host == "arena_images-temp.s3.amazonaws.com"))
        response(ticket.url, "PUT", mime = ticket.mime, stream = read, size = size, progress = progress).sendMs
    }
    suspend fun create(item: Media, channel: Channel, source: String, marker: String, onWait: (Long) -> Unit,
        beforePost: () -> Unit, refused: () -> Unit, cover: String? = null): Block =
        if (BuildConfig.DEMO) {
            beforePost()
            if (item.name == "PXL_20261209_170208114.jpg") previewUnavailable.add(item.id)
            Block(item.id, "available", if (item.video || cover != null) "Attachment" else "Image", hasCover = cover != null)
        } else parseBlock(request("/blocks", JSONObject()
        .put("value", source).put("title", item.title).put("description", item.description()).apply { if (cover != null) put("cover_url", cover) }
        .put("metadata", JSONObject().put("relative_path", item.path).put("cam_upload_id", marker))
        .put("channels", JSONArray().put(JSONObject().put("id", channel.id))), onWait, beforePost = beforePost, refused = refused))
    suspend fun addOriginalDownload(block: Block, media: Media, open: () -> InputStream, onWait: (Long) -> Unit) {
        val wrapped = media.wrapped
        var direct = media.direct
        if (BuildConfig.DEMO || (wrapped == null && direct == null)) return
        val type = if (wrapped != null) "Attachment" else "Image"
        if (block.type != type) return // native blocks created before wrapping keep their original description
        val src = checkNotNull(block.original)
        var name = media.name
        if (direct == DirectImage.TIFF && withContext(Dispatchers.IO) { open().use(::hasDngTag) }) {
            direct = DirectImage.DNG
            name = name.substringBeforeLast('.') + ".dng"
        }
        val note = if (wrapped != null) originalDownloadLink(src, wrapped, media.name, media.bytes)
            else directImageNote(src, checkNotNull(direct), name)
        val lines = note.lines().filter { it.isNotEmpty() }
        val current = block(block.id, onWait)
        check(current.state == "available" && current.type == type && current.original == src)
        val description = current.description.orEmpty().trimEnd()
        if (description.lines().containsAll(lines)) return // a timed-out response may already have saved it
        check(!description.contains("https://tuta-amb.github.io/cam.are.na/unepub.html?")) { "The block already has a different original download link" }
        val updated = if (description.isEmpty()) note else "$description\n\n$note"
        val saved = parseBlock(request("/blocks/${block.id}", JSONObject().put("description", updated), onWait, method = "PUT"))
        check(saved.id == block.id && saved.description?.lines()?.containsAll(lines) == true) { "Are.na did not save the original download link" }
    }
    suspend fun block(id: Long, onWait: (Long) -> Unit) = try {
        if (BuildConfig.DEMO) Block(id, "available", "Image") else parseBlock(request("/blocks/$id", onWait = onWait))
    } catch (e: HttpError) { if (e.status != 404) throw e else throw HttpError(404, null, missingBlock = true) }
    private suspend fun find(path: String, maxPages: Int, wait: (Long) -> Unit, match: (JSONObject) -> Boolean): JSONObject? {
        for (page in 1..maxPages) {
            if (page > 1) delay(300)
            val separator = if ('?' in path) "&" else "?"
            val o = request("$path${separator}per=100&page=$page", onWait = wait)
            val data = o.getJSONArray("data")
            for (i in 0 until data.length()) data.getJSONObject(i).let { if (match(it)) return it }
            if ((o.optJSONObject("meta")?.optInt("next_page") ?: 0) <= page) break
        }
        return null  // Absence in this window is never permission to create a duplicate.
    }
    suspend fun findUpload(channel: Long, owner: Long, marker: String, wait: (Long) -> Unit): Block? {
        if (BuildConfig.DEMO || marker.isBlank()) return null
        return find("/channels/$channel/contents?sort=created_at_desc&user_id=$owner", 3, wait) {
            it.optJSONObject("metadata")?.optString("cam_upload_id") == marker && it.optJSONObject("user")?.optLong("id") == owner
        }?.let { block(it.getLong("id"), wait) }
    }
    suspend fun connected(block: Long, channel: Long, wait: (Long) -> Unit): Boolean = BuildConfig.DEMO ||
        find("/blocks/$block/connections", 3, wait) { it.optLong("id") == channel } != null
    suspend fun sameOriginal(block: Block, size: Long, local: () -> InputStream, strictNetwork: Boolean = false, wrapped: WrappedImage? = null, matroska: Boolean = false, onProgress: (Long) -> Unit = {}): Boolean = withContext(Dispatchers.IO) {
        var lastProgress = now() - 200
        val progress: (Long) -> Unit = { seen ->
            if (seen == size || now() - lastProgress >= 150) { lastProgress = now(); onProgress(seen) }
        }
        if (BuildConfig.DEMO) {
            if (previewUnavailable.remove(block.id)) return@withContext false
            delay(4600)
            val stored = File(previewCache, "cam-fixture-${block.id}")
            if (wrapped != null) return@withContext stored.isFile && epubOriginalMatches(stored, wrapped, size, local, progress)
            return@withContext stored.isFile && stored.inputStream().use { remote ->
                local().use { source -> originalsMatch(source, remote, size, onProgress) }
            }
        }
        val url = block.original ?: return@withContext false
        try {
            val uri = URI(url)
            // Never treat a thumbnail, arbitrary URL, redirected URL or temporary upload as an original.
            val hosts = setOf("attachments.are.na", "images.are.na", "d2w9rnfcy7mm78.cloudfront.net", "d1v7jayx2s9clc.cloudfront.net")
            if (uri.scheme != "https" || uri.host !in hosts || uri.userInfo != null || uri.port != -1) return@withContext false
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 20_000
                setRequestProperty("Accept-Encoding", "identity")
            }
            try {
                val status = c.responseCode
                if (strictNetwork && (status >= 500 || status == 408 || status == 429)) throw IOException("Original unavailable")
                if (status != 200) return@withContext false
                val length = c.contentLengthLong
                if (matroska) {
                    // The stored file is an MP4 copy: it must hold every frame and chapter of the MKV.
                    val bound = size + size / 8 + (8L shl 20)
                    if (block.type != "Attachment" || length > bound) return@withContext false
                    val file = File.createTempFile("cam-check-", ".mp4", previewCache)
                    try {
                        val complete = c.inputStream.buffered().use { remote -> copyBounded(remote, file, bound) { n -> progress(n.coerceIn(0L, size - 1)) } }
                        // The MKV is read as a file so that large ones are not held in memory.
                        val copy = File.createTempFile("cam-check-", ".mkv", previewCache)
                        val matches = try {
                            complete && local().use { source -> copyBounded(source, copy, size + 1) {} } && copy.length() == size &&
                                RandomAccessFile(copy, "r").use { a -> RandomAccessFile(file, "r").use { b ->
                                    runCatching { checkSameContents(readMkv(a.channel), readMp4(b.channel)) }.isSuccess } }
                        } finally { copy.delete() }
                        if (matches) progress(size)
                        matches
                    } finally { file.delete() }
                } else if (wrapped != null && block.type == "Attachment") {
                    if (!block.hasCover || size <= 0 || length > size + EPUB_OVERHEAD_LIMIT) return@withContext false
                    val file = File.createTempFile("cam-check-", ".epub", previewCache)
                    try {
                        val complete = c.inputStream.buffered().use { remote ->
                            copyBounded(remote, file, size + EPUB_OVERHEAD_LIMIT) { n ->
                                progress((n - wrapped.payloadOffset).coerceIn(0L, size - 1))
                            }
                        }
                        val matches = complete && epubOriginalMatches(file, wrapped, size, local)
                        if (matches) progress(size)
                        matches
                    } finally { file.delete() }
                } else {
                    // Old in-progress batches may still have a native Are.na image. It is safe only if exact.
                    if (length >= 0 && length != size) return@withContext false
                    c.inputStream.buffered().use { remote -> local().buffered().use { originalsMatch(it, remote, size, progress) } }
                }
            } finally { c.disconnect() }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException || strictNetwork) throw e; false }
    }
}

internal suspend fun originalsMatch(local: InputStream, remote: InputStream, size: Long, progress: (Long) -> Unit = {}): Boolean {
    if (size < 0) return false
    val left = ByteArray(65_536)
    val right = ByteArray(left.size)
    var seen = 0L
    while (seen < size) {
        currentCoroutineContext().ensureActive()
        val count = minOf(left.size.toLong(), size - seen).toInt()
        fun fill(stream: InputStream, buf: ByteArray): Boolean {
            var n = 0
            while (n < count) {
                val got = stream.read(buf, n, count - n)
                if (got <= 0) return false
                n += got
            }
            return true
        }
        if (!fill(local, left) || !fill(remote, right) || (0 until count).any { left[it] != right[it] }) return false
        seen += count
        if (seen < size) progress(seen)
    }
    if (local.read() != -1 || remote.read() != -1) return false
    progress(seen)
    return true
}
