@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package lol.stag.camarena

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

@Composable internal fun Picker(app: CamApp, profile: Profile, back: () -> Unit, chosen: (Channel) -> Unit) {
    var channels by remember { mutableStateOf<List<Channel>>(emptyList()) }
    var query by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var lookup by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val recent = remember(profile.id) { app.recent(profile.id) }
    LaunchedEffect(profile.id, generation) {
        loading = true; channels = emptyList(); error = null
        try { app.arena.channels(profile.id) { channels = channels + it } }
        catch (e: Exception) { if (e is CancellationException) throw e; if (e is HttpError && e.status == 401) app.uploadIssue.value = 401 else error = "Couldn't load channels" }
        finally { loading = false }
    }
    fun resolve(channel: String, owner: String? = null) {
        if (lookup) return
        lookup = true; error = null
        scope.launch {
            try {
                val result = app.arena.channel(channel)
                if (owner != null && result.owner != owner) { error = "Channel URL does not match"; return@launch }
                chosen(result)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is HttpError && e.status == 401) app.uploadIssue.value = 401
                error = if (e is HttpError && e.status == 404) "Channel not found" else "Couldn't open this channel"
            } finally { lookup = false }
        }
    }
    val direct = channelInput(query)
    val owner = channelOwner(query)
    val visible = remember(channels, query) { channels.filter { it.title.contains(query.trim(), true) || it.slug.contains(query.trim(), true) } }
    Column(Modifier.fillMaxSize()) {
        Header("Channel", back)
        OutlinedTextField(query, { query = it; error = null }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            placeholder = { Text("Search, ID or URL") }, leadingIcon = { Glyph(R.drawable.ic_search) }, singleLine = true,
            shape = RoundedCornerShape(26.dp), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { direct?.let { resolve(it, owner) } }), trailingIcon = {
                if (query.isNotEmpty()) Tool(R.drawable.ic_close, "Clear search") { query = "" }
            })
        if (lookup) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
        error?.let { Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            if (!loading && channels.isEmpty()) TextButton(onClick = { generation++ }) { Text("Retry") }
        } }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (direct != null) item { FilledTonalButton(onClick = { resolve(direct, owner) }, Modifier.fillMaxWidth(), enabled = !lookup) { Text("Find channel") } }
            if (query.isBlank() && recent.isNotEmpty()) {
                item { Caption("Recent") }
                items(recent, key = { "recent-${it.id}" }) { ch -> ChannelRow(ch, !lookup) { resolve(ch.id.toString()) } }
            }
            item { Caption("Yours") }
            if (visible.isEmpty() && !loading && error == null) item { Text("No channels", Modifier.padding(12.dp)) }
            items(visible, key = { "all-${it.id}" }) { ch -> ChannelRow(ch, !lookup) { resolve(ch.id.toString()) } }
            if (loading) item { Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } }
        }
    }
}

@Composable private fun Caption(text: String) = Text(text, Modifier.padding(top = 8.dp, bottom = 3.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontSize = 13.sp, fontWeight = FontWeight.SemiBold)

@Composable private fun ChannelRow(channel: Channel, enabled: Boolean, choose: () -> Unit) {
    val dark = MaterialTheme.colorScheme.background.red < .5f
    val ink = when (channel.visibility) {
        "public" -> if (dark) Color(0xff64d69a) else Color(0xff116c3e)
        "private" -> if (dark) Color(0xffff8982) else Color(0xffa7241b)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val shape = RoundedCornerShape(6.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(shape).background(
        if (channel.visibility == "closed") MaterialTheme.colorScheme.surfaceContainer else ink.copy(alpha = .12f)
    ).clickable(enabled = enabled, onClick = choose).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(channel.title, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false), fontSize = 16.sp)
        Text("%,d".format(channel.count), color = ink, fontSize = 13.sp)
    }
}

private const val MIB_D = 1_048_576.0
private fun sizeText(bytes: Long) = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GiB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MiB", bytes / MIB_D)
    else -> String.format(Locale.ROOT, "%.0f KiB", bytes / 1024.0)
}
private fun duration(ms: Long): String {
    val s = ms / 1000
    return when { s >= 3600 -> "${s / 3600}h ${(s / 60) % 60}m"; s >= 60 -> "${s / 60}m ${s % 60}s"; else -> "${s}s" }
}

@Composable internal fun JobScreen(batch: Batch, entries: List<Entry>, transfers: Map<Long, Transfer>, active: Boolean,
    deleting: Boolean, removed: Int, deleteTotal: Int, back: () -> Unit, open: () -> Unit, retry: () -> Unit,
    verify: () -> Unit, trash: (Boolean) -> Unit) {
    val completed = remember(entries) { entries.filter { it.status == Status.SENT } }
    val left = remember(entries) { entries.filter { it.status == Status.QUEUED } }
    val big = remember(entries) { entries.count { it.status == Status.BIG } }
    val failures = remember(entries) { entries.count { it.status == Status.FAILED } }
    val unsure = remember(entries) { entries.count { it.status == Status.UNKNOWN && !it.removed } }
    val allowed = remember(entries) { entries.count { it.status == Status.RETRY_ALLOWED && !it.removed } }
    val retryable = allowed + remember(entries) { entries.count { it.status == Status.FAILED && !it.removed } }
    val unverified = completed.count { !it.verified && !it.removed }
    val unsupported = remember(entries) { entries.count { it.status == Status.UNSUPPORTED } }
    val total = entries.size - big
    if (batch.running || active) {
        TransferScreen(if (active) "Uploading" else "Upload paused", completed.size, total,
            left.map { it.media }, transfers, if (active) null else back, if (active) null else retry)
        return
    }
    val bytes = completed.sumOf { it.media.bytes }
    val trashCount = completed.count { it.verified && !it.removed }
    val removable = entries.any { !it.removed && (it.status in setOf(Status.BIG, Status.FAILED, Status.UNSUPPORTED) || (it.status == Status.SENT && it.verified)) }
    Column(Modifier.fillMaxSize()) {
        Header("", back)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(Modifier.padding(top = 10.dp).size(82.dp), shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Box(contentAlignment = Alignment.Center) { Glyph(if (completed.isEmpty()) R.drawable.ic_priority else R.drawable.ic_check, null, Modifier.size(46.dp)) }
            }
            Text(batch.channel.title, Modifier.padding(top = 12.dp, bottom = 22.dp), fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val speed = averageSendSpeed(entries)
            StatRow("${completed.size}" to "uploaded", sizeText(bytes) to "total")
            StatRow(duration(batch.elapsed) to "time", (speed?.let { String.format(Locale.ROOT, "%.1f MiB/s", it / MIB_D) } ?: "-") to "upload speed")
            StatRow("$big" to "too large", "$failures" to "failed")
            if (unsupported > 0) Text(if (unsupported == 1) "1 unsupported type. An MP4 copy would lose something, so it wasn't uploaded."
                else "$unsupported unsupported types. MP4 copies would lose something, so they weren't uploaded.",
                Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            if (unsure > 0) Text(if (unsure == 1) "1 upload may not have finished." else "$unsure uploads may not have finished.",
                Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            if (allowed > 0) Text(if (allowed == 1) "1 file ready to retry." else "$allowed files ready to retry.",
                Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            if (unverified > 0) Text(if (unverified == 1) "1 uploaded copy couldn't have its content verified." else "$unverified uploaded copies couldn't have their content verified.", Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (retryable > 0 && !deleting) TextButton(retry, Modifier.fillMaxWidth()) { Text("Retry $retryable") }
            val needsCheck = entries.count { it.needsCheck }
            if (needsCheck > 0 && !deleting) TextButton(verify, Modifier.fillMaxWidth()) {
                Text(if (needsCheck == 1) "Verify 1 file was successful" else "Verify $needsCheck files were successful")
            }
            Button(open, Modifier.fillMaxWidth().height(54.dp)) { Glyph(R.drawable.ic_open); Spacer(Modifier.width(8.dp)); Text("Open channel") }
            if (deleting) Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text("Removing $removed / $deleteTotal")
                    LinearProgressIndicator(progress = { removed.toFloat() / deleteTotal.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            } else if (removable) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                FilledTonalButton(onClick = { trash(false) }, modifier = Modifier.weight(1f).height(54.dp), shape = RoundedCornerShape(28.dp, 6.dp, 6.dp, 28.dp)) {
                    Glyph(R.drawable.ic_trash); Spacer(Modifier.width(8.dp)); Text(if (trashCount == 0) "Trash from device" else "Trash $trashCount from device")
                }
                FilledTonalButton(onClick = { trash(true) }, modifier = Modifier.width(63.dp).height(54.dp), contentPadding = PaddingValues(0.dp),
                    shape = RoundedCornerShape(6.dp, 28.dp, 28.dp, 6.dp)) { Glyph(R.drawable.ic_trash_forever, "Delete forever", tint = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable internal fun TransferScreen(title: String, done: Int, total: Int, pending: List<Media>, transfers: Map<Long, Transfer>,
    back: (() -> Unit)? = null, resume: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize()) {
        Header(title, back)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$done", fontSize = 46.sp, fontWeight = FontWeight.Bold, lineHeight = 48.sp)
                Text("/ $total", Modifier.padding(bottom = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 20.sp)
            }
            LinearProgressIndicator(progress = { (done.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(8.dp)))
            if (resume != null) Button(resume, Modifier.fillMaxWidth()) { Text("Resume") }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(pending, key = { it.id }) { media -> FileCard(media, transfers[media.id]) }
        }
    }
}

@Composable private fun FileCard(m: Media, sending: Transfer?) {
    Surface(shape = RoundedCornerShape(if (sending != null) 21.dp else 15.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Thumb(m, Modifier.size(46.dp).clip(RoundedCornerShape(10.dp)))
                Column(Modifier.weight(1f)) {
                    Text(m.path, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
                    if (sending == null) Text(sizeText(m.bytes), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (sending != null) {
                val p = (sending.bytes.toDouble() / m.bytes.coerceAtLeast(1)).toFloat().coerceIn(0f,1f)
                val fileSize = if (m.bytes < 1L shl 20) "${sending.bytes / 1024} / ${m.bytes / 1024} KiB" else
                    String.format(Locale.ROOT, "%.1f / %.1f MiB", sending.bytes / MIB_D, m.bytes / MIB_D)
                if (sending.checking) Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 5.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Checking original", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(fileSize, fontSize = 12.sp)
                } else Text(fileSize, Modifier.align(Alignment.End).padding(top = 6.dp, bottom = 4.dp), fontSize = 12.sp)
                if (sending.waiting || sending.finishing) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (sending.checking) { Spacer(Modifier.weight(1f)); Text("${(p*100).toInt()}%", fontSize = 12.sp) } else Text(when { sending.waiting -> "Waiting for Are.na"; sending.finishing -> "Saving to Are.na"; else -> "${(p*100).toInt()}%" }, fontSize = 12.sp)
                    if (!sending.waiting && !sending.finishing && !sending.checking) Text(String.format(Locale.ROOT, "%.1f MiB/s", sending.speed / MIB_D), fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable private fun StatRow(a: Pair<String, String>, b: Pair<String, String>) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((value,label) in listOf(a,b)) Surface(Modifier.weight(1f), shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.padding(14.dp)) {
                Text(value, fontWeight = FontWeight.Bold, fontSize = 24.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
        }
    }
}

internal data class DeletePlan(val permanent: Boolean, val sent: List<Entry>, val big: List<Entry>, val failed: List<Entry>, val unsupported: List<Entry>)

@Composable internal fun DeleteDialog(plan: DeletePlan, dismiss: () -> Unit, commit: (List<Media>) -> Unit) {
    var big by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var unsupported by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(plan.big.isEmpty() && plan.failed.isEmpty() && plan.unsupported.isEmpty()) }
    val list = (plan.sent + if (big) plan.big else emptyList()) + (if (failed) plan.failed else emptyList()) + if (unsupported) plan.unsupported else emptyList()
    val verb = if (plan.permanent) "Delete" else "Trash"
    if (!confirm) ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Glyph(R.drawable.ic_warning, null, Modifier.size(32.dp), Color(0xffcf8918))
            Text("$verb ${list.size} files?", Modifier.padding(top = 8.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("Some selected files weren't uploaded", Modifier.padding(bottom = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (plan.big.isNotEmpty()) DeleteToggle("Include ${plan.big.size} too large", big) { big = it }
            if (plan.failed.isNotEmpty()) DeleteToggle("Include ${plan.failed.size} failed", failed) { failed = it }
            if (plan.unsupported.isNotEmpty()) DeleteToggle("Include ${plan.unsupported.size} unsupported type", unsupported) { unsupported = it }
            Button(onClick = { if (plan.permanent) confirm = true else commit(list.map { it.media }) }, enabled = list.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(52.dp)) { Text("Continue") }
        }
    } else if (plan.permanent) AlertDialog(onDismissRequest = dismiss,
        icon = { Glyph(R.drawable.ic_trash_forever, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("Delete ${list.size} forever?") }, text = { Text("This can't be undone") },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = { TextButton(onClick = { commit(list.map { it.media }) }, enabled = list.isNotEmpty()) { Text("Delete", color = MaterialTheme.colorScheme.error) } })
    else LaunchedEffect(plan) { commit(list.map { it.media }) }
}

@Composable private fun DeleteToggle(label: String, on: Boolean, change: (Boolean) -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(bottom = 6.dp), color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(18.dp)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f)); Switch(on, change)
        }
    }
}
