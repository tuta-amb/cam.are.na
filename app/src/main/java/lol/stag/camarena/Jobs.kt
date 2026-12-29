package lol.stag.camarena

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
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
import org.json.JSONArray
import org.json.JSONObject

internal enum class Status { QUEUED, BIG, FAILED, SENT, UNKNOWN }
internal data class Entry(val media: Media, val status: Status, val block: Long = 0, val creating: Boolean = false, val removed: Boolean = false)
internal data class Batch(val account: Long, val channel: Channel, val started: Long, val elapsed: Long = 0, val running: Boolean = false)
internal data class Transfer(val id: Long = -1, val bytes: Long = 0, val speed: Double = 0.0, val waiting: Boolean = false, val finishing: Boolean = false)

internal class JobDb(context: Context) : SQLiteOpenHelper(context, "library.sqlite", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE uploads (account INTEGER NOT NULL, path TEXT NOT NULL, PRIMARY KEY(account,path))")
        db.execSQL("CREATE TABLE batch (account INTEGER NOT NULL, channel TEXT NOT NULL, started INTEGER NOT NULL, elapsed INTEGER NOT NULL, running INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE queue (id INTEGER PRIMARY KEY, uri TEXT NOT NULL, folder TEXT NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, bytes INTEGER NOT NULL, taken INTEGER NOT NULL, modified INTEGER NOT NULL, status TEXT NOT NULL, block INTEGER NOT NULL DEFAULT 0, creating INTEGER NOT NULL DEFAULT 0, removed INTEGER NOT NULL DEFAULT 0)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    fun paths(account: Long): Set<String> = readableDatabase.query("uploads", arrayOf("path"), "account=?", arrayOf("$account"), null, null, null).use { c ->
        buildSet { while (c.moveToNext()) add(c.getString(0)) }
    }
    private inline fun tx(op: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try { op(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    fun newBatch(account: Long, channel: Channel, items: List<Media>) = tx { db ->
        db.delete("batch", null, null); db.delete("queue", null, null)
        db.execSQL("INSERT INTO batch VALUES (?, ?, ?, 0, 1)", arrayOf<Any>(account, channel.json().toString(), System.currentTimeMillis()))
        for (m in items.distinctBy { it.id }) db.execSQL("INSERT INTO queue (id, uri, folder, name, mime, bytes, taken, modified, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any>(m.id, m.uri, m.directory, m.name, m.mime, m.bytes, m.taken, m.modified, if (m.tooLarge) Status.BIG.name else Status.QUEUED.name))
    }
    fun retry() = tx { db ->
        db.execSQL("UPDATE queue SET status='QUEUED' WHERE status='FAILED' AND removed=0")
        db.execSQL("UPDATE batch SET running=1")
    }
    private fun mark(id: Long, column: String, value: String) {
        writableDatabase.update("queue", ContentValues().apply { put(column, value) }, "id=?", arrayOf("$id"))
    }
    fun creating(id: Long) = mark(id, "creating", "1")
    fun received(id: Long, block: Long) = tx { it.execSQL("UPDATE queue SET creating=0, block=? WHERE id=?", arrayOf(block, id)) }
    fun failed(id: Long, uncertain: Boolean = false) = tx {
        it.execSQL("UPDATE queue SET creating=0, status=? WHERE id=?", arrayOf<Any>(if (uncertain) Status.UNKNOWN.name else Status.FAILED.name, id))
    }
    fun success(account: Long, media: Media) = tx {
        it.execSQL("INSERT OR IGNORE INTO uploads VALUES (?, ?)", arrayOf<Any>(account, media.path))
        it.execSQL("UPDATE queue SET status='SENT' WHERE id=?", arrayOf(media.id))
    }
    fun deleted(ids: List<Long>) = tx { db -> ids.forEach { db.execSQL("UPDATE queue SET removed=1 WHERE id=?", arrayOf(it)) } }
    fun finish(elapsed: Long) { writableDatabase.execSQL("UPDATE batch SET running=0, elapsed=elapsed+?", arrayOf(elapsed)) }
    fun batch(): Batch? = readableDatabase.rawQuery("SELECT * FROM batch", null).use { c ->
        if (!c.moveToFirst()) null else Batch(c.getLong(0), Channel.restore(JSONObject(c.getString(1))), c.getLong(2), c.getLong(3), c.getInt(4) != 0)
    }
    fun entries(): List<Entry> = readableDatabase.rawQuery("SELECT * FROM queue ORDER BY taken DESC, id DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(c.entry()) }
    }
    private fun Cursor.entry() = Entry(Media(getLong(0), getString(1), getString(2), getString(3), getString(4), getLong(5), getLong(6), getLong(7)),
        Status.valueOf(getString(8)), getLong(9), getInt(10) != 0, getInt(11) != 0)
}

internal class CamApp : Application() {
    val auth by lazy { Auth(this) }
    val arena by lazy { Arena(auth) }
    val db by lazy { JobDb(this) }
    val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    val store = MutableStateFlow(0L)
    val transfer = MutableStateFlow(Transfer())
    val active = MutableStateFlow(false)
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
                app.transfer.value = Transfer()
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
    private suspend fun runBatch() {
        val batch = app.db.batch()?.takeIf { it.running } ?: return
        val me = app.arena.me()
        if (batch.account != me.id) return
        val start = SystemClock.elapsedRealtime()
        val entries = app.db.entries().filter { it.status != Status.BIG && !it.removed }
        var done = entries.count { it.status == Status.SENT }
        for (group in entries.filter { it.status == Status.QUEUED }.chunked(16)) {
            currentCoroutineContext().ensureActive()
            val fresh = group.filter { it.block == 0L && !it.creating && matchesMedia(contentResolver, it.media) }
            var tickets = emptyMap<Long, Ticket>()
            if (fresh.isNotEmpty()) {
                val first = fresh.first().media.id
                app.transfer.value = Transfer(first, finishing = true)
                try {
                    tickets = fresh.zip(app.arena.presign(fresh.map { it.media }) { w -> app.transfer.value = Transfer(first, waiting = w > 0, finishing = true) })
                        .associate { (e,t) -> e.media.id to t }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (e is HttpError && e.status == 401) throw e
                }
            }
            for (entry in group) {
                currentCoroutineContext().ensureActive()
                val m = entry.media
                val wait = { w: Long -> app.transfer.value = app.transfer.value.copy(id = m.id, waiting = w > 0) }
                var creating = entry.creating
                try {
                    if (creating) {
                        app.db.failed(m.id, uncertain = true)
                        continue
                    }
                    var state = if (entry.block > 0) app.arena.block(entry.block, wait) else {
                        if (!matchesMedia(contentResolver, m)) throw IllegalStateException()
                        val ticket = tickets[m.id] ?: app.arena.presign(listOf(m), wait).single()
                        val began = SystemClock.elapsedRealtime()
                        var last = began - 200
                        app.transfer.value = Transfer(m.id)
                        app.arena.put(ticket, m.bytes, {
                            checkNotNull(contentResolver.openInputStream(MediaStore.setRequireOriginal(Uri.parse(m.uri))))
                        }) { bytes ->
                            val now = SystemClock.elapsedRealtime()
                            if (bytes == m.bytes || now - last >= 150) {
                                last = now
                                app.transfer.value = Transfer(m.id, bytes, bytes * 1000.0 / (now - began).coerceAtLeast(1))
                            }
                        }
                        if (!matchesMedia(contentResolver, m)) throw IllegalStateException()
                        app.transfer.value = Transfer(m.id, m.bytes, finishing = true)
                        app.db.creating(m.id)
                        creating = true
                        val result = app.arena.create(m, batch.channel, ticket.source, wait)
                        app.db.received(m.id, result.id)
                        creating = false
                        result
                    }
                    var polls = 0
                    while (state.state == "processing" && polls < 10) {
                        delay((1L shl polls).coerceAtMost(15) * 1000)
                        polls++
                        state = app.arena.block(state.id, wait)
                    }
                    if (state.state != "available" || state.type !in (if (m.video) setOf("Attachment", "Embed") else setOf("Image", "Attachment"))) throw IllegalStateException()
                    app.db.success(batch.account, m)
                    done++
                    notify.notify(10, notification(done, entries.size))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    val refused = e is HttpError && e.status in listOf(400, 401, 403, 404, 422, 429)
                    if (e is HttpError && e.status == 401) {
                        if (creating) app.db.received(m.id, 0L)
                        throw e
                    }
                    app.db.failed(m.id, uncertain = creating && !refused)
                } finally { app.changed() }
            }
        }
        app.db.finish(SystemClock.elapsedRealtime() - start)
    }
}
