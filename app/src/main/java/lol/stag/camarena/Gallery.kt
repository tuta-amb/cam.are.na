@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package lol.stag.camarena

import androidx.compose.foundation.background
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

private val thumbnailCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
}
private val thumbnailIO = Dispatchers.IO.limitedParallelism(3)
private val wrappedThumbnailIO = Dispatchers.IO.limitedParallelism(1)
private val dateFormat = DateTimeFormatter.ofPattern("EEE, MMM d, uuuu")
private val monthFormat = DateTimeFormatter.ofPattern("MMMM uuuu")
private val warmYellow = Color(0xffffce63)
private val redAccent = Color(0xffffb4ab)
@Composable private fun reuploadAccent() = if (MaterialTheme.colorScheme.background.red < .5f) warmYellow else Color(0xff704d00)
@Composable private fun oversizeAccent() = if (MaterialTheme.colorScheme.background.red < .5f) redAccent else Color(0xffa32027)
@Composable internal fun SelectionWarning(text: String, oversize: Boolean) {
    val dark = MaterialTheme.colorScheme.background.red < .5f
    val tone = if (oversize) oversizeAccent() else reuploadAccent()
    val fill = if (oversize) { if (dark) Color(0xff3b1718) else Color(0xffffdad7) } else { if (dark) Color(0xff372800) else Color(0xffffe5a4) }
    Surface(color = fill, contentColor = tone, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(if (oversize) R.drawable.ic_priority else R.drawable.ic_uploaded, modifier = Modifier.size(19.dp))
            Spacer(Modifier.width(8.dp)); Text(text, fontWeight = FontWeight.SemiBold)
        }
    }
}
private const val ALL = "*"

@Composable internal fun Thumb(media: Media, modifier: Modifier = Modifier, dim: Boolean = false, label: String? = null, pixels: Int = 256) {
    val resolver = LocalContext.current.contentResolver
    val key = "${media.uri}:${media.modified}:${media.bytes}:$pixels"
    val bmp by produceState(thumbnailCache.get(key), key) {
        value = thumbnailCache.get(key) ?: withContext(thumbnailIO) {
            runCatching { resolver.loadThumbnail(Uri.parse(media.uri), Size(pixels, pixels), null) }.getOrNull()
                .let { thumb -> thumb ?: media.wrapped?.takeIf { it == WrappedImage.JXL || it == WrappedImage.ICO }?.let { kind ->
                    withContext(wrappedThumbnailIO) {
                        runCatching { wrappedBitmap(resolver, Uri.parse(media.uri), kind, media.bytes, pixels) }.getOrNull()
                    }
                } }
                ?.also { thumbnailCache.put(key, it) }
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
        val image = bmp
        if (image == null) Glyph(if (media.video) R.drawable.ic_play else R.drawable.ic_stacks, label, tint = MaterialTheme.colorScheme.outline)
        else Image(image.asImageBitmap(), label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            colorFilter = if (dim) ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) else null, alpha = if (dim) .43f else 1f)
    }
}

@Composable internal fun Avatar(url: String?, modifier: Modifier) {
    val bmp by produceState<Bitmap?>(null, url) {
        value = withContext(thumbnailIO) {
            runCatching {
                val safe = URL(url ?: return@runCatching null)
                if (safe.protocol != "https" || safe.userInfo != null) return@runCatching null
                val conn = safe.openConnection() as HttpURLConnection
                try {
                    conn.instanceFollowRedirects = false; conn.connectTimeout = 5000; conn.readTimeout = 5000
                    if (conn.responseCode != 200) return@runCatching null
                    val bytes = conn.inputStream.use { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (out.size() <= 512_000) { val n = stream.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                        out.toByteArray().takeIf { it.size <= 512_000 }
                    } ?: return@runCatching null
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    options.inSampleSize = (maxOf(options.outWidth, options.outHeight) / 256).coerceAtLeast(1)
                    options.inJustDecodeBounds = false
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                } finally { conn.disconnect() }
            }.getOrNull()
        }
    }
    Box(modifier.clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), "Profile photo", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Glyph(R.drawable.ic_account, null, Modifier.size(44.dp), MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

internal fun addRange(stacks: List<Stack>, from: Int, to: Int): Set<Long> = buildSet {
    val start = minOf(from, to).coerceAtLeast(0)
    val end = maxOf(from, to).coerceAtMost(stacks.lastIndex)
    for (i in start..end) stacks[i].editions.forEach { add(it.media.id) }
}

@Composable internal fun Gallery(
    columns: Int, library: List<Media>, ready: Boolean, permission: Boolean, limited: Boolean, ask: () -> Unit, album: String?, open: (String?) -> Unit,
    selection: Set<Long>, select: (Set<Long>) -> Unit, uploaded: Set<String>, showUploaded: Boolean, setShowUploaded: (Boolean) -> Unit,
    sheet: (String) -> Unit, hasJob: Boolean, job: () -> Unit, next: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val shown by produceState(emptyList<Media>(), library, uploaded, showUploaded) {
        value = withContext(Dispatchers.Default) { library.filter { showUploaded || it.path !in uploaded } }
    }
    val albums by produceState(emptyList<Pair<String, List<Media>>>(), shown) {
        value = withContext(Dispatchers.Default) {
            shown.groupBy(Media::directory).entries.sortedWith(compareBy<Map.Entry<String,List<Media>>> {
                when (it.key.trimEnd('/').substringAfterLast('/').lowercase()) { "camera" -> 0; "screenshots" -> 1; else -> 2 }
            }.thenBy { it.key.lowercase() }).map { it.key to it.value }
        }
    }
    val stacks by produceState(emptyList<Stack>(), shown, album) {
        value = withContext(Dispatchers.Default) { if (album == null) emptyList() else stackMedia(if (album == ALL) shown else shown.filter { it.directory == album }) }
    }
    // Every way of selecting goes through pick, so refused formats can never be chosen.
    val refused = remember(library) { library.filter { it.refused }.mapTo(HashSet()) { it.id } }
    val pick: (Set<Long>) -> Unit = { select(it - refused) }
    var menu by remember { mutableStateOf(false) }
    var dates by remember { mutableStateOf(false) }
    var expanded by remember(album) { mutableStateOf<Long?>(null) }
    var anchor by remember(album, stacks) { mutableStateOf<Int?>(null) }
    val grid = rememberLazyGridState()
    val big = if (selection.isEmpty()) 0 else remember(library, selection) { library.count { it.id in selection && it.tooLarge } }
    val again = if (selection.isEmpty() || !showUploaded) 0 else remember(library, selection, uploaded) { library.count { it.id in selection && !it.tooLarge && it.path in uploaded } }
    fun toggle(ids: List<Long>) {
        val usable = ids.filterNot { it in refused }
        if (usable.isEmpty()) return
        anchor = null
        pick(if (usable.all { it in selection }) selection - usable.toSet() else selection + usable)
    }
    val latestSelection by rememberUpdatedState(selection)
    val latestSelect by rememberUpdatedState(pick)
    val latestAnchor by rememberUpdatedState(anchor)
    val title = when (album) { null -> "Collections"; ALL -> "All"; else -> album.trimEnd('/').substringAfterLast('/') }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header(if (selection.isNotEmpty()) "${selection.size} selected" else title, if (album != null) ({ open(null) }) else null) {
                val home = album == null && selection.isEmpty()
                if (home) {
                    if (hasJob) Tool(R.drawable.ic_upload, "Last upload", job)
                } else {
                    if (album != null) Tool(R.drawable.ic_date, "Date range") { dates = true }
                }
                if (permission || home) Box {
                    Tool(R.drawable.ic_more, "More") { menu = true }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        if (selection.isNotEmpty()) {
                            if (album != null) DropdownMenuItem(text = { Text("Select all") }, onClick = { menu = false; anchor = null; pick(selection + addRange(stacks, 0, stacks.lastIndex)) })
                            DropdownMenuItem(text = { Text("Deselect all") }, onClick = { menu = false; anchor = null; pick(emptySet()) })
                        }
                        if (permission) {
                            DropdownMenuItem(text = { Text("Show already uploaded") }, onClick = { setShowUploaded(!showUploaded) },
                                trailingIcon = { Switch(showUploaded, setShowUploaded) })
                            if (limited) DropdownMenuItem(text = { Text("Photo access") }, onClick = { menu = false; ask() })
                        }
                        if (home) {
                            DropdownMenuItem(text = { Text("Appearance") }, onClick = { menu = false; sheet("appearance") })
                            DropdownMenuItem(text = { Text("Account") }, onClick = { menu = false; sheet("account") })
                        }
                    }
                }
            }
            if (big > 0) SelectionWarning("$big too large · Will be skipped", true)
            if (again > 0) SelectionWarning("$again already uploaded · Will upload again", false)
            when {
                !permission -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Button(ask) { Text("Allow photo access") } }
                !ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                album == null -> LazyVerticalGrid(GridCells.Fixed(2), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 106.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item("all", span = { GridItemSpan(2) }) {
                        AlbumTile("All", shown, true) { open(ALL) }
                    }
                    items(albums, key = { it.first }) { (path, items) -> AlbumTile(path.trimEnd('/').substringAfterLast('/'), items) { open(path) } }
                }
                stacks.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No photos or videos") }
                else -> {
                    LaunchedEffect(album) { grid.scrollToItem(0) }
                    val timeline = remember(stacks) { stacks.withIndex().groupBy { it.value.cover.date() } }
                    LazyVerticalGrid(GridCells.Fixed(columns), state = grid, contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 102.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier.pointerInput(stacks) {
                            fun hit(point: Offset) = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key is Int &&
                                point.x >= it.offset.x && point.x < it.offset.x + it.size.width && point.y >= it.offset.y && point.y < it.offset.y + it.size.height
                            }?.key as? Int
                            fun nearest(point: Offset) = grid.layoutInfo.visibleItemsInfo.filter { it.key is Int }.minByOrNull {
                                val x = (it.offset.x + it.size.width / 2f) - point.x
                                val y = (it.offset.y + it.size.height / 2f) - point.y
                                x*x + y*y
                            }?.key as? Int
                            val edge = 36.dp.toPx()
                            val step = 21.dp.toPx()
                            val height = size.height.toFloat()
                            var scrolling: Job? = null
                            var first: Int? = null
                            var saved: Int? = null
                            var drag = false
                            var base: Set<Long> = emptySet()
                            var pos = Offset.Zero
                            detectDragGesturesAfterLongPress(onDragStart = { p ->
                                pos = p; first = hit(p); drag = false; base = latestSelection; saved = latestAnchor
                                first?.let { i -> latestSelect(base + addRange(stacks, saved ?: i, i)); anchor = if (saved == null) i else null }
                            }, onDragEnd = { scrolling?.cancel(); scrolling = null; if (drag) anchor = null; first = null }, onDragCancel = { scrolling?.cancel(); scrolling = null; first = null }) { change, delta ->
                                val i = first ?: return@detectDragGesturesAfterLongPress
                                change.consume(); drag = true; pos += delta
                                hit(pos)?.let { latestSelect(base + addRange(stacks, saved ?: i, it)) }
                                if (scrolling?.isActive != true && (pos.y > height - edge || pos.y < edge)) scrolling = scope.launch {
                                    grid.scroll {
                                        while (first == i) {
                                            val direction = if (pos.y > height - edge) 1 else if (pos.y < edge) -1 else break
                                            if (scrollBy(step * direction) == 0f) break
                                            nearest(pos)?.let { latestSelect(base + addRange(stacks, saved ?: i, it)) }
                                            delay(32)
                                        }
                                    } }
                            }
                        }) {
                        timeline.forEach { (day, group) ->
                            item("date-$day", span = { GridItemSpan(columns) }) {
                                val today = LocalDate.now()
                                Text(if (day == today) "Today" else if (day == today.minusDays(1)) "Yesterday" else day.format(dateFormat),
                                    Modifier.padding(start = 12.dp, top = 12.dp, bottom = 6.dp), fontWeight = FontWeight.SemiBold)
                            }
                            group.chunked(columns).forEach { line ->
                                items(line, key = { it.index }) { (_, stack) ->
                                    val chosen = stack.editions.filter { it.media.id in selection }
                                    val cover = stack.editions.first()
                                    Tile(cover, chosen.isNotEmpty(), chosen.any { it.media.tooLarge }, chosen.isNotEmpty() && chosen.size < stack.editions.count { !it.media.refused },
                                        stack.editions.all { it.media.path in uploaded }, chosen.any { !it.media.tooLarge && it.media.path in uploaded }, if (stack.editions.size > 1) stack.editions.size else 0,
                                        refused = stack.editions.all { it.media.refused },
                                        onExpand = { expanded = if (expanded == stack.key) null else stack.key },
                                        onClick = { toggle(stack.editions.map { it.media.id }) })
                                }
                                val groupOpen = line.firstOrNull { it.value.key == expanded }?.value
                                if (groupOpen != null) item("detail-${groupOpen.key}", span = { GridItemSpan(columns) }) {
                                    Surface(Modifier.padding(4.dp), shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text("${groupOpen.editions.size} total", Modifier.weight(1f).padding(start = 8.dp), fontWeight = FontWeight.SemiBold)
                                                Tool(R.drawable.ic_collapse, "Collapse editions") { expanded = null }
                                            }
                                            // Paginate an unusually large burst inside the expanded group, keeping its scroll intact.
                                            var pages by remember(groupOpen.key) { mutableIntStateOf(1) }
                                            groupOpen.editions.take(pages * 36).chunked(3).forEach { lineItems ->
                                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                    lineItems.forEach { edition ->
                                                        val part = edition.media
                                                        Box(Modifier.weight(1f)) { Tile(edition.copy(label = edition.label ?: "OG"), part.id in selection,
                                                            part.tooLarge && part.id in selection, false, part.path in uploaded, part.id in selection && !part.tooLarge && part.path in uploaded, 0,
                                                            onClick = { toggle(listOf(part.id)) }) }
                                                    }
                                                    repeat(3 - lineItems.size) { Spacer(Modifier.weight(1f)) }
                                                }
                                            }
                                            if (groupOpen.editions.size > pages * 36) TextButton(onClick = { pages++ }) { Text("More editions") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (selection.isNotEmpty()) Button(next, Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 18.dp).height(54.dp)) { Text("Choose channel") }
    }
    if (dates) DateRange(stacks.flatMap { it.editions }.map { it.media }.filterNot { it.refused }, selection, { dates = false }) { add -> pick(selection + add); dates = false; anchor = null }
}

@Composable private fun AlbumTile(title: String, items: List<Media>, big: Boolean = false, open: () -> Unit) {
    Column(Modifier.clickable(role = Role.Button, onClick = open)) {
        val cover = items.firstOrNull()
        val m = Modifier.fillMaxWidth().aspectRatio(if (big) 2.05f else 1f).clip(RoundedCornerShape(24.dp))
        if (cover != null) Thumb(cover, m, pixels = if (big) 480 else 256) else Box(m.background(MaterialTheme.colorScheme.surfaceContainer))
        Text(title, Modifier.padding(start = 5.dp, top = 6.dp), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("%,d".format(items.size), Modifier.padding(start = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
    }
}

@Composable private fun Tile(edition: Edition, checked: Boolean, warning: Boolean, partial: Boolean, dim: Boolean, again: Boolean,
    editions: Int, refused: Boolean = edition.media.refused, onExpand: () -> Unit = {}, onClick: () -> Unit) {
    val shape = RoundedCornerShape(if (checked) 15.dp else 6.dp)
    val oversized = oversizeAccent()
    val reupload = reuploadAccent()
    val accent = if (warning) oversized else if (again) reupload else MaterialTheme.colorScheme.primary
    val chosenInk = if (warning || again) { if (MaterialTheme.colorScheme.background.red < .5f) Color(0xff241717) else Color.White } else MaterialTheme.colorScheme.onPrimary
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).clickable(enabled = !refused, role = Role.Checkbox, onClick = onClick)
        .semantics { selected = checked }.then(if (checked) Modifier.border(3.dp, accent, shape) else Modifier)) {
        Thumb(edition.media, Modifier.matchParentSize().padding(if (checked) 3.dp else 0.dp).clip(shape), dim, edition.media.name)
        if (checked) Surface(Modifier.align(Alignment.TopStart).padding(5.dp).size(22.dp), color = accent, contentColor = chosenInk, shape = CircleShape) {
            Box(contentAlignment = Alignment.Center) {
                if (partial) Text("−", fontWeight = FontWeight.Bold)
                else Glyph(R.drawable.ic_check, null, Modifier.size(16.dp))
            }
        }
        if (refused) Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = .55f)), contentAlignment = Alignment.Center) {
            Text("Can't upload", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 2)
        }
        val label = edition.label ?: if (edition.media.video) "VIDEO" else null
        if (label != null) Surface(Modifier.align(Alignment.BottomStart).padding(5.dp), color = Color.Black.copy(alpha = .72f), contentColor = Color.White, shape = RoundedCornerShape(8.dp)) {
            Text(label, Modifier.padding(horizontal = 5.dp, vertical = 2.dp), fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        if (warning || again || dim) Row(Modifier.align(Alignment.BottomEnd).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            if (again || dim) Surface(color = Color(0xff201907), shape = RoundedCornerShape(8.dp)) {
                Glyph(R.drawable.ic_uploaded, if (again) "Will upload again" else "Already uploaded", Modifier.padding(3.dp).size(15.dp), warmYellow)
            }
            if (warning) Surface(color = Color(0xff281414), shape = RoundedCornerShape(8.dp)) {
                Glyph(R.drawable.ic_priority, "Too large", Modifier.padding(3.dp).size(15.dp), redAccent)
            }
        }
        if (editions > 1) Box(Modifier.align(Alignment.TopEnd).size(44.dp).clickable(onClickLabel = "Expand $editions editions", onClick = onExpand).padding(4.dp), contentAlignment = Alignment.TopEnd) {
            Surface(color = Color.Black.copy(alpha = .72f), shape = RoundedCornerShape(12.dp), contentColor = Color.White) {
                Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(R.drawable.ic_stacks, "Editions", Modifier.size(14.dp)); Text("$editions", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable private fun DateRange(items: List<Media>, selected: Set<Long>, dismiss: () -> Unit, choose: (Set<Long>) -> Unit) {
    var month by remember { mutableStateOf(YearMonth.from(items.maxOfOrNull { it.date() } ?: LocalDate.now())) }
    var start by remember { mutableStateOf<LocalDate?>(null) }
    var end by remember { mutableStateOf<LocalDate?>(null) }
    var editor by remember { mutableStateOf<String?>(null) }
    val first = start
    val last = end ?: first
    val range = remember(first,last,items,selected) { if (first == null || last == null) emptySet() else items.filter { it.id !in selected && it.date() in first..last }.mapTo(HashSet()) { it.id } }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("From" to first, "To" to end).forEach { (label, day) ->
                    Surface(onClick = { editor = label }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Column(Modifier.padding(8.dp)) { Text(label, fontSize = 12.sp); Text(day?.format(dateFormat) ?: "Select date", fontWeight = FontWeight.SemiBold, maxLines = 1) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Tool(R.drawable.ic_left, "Previous month") { month = month.minusMonths(1) }
                Text(month.format(monthFormat), fontWeight = FontWeight.SemiBold)
                Tool(R.drawable.ic_right, "Next month") { month = month.plusMonths(1) }
            }
            Row { "SMTWTFS".forEach { Box(Modifier.weight(1f).height(28.dp), contentAlignment = Alignment.Center) { Text("$it", fontSize = 12.sp) } } }
            val offset = month.atDay(1).dayOfWeek.value % 7
            val weeks = (offset + month.lengthOfMonth() + 6) / 7
            repeat(weeks) { week ->
                Row(Modifier.padding(bottom = 3.dp)) {
                    repeat(7) { col ->
                        val d = week * 7 + col - offset + 1
                        val cell = Modifier.weight(1f).height(44.dp)
                        if (d !in 1..month.lengthOfMonth()) Spacer(cell)
                        else {
                            val date = month.atDay(d)
                            val inRange = first != null && last != null && date in first..last
                            val outerStart = date == first || col == 0 || d == 1
                            val outerEnd = date == last || col == 6 || d == month.lengthOfMonth()
                            val shape = RoundedCornerShape(if (outerStart) 16.dp else 0.dp, if (outerEnd) 16.dp else 0.dp,
                                if (outerEnd) 16.dp else 0.dp, if (outerStart) 16.dp else 0.dp)
                            val endpoint = date == first || date == last
                            val color = if (endpoint) MaterialTheme.colorScheme.primary else if (inRange) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                            val text = if (endpoint) MaterialTheme.colorScheme.onPrimary else if (inRange) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                            Box(cell.clip(shape).background(color).clickable {
                                val anchor = start
                                if (anchor == null || end != null) { start = date; end = null }
                                else if (date < anchor) { start = date; end = anchor } else end = date
                            }, contentAlignment = Alignment.Center) { Text("$d", color = text) }
                        }
                    }
                }
            }
            Button(onClick = { choose(range) }, enabled = range.isNotEmpty(), modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(52.dp)) { Text(if (first == null) "Add" else "Add ${range.size}") }
        }
    }
    editor?.let { label ->
        var text by remember(label) { mutableStateOf((if (label == "From") start else end)?.toString().orEmpty()) }
        val parsed = remember(text) { runCatching { LocalDate.parse(text.trim()) }.getOrNull()?.takeIf { it.year in 1900..2100 } }
        AlertDialog(onDismissRequest = { editor = null }, title = { Text(label) },
            text = { OutlinedTextField(text, { text = it.take(10) }, label = { Text("YYYY-MM-DD") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii)) },
            dismissButton = { TextButton(onClick = { editor = null }) { Text("Cancel") } },
            confirmButton = { TextButton(enabled = parsed != null, onClick = {
                val chosen = parsed ?: return@TextButton
                if (label == "From") { start = chosen; if (end?.isBefore(chosen) == true) end = null }
                else {
                    val from = start
                    if (from != null && chosen.isBefore(from)) { start = chosen; end = from }
                    else if (from == null) { start = chosen; end = null }
                    else end = chosen
                }
                month = YearMonth.from(chosen); editor = null
            }) { Text("Set date") } })
    }
}
