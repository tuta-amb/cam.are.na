package lol.stag.camarena

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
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
    suspend fun finish(uri: Uri) = withContext(Dispatchers.IO) {
        val web = uri.scheme == "https" && uri.encodedAuthority == "tuta-amb.github.io" && uri.encodedPath == "/cam.are.na/oauth-callback"
        val fallback = uri.scheme == "cam.are.na" && uri.encodedAuthority == "oauth" && uri.path.isNullOrEmpty()
        if ((!web && !fallback) || uri.isOpaque || uri.fragment != null) return@withContext false
        val state = preferences.getString("state", null) ?: return@withContext false
        val expectedAge = System.currentTimeMillis() - preferences.getLong("started", 0)
        if (state != uri.getQueryParameters("state").singleOrNull() || expectedAge !in 0..600_000) return@withContext false
        val verifier = preferences.getString("verifier", null) ?: return@withContext false
        val code = uri.getQueryParameters("code").singleOrNull()?.takeIf { it.length in 1..2048 }
        if (!consumeState(state, verifier)) return@withContext false
        if (code == null) throw IOException("Sign-in was canceled")
        val form = mapOf("grant_type" to "authorization_code", "client_id" to CLIENT, "code" to code,
            "redirect_uri" to REDIRECT, "code_verifier" to verifier).entries.joinToString("&") { "${it.key}=${it.value.encoded()}" }
        val value = response("$API/oauth/token", "POST", mime = "application/x-www-form-urlencoded", data = form.encodeToByteArray()).body.getString("access_token")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val enc = Base64.getEncoder()
        check(preferences.edit().putString("session", enc.encodeToString(cipher.iv) + ":" + enc.encodeToString(cipher.doFinal(value.encodeToByteArray()))).commit())
        true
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

internal fun channelInput(input: String): String? {
    val text = input.trim()
    if (text.matches(Regex("[0-9]{1,18}"))) return text
    val url = runCatching { URI(if (text.startsWith("are.na/") || text.startsWith("www.are.na/")) "https://$text" else text) }.getOrNull() ?: return null
    if (url.scheme != "https" || url.host !in listOf("www.are.na", "are.na") || url.userInfo != null || url.port != -1) return null
    val parts = url.path.trim('/').split('/')
    return parts.lastOrNull()?.takeIf { parts.size == 2 && it.matches(Regex("[a-zA-Z0-9_-]{1,200}")) }
}

internal class HttpError(val status: Int, val retryAfter: Long?) : IOException("Request failed ($status)")
private data class Reply(val body: JSONObject, val left: Int?, val after: Long?)
private fun retrySeconds(value: String?) = value?.toLongOrNull() ?: value?.let {
    runCatching { (ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis() + 999) / 1000 }.getOrNull()
}
private fun response(url: String, method: String, token: String? = null, mime: String? = null, data: ByteArray? = null,
    stream: (() -> InputStream)? = null, size: Long = 0, progress: (Long) -> Unit = {}): Reply {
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
        val after = retrySeconds(c.getHeaderField("Retry-After"))
        if (code !in 200..299) throw HttpError(code, after)
        val body = if (stream != null) JSONObject() else c.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        return Reply(body, c.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull(), after)
    } finally { c.disconnect() }
}

internal data class Ticket(val url: String, val key: String, val mime: String) {
    val source get() = TEMP + key.split('/').joinToString("/") { it.encoded() }
}
internal data class Block(val id: Long, val state: String, val type: String)

internal class Arena(private val auth: Auth) {
    private val gate = Mutex()
    private var blockedUntil = 0L
    private val writeTimes = ArrayDeque<Long>()
    private var limit = 300
    private var minute = 30
    suspend fun request(path: String, data: JSONObject? = null, onWait: (Long) -> Unit = {}): JSONObject = gate.withLock {
        var tries = 0
        while (true) {
            val now = android.os.SystemClock.elapsedRealtime()
            while (writeTimes.firstOrNull()?.let { it <= now - 3_600_000 } == true) writeTimes.removeFirst()
            val writesThisMinute = writeTimes.count { it > now - 60_000 }
            val wait = maxOf(blockedUntil, if (data != null && writeTimes.size >= limit) writeTimes.first() + 3_600_000 else 0,
                if (data != null && writesThisMinute >= minute) writeTimes[writeTimes.size - writesThisMinute] + 60_000 else 0) - now
            if (wait > 0) { onWait(wait); delay(wait); onWait(0); continue }
            val token = auth.token() ?: throw HttpError(401, null)
            if (data != null) writeTimes.addLast(now)
            try {
                val reply = withContext(Dispatchers.IO) { response(API + path, if (data == null) "GET" else "POST", token,
                    mime = data?.let { "application/json" }, data = data?.toString()?.encodeToByteArray()) }
                if (reply.left == 0 && reply.after != null) blockedUntil = android.os.SystemClock.elapsedRealtime() + reply.after.coerceIn(1, 3600) * 1000
                return@withLock reply.body
            } catch (e: HttpError) {
                if (e.status != 429 || tries >= 8) throw e
                blockedUntil = android.os.SystemClock.elapsedRealtime() + (e.retryAfter ?: (2L shl tries)).coerceIn(1, 3600) * 1000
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
            page = next
        }
    }
    suspend fun channel(id: String): Channel = if (BuildConfig.DEMO) demoChannels().first { it.id.toString() == id || it.slug == id }
        else Channel.parse(request("/channels/${id.encoded()}"))
    private fun demoChannels() = listOf(Channel(101, "Field notes", "field-notes", "alex", 1204, "private"),
        Channel(102, "street", "street", "alex", 342, "public"), Channel(103, "film scans", "film-scans", "alex", 86, "closed"),
        Channel(104, "skies", "skies", "alex", 233, "public"))
    suspend fun presign(items: List<Media>, onWait: (Long) -> Unit): List<Ticket> {
        if (BuildConfig.DEMO) return items.map { Ticket("", "fixture", it.uploadMime) }
        val files = JSONArray(items.map { JSONObject().put("filename", it.uploadName).put("content_type", it.uploadMime) })
        val list = request("/uploads/presign", JSONObject().put("files", files), onWait).getJSONArray("files")
        if (list.length() != items.size) throw IOException("Upload could not start")
        return (0 until list.length()).map { i -> list.getJSONObject(i).let { Ticket(it.getString("upload_url"), it.getString("key"), it.getString("content_type")) } }
    }
    suspend fun put(ticket: Ticket, size: Long, read: () -> InputStream, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        if (BuildConfig.DEMO) {
            val data = read().use { it.readBytes() }
            check(data.size.toLong() == size)
            repeat(30) { i -> delay(200); progress(size * (i + 1) / 30) }
            return@withContext
        }
        val u = URI(ticket.url)
        check(u.scheme == "https" && u.userInfo == null && u.port == -1 &&
            (u.host == "s3.amazonaws.com" || u.host.matches(Regex("(?:arena_images-temp\\.)?s3[.-][a-z0-9-]+\\.amazonaws\\.com")) || u.host == "arena_images-temp.s3.amazonaws.com"))
        response(ticket.url, "PUT", mime = ticket.mime, stream = read, size = size, progress = progress)
        Unit
    }
    private fun block(o: JSONObject) = Block(o.getLong("id"), o.getString("state"), o.getString("type"))
    suspend fun create(item: Media, channel: Channel, source: String, onWait: (Long) -> Unit): Block = if (BuildConfig.DEMO) Block(item.id, "available", if (item.video) "Attachment" else "Image") else block(request("/blocks", JSONObject()
        .put("value", source).put("title", item.title).put("description", item.description())
        .put("metadata", JSONObject().put("relative_path", item.path))
        .put("channels", JSONArray().put(JSONObject().put("id", channel.id))), onWait))
    suspend fun block(id: Long, onWait: (Long) -> Unit) = block(request("/blocks/$id", onWait = onWait))
}
