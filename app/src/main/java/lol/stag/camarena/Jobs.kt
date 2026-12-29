package lol.stag.camarena

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.MediaStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

internal enum class Status { QUEUED, BIG, FAILED, SENT, UNKNOWN, RETRY_ALLOWED, UNSUPPORTED }
internal data class Entry(val media: Media, val status: Status, val block: Long = 0, val creating: Boolean = false, val removed: Boolean = false, val marker: String = "", val verified: Boolean = false, val sendMs: Long = 0)
/** Bytes per second over file transfers only; null when none was timed. */
internal fun averageSendSpeed(entries: List<Entry>): Double? {
    val timed = entries.filter { it.status == Status.SENT && it.sendMs > 0 }
    return if (timed.isEmpty()) null else timed.sumOf { it.media.bytes } * 1000.0 / timed.sumOf { it.sendMs }
}
internal val Entry.needsCheck get() = !removed && (status == Status.UNKNOWN || (status == Status.SENT && block > 0 && !verified))
internal data class Batch(val account: Long, val channel: Channel, val started: Long, val elapsed: Long = 0, val running: Boolean = false)
internal data class Unconfirmed(val channel: Long, val marker: String)
internal data class RetryCandidate(val media: Media, val record: Unconfirmed)
internal data class CheckResult(val retryable: List<RetryCandidate>, val unable: Boolean, val found: Int)
internal data class Removal(val batch: Long, val permanent: Boolean, val total: Int, val done: Int, val skipped: Int, val inflight: Boolean, val request: String = "")
internal data class Transfer(val id: Long = -1, val bytes: Long = 0, val speed: Double = 0.0, val waiting: Boolean = false, val finishing: Boolean = false, val checking: Boolean = false)

internal class JobDb(context: Context, name: String = "library.sqlite") : SQLiteOpenHelper(context, name, null, 7) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE uploads (account INTEGER NOT NULL, path TEXT NOT NULL, verified INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(account,path))")
        db.execSQL("CREATE TABLE batch (account INTEGER NOT NULL, channel TEXT NOT NULL, started INTEGER NOT NULL, elapsed INTEGER NOT NULL, running INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE queue (id INTEGER PRIMARY KEY, uri TEXT NOT NULL, folder TEXT NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, bytes INTEGER NOT NULL, taken INTEGER NOT NULL, modified INTEGER NOT NULL, status TEXT NOT NULL, block INTEGER NOT NULL DEFAULT 0, creating INTEGER NOT NULL DEFAULT 0, removed INTEGER NOT NULL DEFAULT 0, marker TEXT NOT NULL DEFAULT '', verified INTEGER NOT NULL DEFAULT 0, generation INTEGER NOT NULL DEFAULT 0, volume_version TEXT NOT NULL DEFAULT '', generation_added INTEGER NOT NULL DEFAULT 0, send_ms INTEGER NOT NULL DEFAULT 0)")
        createRemoval(db)
    }
    private fun createRemoval(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE ambiguity (account INTEGER NOT NULL, path TEXT NOT NULL, channel INTEGER NOT NULL, marker TEXT NOT NULL, PRIMARY KEY(account,path))")
        db.execSQL("CREATE TABLE removal (batch INTEGER NOT NULL, permanent INTEGER NOT NULL, total INTEGER NOT NULL, done INTEGER NOT NULL, skipped INTEGER NOT NULL, request TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE remove_items (id INTEGER PRIMARY KEY, inflight INTEGER NOT NULL DEFAULT 0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE queue ADD COLUMN marker TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE queue ADD COLUMN verified INTEGER NOT NULL DEFAULT 0")
            createRemoval(db)
        }
        if (oldVersion < 3) db.execSQL("ALTER TABLE queue ADD COLUMN generation INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE queue ADD COLUMN volume_version TEXT NOT NULL DEFAULT ''")
            db.execSQL("UPDATE queue SET verified=0 WHERE volume_version=''")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE queue ADD COLUMN generation_added INTEGER NOT NULL DEFAULT 0")
            if (oldVersion >= 2) db.execSQL("ALTER TABLE removal ADD COLUMN request TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 6) db.execSQL("ALTER TABLE queue ADD COLUMN send_ms INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE uploads ADD COLUMN verified INTEGER NOT NULL DEFAULT 1")
            // Old history had no provenance. Keep all rows, but stop hiding the identifiable unverified uploads.
            // Earlier batches are gone and cannot be separated from explicit imports or verified uploads.
            db.execSQL("""UPDATE uploads SET verified=0 WHERE EXISTS (
                SELECT 1 FROM batch b JOIN queue q ON rtrim(q.folder, '/') || '/' || q.name = uploads.path
                WHERE b.account=uploads.account AND q.status='SENT' AND q.verified=0 AND q.block>0 AND q.marker<>'' AND q.removed=0)""")
        }
    }
    private fun SQLiteDatabase.count(sql: String, vararg args: String) = rawQuery(sql, args).use { c -> c.moveToFirst(); c.getInt(0) }
    fun removal(): Removal? = readableDatabase.rawQuery("SELECT * FROM removal", null).use { c ->
        if (!c.moveToFirst()) null else Removal(c.getLong(0), c.getInt(1) != 0, c.getInt(2), c.getInt(3), c.getInt(4),
            readableDatabase.count("SELECT COUNT(*) FROM remove_items WHERE inflight=1") != 0, c.getString(5))
    }
    fun startRemoval(batch: Long, permanent: Boolean, ids: List<Long>) = tx { db ->
        check(db.count("SELECT COUNT(*) FROM batch WHERE started=? AND running=0", "$batch") == 1)
        check(db.count("SELECT COUNT(*) FROM removal") == 0)
        db.execSQL("INSERT INTO removal (batch, permanent, total, done, skipped) VALUES (?,?,?,0,0)", arrayOf<Any>(batch, if (permanent) 1 else 0, ids.size))
        ids.forEach { db.execSQL("INSERT INTO remove_items (id) VALUES (?)", arrayOf(it)) }
    }
    fun pendingRemoval(): List<Entry> = readableDatabase.rawQuery(
        "SELECT q.* FROM queue q JOIN remove_items r ON q.id=r.id ORDER BY q.id", null).use { c ->
        buildList { while (c.moveToNext()) add(c.entry()) }
    }
    fun removeChunk(inflight: Boolean): List<Entry> = readableDatabase.rawQuery(
        "SELECT q.* FROM queue q JOIN remove_items r ON q.id=r.id WHERE r.inflight=? ORDER BY q.id LIMIT 1000", arrayOf(if (inflight) "1" else "0")).use { c ->
        buildList { while (c.moveToNext()) add(c.entry()) }
    }
    fun launchRemoval(batch: Long, valid: List<Long>, missing: List<Long>, request: String = "") = tx { db ->
        check(db.count("SELECT COUNT(*) FROM removal WHERE batch=?", "$batch") == 1)
        valid.forEach { db.execSQL("UPDATE remove_items SET inflight=1 WHERE id=?", arrayOf(it)) }
        missing.forEach { db.execSQL("DELETE FROM remove_items WHERE id=?", arrayOf(it)) }
        db.execSQL("UPDATE removal SET skipped=skipped+?, request=?", arrayOf<Any>(missing.size, request))
    }
    fun concludeChunk(batch: Long, removed: List<Long>, request: String = "") = tx { db ->
        if (db.count("SELECT COUNT(*) FROM removal WHERE batch=? AND request=?", "$batch", request) != 1) return@tx
        val n = db.count("SELECT COUNT(*) FROM remove_items WHERE inflight=1")
        removed.forEach { db.execSQL("UPDATE queue SET removed=1 WHERE id=? AND id IN (SELECT id FROM remove_items WHERE inflight=1)", arrayOf(it)) }
        db.execSQL("UPDATE removal SET done=done+?, skipped=skipped+?, request=''", arrayOf(removed.size, n - removed.size))
        db.execSQL("DELETE FROM remove_items WHERE inflight=1")
    }
    fun recoverRemoval(batch: Long, request: String, completed: List<Long>): Boolean {
        var recovered = false
        tx { db ->
            if (db.count("SELECT COUNT(*) FROM removal WHERE batch=? AND request=?", "$batch", request) != 1) return@tx
            completed.forEach {
                db.execSQL("UPDATE queue SET removed=1 WHERE id=? AND id IN (SELECT id FROM remove_items WHERE inflight=1)", arrayOf(it))
            }
            db.delete("remove_items", null, null)
            db.delete("removal", null, null)
            recovered = true
        }
        return recovered
    }
    fun finishRemoval(batch: Long) = tx { db ->
        if (db.count("SELECT COUNT(*) FROM removal WHERE batch=?", "$batch") != 0) {
            db.delete("remove_items", null, null); db.delete("removal", null, null)
        }
    }
    fun paths(account: Long): Set<String> = readableDatabase.query("uploads", arrayOf("path"), "account=? AND verified=1", arrayOf("$account"), null, null, null).use { c ->
        buildSet { while (c.moveToNext()) add(c.getString(0)) }
    }
    private inline fun tx(op: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try { op(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun importPaths(account: Long, paths: Set<String>): Int {
        var added = 0
        tx { db ->
            db.compileStatement("INSERT OR REPLACE INTO uploads (account,path,verified) VALUES (?,?,1)").use { insert ->
                val known = this.paths(account)
                for (path in paths) if (path !in known) {
                    insert.bindLong(1, account); insert.bindString(2, path)
                    if (insert.executeInsert() != -1L) added++
                }
            }
        }
        return added
    }
    fun newBatch(account: Long, channel: Channel, items: List<Media>) = tx { db ->
        check(db.count("SELECT COUNT(*) FROM batch WHERE running=1") == 0 && db.count("SELECT COUNT(*) FROM removal") == 0) { "Resume the previous batch first" }
        for (m in items.filterNot { it.tooLarge }) check(db.count("SELECT COUNT(*) FROM ambiguity WHERE account=? AND path=?", "$account", m.path) == 0) { "Check the earlier upload for ${m.name}" }
        db.delete("batch", null, null); db.delete("queue", null, null)
        db.execSQL("INSERT INTO batch VALUES (?, ?, ?, 0, 1)", arrayOf<Any>(account, channel.json().toString(), System.currentTimeMillis()))
        for (m in items.distinctBy { it.id }) db.execSQL("INSERT INTO queue (id, uri, folder, name, mime, bytes, taken, modified, status, generation, volume_version, generation_added) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any>(m.id, m.uri, m.directory, m.name, m.mime, m.bytes, m.taken, m.modified, if (m.tooLarge) Status.BIG.name else Status.QUEUED.name, m.generation, m.volumeVersion, m.addedGeneration))
    }
    fun retry() = tx { db ->
        check(db.count("SELECT COUNT(*) FROM removal") == 0)
        db.execSQL("UPDATE queue SET status='QUEUED' WHERE status IN ('FAILED','RETRY_ALLOWED') AND removed=0")
        db.execSQL("UPDATE batch SET running=1")
    }
    fun creating(account: Long, channel: Long, media: Media, marker: String) = tx {
        it.execSQL("INSERT INTO ambiguity VALUES (?,?,?,?)", arrayOf<Any>(account, media.path, channel, marker))
        it.execSQL("UPDATE queue SET creating=1, marker=? WHERE id=?", arrayOf<Any>(marker, media.id))
    }
    fun refused(account: Long, media: Media, marker: String) = tx { db ->
        db.execSQL("DELETE FROM ambiguity WHERE account=? AND path=? AND marker=?", arrayOf<Any>(account, media.path, marker))
        db.execSQL("UPDATE queue SET creating=0, marker='' WHERE id=? AND marker=?", arrayOf<Any>(media.id, marker))
    }
    fun ambiguous(account: Long): Set<String> = readableDatabase.rawQuery("SELECT path FROM ambiguity WHERE account=?", arrayOf("$account")).use { c ->
        buildSet { while (c.moveToNext()) add(c.getString(0)) }
    }
    fun terminal(id: Long) = tx { it.execSQL("UPDATE queue SET creating=0, block=0, marker='', status='FAILED' WHERE id=?", arrayOf(id)) }
    fun received(account: Long, media: Media, block: Long) = tx {
        it.execSQL("DELETE FROM ambiguity WHERE account=? AND path=?", arrayOf<Any>(account, media.path))
        it.execSQL("UPDATE queue SET creating=0, block=? WHERE id=?", arrayOf<Any>(block, media.id))
    }
    fun unsupported(id: Long) = tx { it.execSQL("UPDATE queue SET creating=0, status='UNSUPPORTED' WHERE id=?", arrayOf(id)) }
    fun failed(id: Long, uncertain: Boolean = false) = tx {
        it.execSQL("UPDATE queue SET creating=?, status=? WHERE id=?", arrayOf<Any>(if (uncertain) 1 else 0, if (uncertain) Status.UNKNOWN.name else Status.FAILED.name, id))
    }
    private fun rememberVerified(db: SQLiteDatabase, account: Long, path: String) =
        db.execSQL("INSERT OR REPLACE INTO uploads (account,path,verified) VALUES (?,?,1)", arrayOf<Any>(account, path))
    fun success(account: Long, media: Media, verified: Boolean) = tx {
        if (verified) rememberVerified(it, account, media.path)
        it.execSQL("UPDATE queue SET status='SENT', verified=? WHERE id=?", arrayOf<Any>(if (verified) 1 else 0, media.id))
    }
    fun unconfirmed(account: Long, path: String): Unconfirmed? = readableDatabase.rawQuery(
        "SELECT channel, marker FROM ambiguity WHERE account=? AND path=?", arrayOf("$account", path)).use { c ->
        if (c.moveToFirst()) Unconfirmed(c.getLong(0), c.getString(1)) else null
    }
    fun recovered(account: Long, media: Media, record: Unconfirmed, block: Long, verified: Boolean): Boolean {
        var found = false
        tx { db ->
            if (db.count("SELECT COUNT(*) FROM ambiguity WHERE account=? AND path=? AND marker=?", "$account", media.path, record.marker) != 1) return@tx
            val current = batch()?.takeIf { it.account == account && !it.running && it.channel.id == record.channel }
            val queued = if (current == null) null else db.rawQuery("SELECT * FROM queue WHERE marker=?", arrayOf(record.marker)).use { c ->
                if (c.moveToFirst()) c.entry() else null
            }
            val sameQueuedMedia = queued?.let { it.media == media && !it.removed } == true
            // If the previous batch is gone, bytes are the only proof that this local file is the recovered one.
            if (!sameQueuedMedia && !verified) return@tx
            db.execSQL("DELETE FROM ambiguity WHERE account=? AND path=? AND marker=?", arrayOf<Any>(account, media.path, record.marker))
            if (verified) rememberVerified(db, account, media.path)
            if (queued != null) db.execSQL(
                "UPDATE queue SET creating=0, status='SENT', block=?, verified=? WHERE marker=?",
                arrayOf<Any>(block, if (sameQueuedMedia && verified) 1 else 0, record.marker))
            found = true
        }
        return found
    }
    fun recordRecheck(batch: Batch, entry: Entry) = tx { db ->
        if (db.count("SELECT COUNT(*) FROM batch WHERE started=? AND account=? AND running=0", "${batch.started}", "${batch.account}") != 1 ||
            db.count("SELECT COUNT(*) FROM removal") != 0) return@tx
        if (db.count("SELECT COUNT(*) FROM queue WHERE id=? AND block=? AND status='SENT' AND removed=0", "${entry.media.id}", "${entry.block}") == 1) {
            db.execSQL("UPDATE queue SET verified=1 WHERE id=? AND block=?", arrayOf<Any>(entry.media.id, entry.block))
            rememberVerified(db, batch.account, entry.media.path)
        }
    }
    fun allowRetry(account: Long, candidates: List<RetryCandidate>) = tx { db ->
        check(db.count("SELECT COUNT(*) FROM batch WHERE running=1") == 0 && db.count("SELECT COUNT(*) FROM removal") == 0)
        for ((media, record) in candidates) {
            if (db.count("SELECT COUNT(*) FROM ambiguity WHERE account=? AND path=? AND marker=?", "$account", media.path, record.marker) != 1) continue
            db.execSQL("DELETE FROM ambiguity WHERE account=? AND path=? AND marker=?", arrayOf<Any>(account, media.path, record.marker))
            db.execSQL("UPDATE queue SET creating=0, marker='', status='RETRY_ALLOWED' WHERE marker=? AND status='UNKNOWN'", arrayOf(record.marker))
        }
    }
    fun sent(id: Long, ms: Long) = tx { it.execSQL("UPDATE queue SET send_ms=? WHERE id=?", arrayOf(ms, id)) }
    fun finish(elapsed: Long) { writableDatabase.execSQL("UPDATE batch SET running=0, elapsed=elapsed+?", arrayOf(elapsed)) }
    fun batch(): Batch? = readableDatabase.rawQuery("SELECT * FROM batch", null).use { c ->
        if (!c.moveToFirst()) null else Batch(c.getLong(0), Channel.restore(JSONObject(c.getString(1))), c.getLong(2), c.getLong(3), c.getInt(4) != 0)
    }
    fun entries(): List<Entry> = readableDatabase.rawQuery("SELECT * FROM queue ORDER BY taken DESC, id DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(c.entry()) }
    }
    private fun Cursor.entry() = Entry(Media(getLong(0), getString(1), getString(2), getString(3), getString(4), getLong(5), getLong(6), getLong(7), getLong(14), getString(15), getLong(16)),
        Status.valueOf(getString(8)), getLong(9), getInt(10) != 0, getInt(11) != 0, getString(12), getInt(13) != 0, getLong(17))
}

internal class CamApp : Application() {
    val auth by lazy { Auth(this) }
    val arena by lazy { Arena(auth, cacheDir) }
    val db by lazy { JobDb(this) }
    val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    val store = MutableStateFlow(0L)
    val transfer = MutableStateFlow(emptyMap<Long, Transfer>())
    val active = MutableStateFlow(false)
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val signingIn = MutableStateFlow(false)
    val callbackResult = MutableStateFlow<String?>(null)
    override fun onCreate() {
        super.onCreate()
        // A killed process cannot run the transfer's finally block. Remove only its abandoned scratch files.
        cacheDir.listFiles()?.filter { it.name.startsWith("cam-send-") || it.name.startsWith("cam-cover-") || it.name.startsWith("cam-check-") }
            ?.forEach { it.delete() }
    }
    fun callback(uri: Uri) {
        if (signingIn.value) return
        signingIn.value = true
        background.launch {
            try { callbackResult.value = auth.finish(uri).name }
            catch (e: Exception) { if (e is CancellationException) throw e; callbackResult.value = "ERROR" }
            finally { signingIn.value = false }
        }
    }
    private suspend fun compareMedia(block: Block, media: Media, onProgress: (Media, Long) -> Unit): Boolean {
        if (!matchesMedia(this, media)) return false
        val original = { checkNotNull(contentResolver.openInputStream(MediaStore.setRequireOriginal(Uri.parse(media.uri)))) }
        onProgress(media, 0)
        return arena.sameOriginal(block, media.bytes, original, strictNetwork = true, wrapped = media.wrapped, matroska = media.matroska) { onProgress(media, it) } && matchesMedia(this, media)
    }
    suspend fun checkFiles(account: Long, files: List<Media>, batch: Batch? = null, onProgress: (Media, Long) -> Unit = { _, _ -> }, onDone: () -> Unit = {}): CheckResult = withContext(Dispatchers.IO) {
        check(arena.me().id == account)
        val retryable = mutableListOf<RetryCandidate>()
        var unable = false
        var found = 0
        val entries = if (batch == null) emptyMap() else db.entries().associateBy { it.media.id }
        for (media in files) {
            try {
                onProgress(media, -1)
                val record = db.unconfirmed(account, media.path)
                if (record != null) {
                    val block = arena.findUpload(record.channel, account, record.marker) {}
                    if (block == null) {
                        if (matchesMedia(this@CamApp, media)) retryable += RetryCandidate(media, record)
                        continue
                    }
                    if (block.state == "available" && arena.connected(block.id, record.channel) {} &&
                        db.recovered(account, media, record, block.id, compareMedia(block, media, onProgress))) found++
                } else if (batch != null) {
                    val entry = entries[media.id]?.takeIf { it.status == Status.SENT && it.block > 0 && !it.verified && !it.removed } ?: continue
                    val block = arena.block(entry.block) {}
                    if (block.id == entry.block && block.state == "available" && arena.connected(block.id, batch.channel.id) {} &&
                        compareMedia(block, media, onProgress)) db.recordRecheck(batch, entry)
                }
            } catch (e: Exception) {
                if (e is CancellationException || (e is HttpError && e.status == 401)) throw e
                unable = true
            } finally { onDone() }
        }
        CheckResult(if (unable) emptyList() else retryable, unable, found)
    }
    var removalGrant: Long? = null
    val uploadIssue = MutableStateFlow<Int?>(null)
    fun changed() { store.value += 1 }
    fun recent(user: Long): List<Channel> = runCatching {
        val json = JSONArray(settings.getString("recents_$user", "[]"))
        (0 until json.length()).map { Channel.restore(json.getJSONObject(it)) }
    }.getOrDefault(emptyList())
    fun recent(user: Long, target: Channel) {
        val items = (listOf(target) + recent(user).filterNot { it.id == target.id }).take(3)
        settings.edit().putString("recents_$user", JSONArray(items.map(Channel::json)).toString()).apply()
    }
}

private const val IN_FLIGHT = 4

internal class UploadService : Service() {
    private val app get() = application as CamApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val notify get() = getSystemService(NotificationManager::class.java)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (job?.isActive == true) return START_NOT_STICKY
        notify.createNotificationChannel(NotificationChannel("uploads", "Uploads", NotificationManager.IMPORTANCE_LOW))
        val note = notification(null, null)
        if (Build.VERSION.SDK_INT >= 34) startForeground(10, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(10, note)
        app.active.value = true
        job = scope.launch {
            try { runBatch() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { app.uploadIssue.value = (e as? HttpError)?.status ?: 0 }
            finally {
                app.transfer.value = emptyMap()
                app.active.value = false
                app.changed()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    override fun onTimeout(startId: Int, fgsType: Int) { job?.cancel(); stopSelf(startId) }
    private fun notification(done: Int?, total: Int?): Notification {
        val back = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, "uploads").setContentTitle("Uploading to Are.na").setSmallIcon(R.drawable.ic_upload)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(back)
        if (done != null && total != null) b.setContentText("$done / $total").setProgress(total, done, false)
        return b.build()
    }
    private suspend fun sendPart(id: Long, name: String, mime: String, size: Long, read: () -> InputStream,
        wait: (Long) -> Unit, cover: Boolean = false, progress: (Long) -> Unit): Pair<Ticket, Long> {
        // Retry an expired cloud ticket once, before a block exists. Each part has its own ticket.
        var ticket = app.arena.presign(id, name, mime, wait, cover)
        val time = try { app.arena.put(ticket, size, read, progress) }
        catch (e: HttpError) {
            if (e.status !in setOf(400, 403) || !e.storage) throw e
            ticket = app.arena.presign(id, name, mime, wait, cover)
            app.arena.put(ticket, size, read, progress)
        }
        return ticket to time
    }
    private suspend fun runBatch() {
        val batch = app.db.batch()?.takeIf { it.running } ?: return
        val me = app.arena.me()
        if (batch.account != me.id) return
        val start = SystemClock.elapsedRealtime()
        val entries = app.db.entries().filter { it.status != Status.BIG && !it.removed }
        val done = AtomicInteger(entries.count { it.status == Status.SENT })
        // One file sends bytes at a time. Saving and verification of earlier files carry on behind it,
        // with at most IN_FLIGHT files unfinished so a slow Are.na can't pile up downloads.
        coroutineScope {
            val slots = Semaphore(IN_FLIGHT)
            for (entry in entries.filter { it.status == Status.QUEUED }) {
                slots.acquire()
                val m = entry.media
                val sent = CompletableDeferred<Unit>()
                launch {
                    fun show(state: Transfer) = app.transfer.update { it + (state.id to state) }
                    val wait = { w: Long -> app.transfer.update { it + (m.id to (it[m.id] ?: Transfer(m.id)).copy(waiting = w > 0)) } }
                    val original = { checkNotNull(contentResolver.openInputStream(MediaStore.setRequireOriginal(Uri.parse(m.uri)))) }
                    var creating = entry.creating
                    var blockId = entry.block
                    if (creating || blockId > 0) sent.complete(Unit)  // nothing left to send
                    try {
                        var state = when {
                            creating -> {
                                val found = app.arena.findUpload(batch.channel.id, batch.account, entry.marker, wait)
                                if (found == null) { app.db.failed(m.id, uncertain = true); return@launch }
                                blockId = found.id
                                app.db.received(batch.account, m, found.id)
                                creating = false
                                found
                            }
                            blockId > 0 -> {
                                show(Transfer(m.id, m.bytes, finishing = true))
                                app.arena.block(blockId, wait)
                            }
                            else -> {
                                check(matchesMedia(this@UploadService, m))
                                show(Transfer(m.id))
                                val kind = m.wrapped
                                val payload = if (kind != null) File.createTempFile("cam-send-", ".epub", cacheDir)
                                    else if (m.matroska) File.createTempFile("cam-send-", ".mp4", cacheDir) else null
                                var cover: File? = null
                                val uploaded = try {
                                    if (payload != null && kind != null) {
                                        val jpg = File.createTempFile("cam-cover-", ".jpg", cacheDir)
                                        cover = jpg
                                        try {
                                            writeWrappedCover(jpg, contentResolver, MediaStore.setRequireOriginal(Uri.parse(m.uri)), kind, m.bytes, original)
                                        } catch (e: LinkageError) { throw IOException("Could not load the image decoder", e) }
                                        writeOriginalEpub(payload, kind, m.name, m.bytes, original)
                                        check(matchesMedia(this@UploadService, m))
                                    } else if (payload != null) {
                                        val job = currentCoroutineContext()
                                        withContext(Dispatchers.IO) {
                                            remuxToMp4(contentResolver, MediaStore.setRequireOriginal(Uri.parse(m.uri)), payload) { job.ensureActive() }
                                        }
                                        check(matchesMedia(this@UploadService, m))
                                    }
                                    val began = SystemClock.elapsedRealtime()
                                    var last = began - 200
                                    val sentPayload = sendPart(m.id, if (kind == null) m.uploadName else m.title + ".epub",
                                        if (kind == null) m.uploadMime else EPUB_MIME,
                                        payload?.length() ?: m.bytes, payload?.let { { it.inputStream() } } ?: original, wait) { bytes ->
                                        val now = SystemClock.elapsedRealtime()
                                        val shown = bytes.coerceAtMost(m.bytes)
                                        if (shown == m.bytes || now - last >= 150) {
                                            last = now
                                            show(Transfer(m.id, shown, shown * 1000.0 / (now - began).coerceAtLeast(1)))
                                        }
                                    }
                                    val sentCover = cover?.let { jpg ->
                                        sendPart(m.id, "cover.jpg", "image/jpeg", jpg.length(), { jpg.inputStream() }, wait, cover = true) {}
                                    }
                                    app.db.sent(m.id, sentPayload.second + (sentCover?.second ?: 0L))
                                    sentPayload.first.source to sentCover?.first?.source
                                } finally {
                                    payload?.delete()
                                    cover?.delete()
                                }
                                currentCoroutineContext().ensureActive()
                                check(matchesMedia(this@UploadService, m))
                                show(Transfer(m.id, m.bytes, finishing = true))
                                sent.complete(Unit)  // bytes are up: the next file may start
                                val marker = java.util.UUID.randomUUID().toString()
                                val result = app.arena.create(m, batch.channel, source = uploaded.first, marker = marker, onWait = wait,
                                    beforePost = { app.db.creating(batch.account, batch.channel.id, m, marker); creating = true },
                                    refused = { app.db.refused(batch.account, m, marker); creating = false }, cover = uploaded.second)
                                app.db.received(batch.account, m, result.id)
                                blockId = result.id
                                creating = false
                                result
                            }
                        }
                        val kind = m.wrapped
                        fun awaitingCover() = kind != null && state.state == "available" && state.type == "Attachment" && !state.hasCover
                        var polls = 0
                        while ((state.state == "processing" || awaitingCover()) && polls < 10) {
                            delay((1L shl polls++).coerceAtMost(15) * 1000)
                            state = app.arena.block(state.id, wait)
                        }
                        if (state.state == "failed" || (state.state == "available" && state.type !in setOf("Image", "Attachment", "Embed"))) {
                            app.db.terminal(m.id)
                            return@launch
                        }
                        check(state.state == "available" && !awaitingCover())
                        check(app.arena.connected(state.id, batch.channel.id, wait))
                        show(Transfer(m.id, checking = true))
                        val verified = matchesMedia(this@UploadService, m) && app.arena.sameOriginal(state, m.bytes, original, wrapped = m.wrapped, matroska = m.matroska) {
                            show(Transfer(m.id, it, checking = true))
                        } && matchesMedia(this@UploadService, m)
                        if (verified) app.arena.addOriginalDownload(state, m, original, wait)
                        app.db.success(batch.account, m, verified)
                        val finished = done.incrementAndGet()
                        notify.notify(10, notification(finished, entries.size))
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (e is HttpError && e.status == 401 && !e.storage) {
                            throw e
                        }
                        // Only the converter throws this before anything is sent.
                        if (e is NotConvertible && blockId == 0L) app.db.unsupported(m.id)
                        else if (blockId > 0 && e is HttpError && e.status == 404 && e.missingBlock) app.db.terminal(m.id)
                        else app.db.failed(m.id, uncertain = creating)
                    } finally {
                        app.transfer.update { it - m.id }
                        app.changed()
                        slots.release()
                        sent.complete(Unit)
                    }
                }
                sent.await()
            }
        }
        app.db.finish(SystemClock.elapsedRealtime() - start)
    }
}
