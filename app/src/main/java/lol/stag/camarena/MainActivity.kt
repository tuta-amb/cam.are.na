@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)
package lol.stag.camarena

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

private data class InterruptedRemoval(val operation: Removal, val completed: List<Long>, val remaining: List<Entry>)
private data class RetryReview(val owner: Long, val items: List<RetryCandidate>)

private data class ImportedHistory(val owner: Long, val source: String, val paths: Set<String>)

internal class MainActivity : ComponentActivity() {
    private val resume = MutableStateFlow(0)
    override fun onResume() { super.onResume(); resume.value++ }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    private fun receive(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.let { (application as CamApp).callback(it) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        setContent { Root(application as CamApp) }
    }
    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val permissions get() = if (Build.VERSION.SDK_INT >= 33) buildList {
        add(Manifest.permission.READ_MEDIA_IMAGES); add(Manifest.permission.READ_MEDIA_VIDEO)
        if (Build.VERSION.SDK_INT >= 34) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    }.toTypedArray() else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    // Android 14+ "selected photos": the only state where asking again does anything.
    private fun limitedAccess() = Build.VERSION.SDK_INT >= 34 &&
        !(allowed(Manifest.permission.READ_MEDIA_IMAGES) && allowed(Manifest.permission.READ_MEDIA_VIDEO))
    private fun open(url: Uri): Boolean = runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)); true }.getOrDefault(false)

    @Composable private fun Root(app: CamApp) {
        val scope = rememberCoroutineScope()
        val callbackResult by app.callbackResult.collectAsState()
        val checkingSignIn by app.signingIn.collectAsState()
        val resumed by resume.collectAsState()
        val updated by app.store.collectAsState()
        val transfers by app.transfer.collectAsState()
        val active by app.active.collectAsState()
        var signedIn by remember { mutableStateOf(BuildConfig.DEMO || app.auth.token() != null) }
        var profile by remember { mutableStateOf<Profile?>(null) }
        var signBusy by remember { mutableStateOf(false) }
        var fault by remember { mutableStateOf<String?>(null) }
        val sessionIssue by app.uploadIssue.collectAsState()
        var profileAttempt by remember { mutableIntStateOf(0) }
        var album by rememberSaveable { mutableStateOf<String?>(null) }
        var pick by rememberSaveable { mutableStateOf(false) }
        var jobView by rememberSaveable { mutableStateOf(true) }
        var selected by rememberSaveable(stateSaver = Saver<Set<Long>, LongArray>({ it.toLongArray() }, { it.toSet() })) { mutableStateOf(emptySet()) }
        var selectionAccount by rememberSaveable { mutableStateOf<Long?>(null) }
        var ambiguous by remember { mutableStateOf<Set<String>>(emptySet()) }
        var uploaded by remember { mutableStateOf<Set<String>>(emptySet()) }
        var library by remember { mutableStateOf<List<Media>>(emptyList()) }
        var libraryReady by remember { mutableStateOf(false) }
        var scan by remember { mutableIntStateOf(0) }
        var entries by remember { mutableStateOf<List<Entry>>(emptyList()) }
        var batch by remember { mutableStateOf<Batch?>(null) }
        var permission by remember { mutableStateOf(permissions.any(::allowed)) }
        var limited by remember { mutableStateOf(limitedAccess()) }
        var location by remember { mutableStateOf(allowed(Manifest.permission.ACCESS_MEDIA_LOCATION)) }
        var theme by remember { mutableIntStateOf(app.settings.getInt("theme", 0)) }
        var oled by remember { mutableStateOf(app.settings.getBoolean("oled", false)) }
        var columns by remember { mutableIntStateOf(app.settings.getInt("columns", 4).coerceIn(3, 5)) }
        var showUploaded by rememberSaveable { mutableStateOf(false) }
        var sheet by remember { mutableStateOf("") }
        var startTarget by remember { mutableStateOf<Channel?>(null) }
        var starting by remember { mutableStateOf(false) }
        var delete by remember { mutableStateOf<DeletePlan?>(null) }
        var removal by remember { mutableStateOf<Removal?>(null) }
        var interrupted by remember { mutableStateOf<InterruptedRemoval?>(null) }
        var removalRequest by rememberSaveable { mutableStateOf<String?>(null) }
        var verifyInProgress by remember { mutableStateOf(false) }
        var verifyFiles by remember { mutableStateOf<List<Media>>(emptyList()) }
        val verifyProgress = remember { MutableStateFlow(Transfer()) }
        val verifyTransfer by verifyProgress.collectAsState()
        val verifiedCount = remember { MutableStateFlow(0) }
        val checkedFiles by verifiedCount.collectAsState()
        var retryReview by remember { mutableStateOf<RetryReview?>(null) }
        var historyOwner by rememberSaveable { mutableStateOf<Long?>(null) }
        var importUri by rememberSaveable { mutableStateOf<String?>(null) }
        var exportUri by rememberSaveable { mutableStateOf<String?>(null) }
        var historyBusy by remember { mutableStateOf(false) }
        var importPreview by remember { mutableStateOf<ImportedHistory?>(null) }
        val loadHistory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
            importUri = file?.toString()
            if (file != null) sheet = "history"
        }
        val saveHistory = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { file ->
            exportUri = file?.toString()
            if (file != null) sheet = "history"
        }
        LaunchedEffect(importUri, profile?.id) {
            val file = importUri?.let(Uri::parse) ?: return@LaunchedEffect
            val me = profile?.id ?: return@LaunchedEffect
            if (me != historyOwner || file.scheme != "content") { importUri = null; fault = "Couldn't open history"; return@LaunchedEffect }
            historyBusy = true
            try {
                importPreview = withContext(Dispatchers.IO) {
                    val paths = checkNotNull(contentResolver.openInputStream(file)).use(HistoryBackup::read)
                    val name = runCatching { contentResolver.query(file, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    } }.getOrNull()?.filterNot(Char::isISOControl)?.take(160)?.takeIf(String::isNotBlank) ?: "History file"
                    ImportedHistory(me, name, paths)
                }
                sheet = "history"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                importUri = null; fault = "Couldn't open history"
            } finally { historyBusy = false }
        }
        LaunchedEffect(exportUri, profile?.id) {
            val file = exportUri?.let(Uri::parse) ?: return@LaunchedEffect
            val me = profile?.id ?: return@LaunchedEffect
            if (me != historyOwner || file.scheme != "content") { exportUri = null; fault = "Couldn't export history"; return@LaunchedEffect }
            historyBusy = true
            try {
                withContext(Dispatchers.IO) {
                    val bytes = HistoryBackup.write(app.db.paths(me))
                    checkNotNull(contentResolver.openOutputStream(file, "wt")).use { it.write(bytes) }
                }
                exportUri = null; fault = "History exported"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                exportUri = null; fault = "Couldn't export history"
            } finally { historyBusy = false }
        }
        val mediaPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permission = permissions.any(::allowed); limited = limitedAccess(); scan++
        }
        val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { location = it }
        val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        fun removalPlan(forever: Boolean) = DeletePlan(forever, entries.filter { it.status == Status.SENT && it.verified && !it.removed },
            entries.filter { it.status == Status.BIG && !it.removed }, entries.filter { it.status == Status.FAILED && !it.removed },
            entries.filter { it.status == Status.UNSUPPORTED && !it.removed })
        // Offered once, before the first removal. Removal works either way.
        var mediaPrompt by rememberSaveable { mutableStateOf<Boolean?>(null) }
        fun resumeRemoval() {
            mediaPrompt?.let { if (entries.isNotEmpty()) delete = removalPlan(it) }
            mediaPrompt = null
        }
        val mediaSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { resumeRemoval() }
        val remove = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val request = removalRequest
            removalRequest = null
            if (request != null) app.background.launch {
                withContext(Dispatchers.IO) {
                    val state = app.db.removal()?.takeIf { it.inflight && it.request == request } ?: return@withContext
                    if (result.resultCode == Activity.RESULT_OK) {
                        val chunk = app.db.removeChunk(true)
                        app.db.concludeChunk(state.batch, chunk.map { it.media.id }, request)
                    } else app.db.recoverRemoval(state.batch, request, emptyList())
                }
                if (result.resultCode != Activity.RESULT_OK) app.removalGrant = null
                scan++; app.changed()
            }
        }
        LaunchedEffect(updated, profile?.id, batch?.started, resumed) {
            val operation = withContext(Dispatchers.IO) { app.db.removal() }
            removal = operation
            if (operation == null) { interrupted = null; return@LaunchedEffect }
            if (profile == null || batch?.started != operation.batch || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
            if (operation.inflight || app.removalGrant != operation.batch) {
                // Android delivers any saved Activity Result before a resumed screen settles.
                delay(650)
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
                interrupted = withContext(Dispatchers.IO) {
                    val state = app.db.removal()?.takeIf { it == operation } ?: return@withContext null
                    val completed = app.db.removeChunk(true).filter {
                        val local = removalState(this@MainActivity, it.media)
                        local == LocalRemovalState.GONE || (!state.permanent && local == LocalRemovalState.TRASHED)
                    }.map { it.media.id }
                    val remaining = app.db.pendingRemoval().filter { it.media.id !in completed && matchesMedia(this@MainActivity, it.media) }
                    InterruptedRemoval(state, completed, remaining)
                }
                return@LaunchedEffect
            }
            interrupted = null
            val candidates = withContext(Dispatchers.IO) { app.db.removeChunk(false).map { it.media } }
            if (candidates.isEmpty()) {
                withContext(Dispatchers.IO) { app.db.finishRemoval(operation.batch) }
                app.removalGrant = null
                scan++
                fault = (if (operation.permanent) "Deleted ${operation.done}" else "Moved ${operation.done} to trash") +
                    if (operation.skipped > 0) ". ${operation.skipped} missing or changed." else ""
                app.changed()
            } else {
                val valid = withContext(Dispatchers.IO) { candidates.filter { matchesMedia(this@MainActivity, it) } }
                if (valid.isEmpty()) {
                    withContext(Dispatchers.IO) { app.db.launchRemoval(operation.batch, emptyList(), candidates.map { it.id }) }
                    app.changed()
                } else {
                    try {
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
                        val uris = valid.map { Uri.parse(it.uri) }
                        val pending = if (operation.permanent) MediaStore.createDeleteRequest(contentResolver, uris)
                            else MediaStore.createTrashRequest(contentResolver, uris, true)
                        val request = java.util.UUID.randomUUID().toString()
                        withContext(NonCancellable) {
                            withContext(Dispatchers.IO) { app.db.launchRemoval(operation.batch, valid.map { it.id }, (candidates - valid.toSet()).map { it.id }, request) }
                            removalRequest = request
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) remove.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                        }
                        removal = operation.copy(inflight = true, request = request)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        app.removalGrant = null
                        removalRequest = null
                        withContext(Dispatchers.IO) { app.db.finishRemoval(operation.batch) }
                        fault = "Couldn't remove these files"; app.changed()
                    }
                }
            }
        }
        LaunchedEffect(callbackResult) {
            when (callbackResult) {
                "SUCCESS" -> { signedIn = true; profileAttempt++; jobView = true }
                "EXPIRED" -> fault = "Sign-in expired"
                "CANCELED" -> fault = "Sign-in canceled"
                "ERROR" -> fault = "Couldn't sign in"
            }
            app.callbackResult.value = null
        }
        LaunchedEffect(signedIn, profileAttempt) {
            if (!signedIn) { profile = null; return@LaunchedEffect }
            signBusy = true
            try { profile = app.arena.me() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is HttpError && e.status == 401) { app.auth.clear(); signedIn = false; fault = "Sign in again" }
                else fault = "Couldn't load your account"
            } finally { signBusy = false }
        }
        LaunchedEffect(resumed) {
            permission = permissions.any(::allowed)
            limited = limitedAccess()
            location = allowed(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
        LaunchedEffect(profile?.id, resumed, scan, permission) {
            if (profile == null || !permission) { library = emptyList(); libraryReady = false; return@LaunchedEffect }
            try { library = withContext(Dispatchers.IO) {
                if (BuildConfig.DEMO) Preview.seed(applicationContext)
                scanMedia(this@MainActivity)
            }; libraryReady = true }
            catch (e: Exception) { if (e is CancellationException) throw e; if (BuildConfig.DEMO) android.util.Log.e("CamFormatCheck", "Library failed", e); fault = "Couldn't open your library"; libraryReady = true }
        }
        LaunchedEffect(sessionIssue) {
            sessionIssue?.let {
                if (it == 401) { app.auth.clear(); signedIn = false; fault = "Sign in again to resume" }
                else fault = "Upload paused"
                app.uploadIssue.value = null
            }
        }
        LaunchedEffect(profile?.id, updated) {
            val account = profile?.id ?: return@LaunchedEffect
            if (selectionAccount != null && selectionAccount != account) selected = emptySet()
            selectionAccount = account
            val snapshot = withContext(Dispatchers.IO) {
                val blocked = app.db.ambiguous(account)
                blocked to
                Triple(app.db.batch()?.takeIf { it.account == account }, app.db.entries(), app.db.paths(account))
            }
            val state = snapshot.second
            ambiguous = snapshot.first
            batch = state.first; entries = if (batch != null) state.second else emptyList(); uploaded = state.third
        }
        suspend fun checkForUploads(owner: Long, items: List<Media>, current: Batch? = null) {
            verifyFiles = items
            verifiedCount.value = 0
            verifyInProgress = true
            try {
                val result = app.checkFiles(owner, items, current, onProgress = { media, bytes ->
                    verifyProgress.value = Transfer(media.id, bytes.coerceAtLeast(0), waiting = bytes <= 0, checking = true)
                }, onDone = { verifyProgress.value = Transfer(); verifiedCount.value++ })
                if (profile?.id != owner) return
                if (result.retryable.isNotEmpty()) retryReview = RetryReview(owner, result.retryable)
                else if (result.unable) fault = "Couldn't verify some files"
                else if (current == null) fault = if (result.found > 0) "Found ${result.found} earlier uploads. Review the selection." else "No uploads started"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is HttpError && e.status == 401) app.uploadIssue.value = 401 else fault = "Couldn't verify files"
            } finally { verifyInProgress = false; verifyFiles = emptyList(); verifyProgress.value = Transfer(); app.changed() }
        }
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(fault) { fault?.let { snackbar.showSnackbar(it); fault = null } }
        val dark = when (theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
        val isOled = dark && oled
        // Status and navigation icons follow the in-app choice, not the system setting.
        LaunchedEffect(dark) {
            val clear = android.graphics.Color.TRANSPARENT
            val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
            enableEdgeToEdge(bars, bars)
        }
        val scheme = if (dark) darkColorScheme(primary = Color(0xffc9d0ff), onPrimary = Color(0xff1c2463),
            primaryContainer = Color(0xff343c7c), onPrimaryContainer = Color(0xffdfe1ff),
            background = if (isOled) Color.Black else Color(0xff141318), surface = if (isOled) Color.Black else Color(0xff141318),
            onBackground = Color(0xffe6e1e9), surfaceContainer = Color(0xff1f1e24), surfaceContainerHigh = Color(0xff2b2a31))
        else lightColorScheme(primary = Color(0xff4a549e), onPrimary = Color.White, primaryContainer = Color(0xffdfe1ff), onPrimaryContainer = Color(0xff121a58),
            background = Color(0xfffbf8ff), surface = Color(0xfffbf8ff), surfaceContainer = Color(0xffebe8f2), surfaceContainerHigh = Color(0xffe3e0ea))
        MaterialExpressiveTheme(colorScheme = scheme, motionScheme = MotionScheme.expressive()) {
            val account = profile
            val current = batch
            val canSeeJob = active || (jobView && current != null)
            val back = { when { pick -> pick = false; canSeeJob && !active -> jobView = false; album != null -> album = null; else -> Unit } }
            BackHandler(enabled = verifyInProgress || pick || album != null || (canSeeJob && !active)) { if (!verifyInProgress) back() }
            Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { inset ->
                Box(Modifier.fillMaxSize().padding(inset)) {
                    when {
                        account == null -> Welcome(signBusy || checkingSignIn, signedIn) {
                            if (signedIn) profileAttempt++ else if (!runCatching { open(app.auth.start()) }.getOrDefault(false)) { app.auth.cancelStart(); fault = "Couldn't open Are.na" }
                        }
                        verifyInProgress -> TransferScreen("Verifying", checkedFiles, verifyFiles.size, verifyFiles.drop(checkedFiles), mapOf(verifyTransfer.id to verifyTransfer))
                        canSeeJob && current != null -> JobScreen(current, entries, transfers, active, removal != null, removal?.done ?: 0, removal?.total ?: 0, back,
                            open = { open(Uri.parse(current.channel.url)) }, retry = {
                                if (!location) { sheet = "location" } else if (!starting) scope.launch {
                                    starting = true
                                    withContext(Dispatchers.IO) { if (!current.running) app.db.retry() }
                                    app.changed()
                                    runCatching { startForegroundService(Intent(this@MainActivity, UploadService::class.java)) }.onFailure { fault = "Couldn't start upload" }
                                    starting = false
                                }
                            }, verify = {
                                if (!location) sheet = "location"
                                else if (!verifyInProgress && !starting) scope.launch {
                                    checkForUploads(account.id, entries.filter { it.needsCheck }.map { it.media }, current)
                                }
                            }, trash = { forever ->
                                if (Build.VERSION.SDK_INT >= 31 && !MediaStore.canManageMedia(this@MainActivity) &&
                                    !app.settings.getBoolean("askedManageMedia", false)) mediaPrompt = forever
                                else delete = removalPlan(forever)
                            })
                        pick -> Picker(app, account, back) {
                            if (current?.running == true || removal != null) { pick = false; jobView = true; fault = "Finish the previous batch first" }
                            else { startTarget = it; sheet = if (location) "start" else "location" }
                        }
                        else -> Gallery(columns, library, libraryReady, permission, limited, { mediaPermission.launch(permissions) }, album,
                            { album = it }, selected, { selected = it }, uploaded, showUploaded, { visible ->
                                if (!visible && library.any { it.path in uploaded && it.id in selected }) fault = "Deselect uploaded files before hiding them"
                                else showUploaded = visible
                            },
                            { sheet = it }, current != null, { jobView = true }, { pick = true })
                    }
                }
            }
            val target = startTarget
            when (sheet) {
                "appearance" -> Appearance(theme, oled, columns, setColumns = { columns = it; app.settings.edit().putInt("columns", it).apply() }, dismiss = { sheet = "" }, setTheme = { theme = it; app.settings.edit().putInt("theme", it).apply() },
                    setOled = { oled = it; app.settings.edit().putBoolean("oled", it).apply() })
                "account" -> account?.let {
                    Account(it, { sheet = "" }, { open(Uri.parse("https://www.are.na/${Uri.encode(it.slug)}")) }, { sheet = "history" }) {
                        sheet = ""; historyOwner = null; importUri = null; exportUri = null; importPreview = null; app.auth.clear(); profile = null; signedIn = false; selected = emptySet(); jobView = false; batch = null; entries = emptyList()
                    }
                }
                "history" -> account?.let { me ->
                    val preview = importPreview?.takeIf { it.owner == me.id }
                    val existing = remember(preview, uploaded) { preview?.paths?.count { it in uploaded } ?: 0 }
                    HistorySheet(uploaded.size, preview, existing, historyBusy,
                        dismiss = { if (!historyBusy) { sheet = ""; importUri = null; importPreview = null } },
                        back = { if (!historyBusy) { if (preview != null) { importUri = null; importPreview = null } else sheet = "account" } },
                        export = {
                            historyOwner = me.id
                            runCatching { saveHistory.launch("cam-are-na-history.json") }.onFailure { fault = "Couldn't open the file picker" }
                        }, load = {
                            historyOwner = me.id
                            runCatching { loadHistory.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }.onFailure { fault = "Couldn't open the file picker" }
                        }, merge = {
                            if (preview != null && !historyBusy) {
                                historyBusy = true
                                app.background.launch {
                                    try {
                                        val added = withContext(Dispatchers.IO) { app.db.importPaths(me.id, preview.paths) }
                                        fault = "Imported $added paths"; app.changed()
                                    } catch (e: Exception) { if (e is CancellationException) throw e; fault = "Couldn't import history" }
                                    finally { importPreview = null; importUri = null; historyBusy = false }
                                }
                            }
                        })
                }
                "location" -> AlertDialog(onDismissRequest = { sheet = ""; startTarget = null }, title = { Text("Keep original files") },
                    text = { Text("Allow photo location access to keep originals, including GPS.") },
                    dismissButton = { TextButton(onClick = { sheet = ""; startTarget = null }) { Text("Cancel") } },
                    confirmButton = { TextButton(onClick = { sheet = if (target == null) "" else "start"; locationPermission.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) }) { Text("Allow") } })
                "start" -> if (target != null && account != null) AlertDialog(onDismissRequest = { sheet = ""; startTarget = null },
                    title = { Text("Upload to ${target.title}?") }, text = {
                        Column {
                            Text("${selected.size} selected")
                            val picked = library.filter { it.id in selected }
                            val oversized = picked.count { it.tooLarge }
                            val repeat = picked.count { !it.tooLarge && it.path in uploaded }
                            if (oversized > 0) SelectionWarning("$oversized too large · Will be skipped", true)
                            if (repeat > 0) SelectionWarning("$repeat already uploaded · Will upload again", false)
                            if (target.visibility != "private") Text("Others may see these files, including GPS if present.")
                            if (current != null && entries.any { it.status in setOf(Status.FAILED, Status.UNKNOWN, Status.RETRY_ALLOWED) && !it.removed }) Text("Replaces previous batch results")
                        }
                    },
                    dismissButton = { TextButton(onClick = { sheet = ""; startTarget = null }) { Text("Cancel") } }, confirmButton = {
                        TextButton(enabled = location && !starting, onClick = {
                            sheet = ""; startTarget = null
                            val requested = selected
                            val proposed = library.filter { it.id in requested && (showUploaded || it.path !in uploaded) }
                            if (requested.isNotEmpty()) scope.launch {
                                starting = true
                                try {
                                    val items = withContext(Dispatchers.IO) { proposed.filter { matchesMedia(this@MainActivity, it) } }
                                    val blocked = items.count { !it.tooLarge && it.path in ambiguous }
                                    when {
                                        items.size != requested.size -> {
                                            selected = items.map { it.id }.toSet()
                                            fault = "Some files are missing, changed, or hidden. Review the selection."
                                        }
                                        blocked > 0 -> checkForUploads(account.id, items.filter { !it.tooLarge && it.path in ambiguous })
                                        else -> {
                                            withContext(Dispatchers.IO) { app.db.newBatch(account.id, target, items); app.recent(account.id, target) }
                                            pick = false; jobView = true; selected = emptySet(); app.changed()
                                            startForegroundService(Intent(this@MainActivity, UploadService::class.java))
                                            if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        }
                                    }
                                } catch (e: Exception) { if (e is CancellationException) throw e; if (e is HttpError && e.status == 401) app.uploadIssue.value = 401 else fault = "Couldn't start upload. Check the previous batch." }
                                finally { starting = false }
                            }
                        }) { Text("Upload") }
                    })
            }
            retryReview?.let { review -> if (account?.id == review.owner) AlertDialog(
                onDismissRequest = { retryReview = null },
                title = { Text("Allow another upload?") },
                text = { Text(if (review.items.size == 1) "Couldn't find the earlier upload. It may still exist, so another upload could create a duplicate."
                    else "Couldn't find ${review.items.size} earlier uploads. They may still exist, so another upload could create duplicates.") },
                dismissButton = { TextButton(onClick = { retryReview = null }) { Text("Cancel") } },
                confirmButton = { TextButton(onClick = {
                    retryReview = null
                    scope.launch {
                        try { withContext(Dispatchers.IO) { app.db.allowRetry(review.owner, review.items) }; app.changed() }
                        catch (e: Exception) { if (e is CancellationException) throw e; fault = "Couldn't allow retry" }
                    }
                }) { Text("Allow retry") } }
            ) }
            interrupted?.let { state ->
                fun recover(review: Boolean) {
                    scope.launch {
                        app.removalGrant = null
                        removalRequest = null
                        val recovered = withContext(Dispatchers.IO) { app.db.recoverRemoval(state.operation.batch, state.operation.request, state.completed) }
                        interrupted = null
                        scan++; app.changed()
                        if (review && recovered) delete = DeletePlan(state.operation.permanent,
                            state.remaining.filter { it.status == Status.SENT && it.verified },
                            state.remaining.filter { it.status == Status.BIG }, state.remaining.filter { it.status == Status.FAILED },
                            state.remaining.filter { it.status == Status.UNSUPPORTED })
                    }
                }
                AlertDialog(onDismissRequest = {}, title = { Text("Removal interrupted") },
                    text = { Text(when (state.remaining.size) {
                        0 -> "No files ready for removal."
                        1 -> "1 file still on this device."
                        else -> "${state.remaining.size} files still on this device."
                    }) },
                    dismissButton = { TextButton(onClick = { recover(false) }) { Text("Keep files") } },
                    confirmButton = { if (state.remaining.isNotEmpty()) TextButton(onClick = { recover(true) }) { Text("Review removal") } })
            }
            if (mediaPrompt != null) {
                fun asked() = app.settings.edit().putBoolean("askedManageMedia", true).apply()
                AlertDialog(onDismissRequest = { mediaPrompt = null }, title = { Text("Skip Android's prompt?") },
                    text = { Text("Allow media management to remove files without it. Optional.") },
                    dismissButton = { TextButton(onClick = { asked(); resumeRemoval() }) { Text("Not now") } },
                    confirmButton = { TextButton(onClick = {
                        asked()
                        if (Build.VERSION.SDK_INT >= 31) runCatching {
                            mediaSettings.launch(Intent(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:$packageName")))
                        }.onFailure { resumeRemoval() }
                    }) { Text("Allow") } })
            }
            delete?.let { plan -> DeleteDialog(plan, { delete = null }) { list ->
                delete = null
                if (current != null && list.isNotEmpty()) scope.launch {
                    try { withContext(Dispatchers.IO) { app.db.startRemoval(current.started, plan.permanent, list.map { it.id }) }; app.removalGrant = current.started; app.changed() }
                    catch (e: Exception) { if (e is CancellationException) throw e; fault = "Couldn't start removal" }
                }
            } }
        }
    }
}

@Composable internal fun Glyph(@DrawableRes icon: Int, label: String? = null, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) =
    Icon(painterResource(icon), label, modifier, tint)

@Composable internal fun Tool(@DrawableRes icon: Int, label: String, click: () -> Unit) {
    IconButton(onClick = click) { Glyph(icon, label) }
}

@Composable internal fun Header(title: String, back: (() -> Unit)? = null, buttons: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) Tool(R.drawable.ic_back, "Back", back)
        Text(title, Modifier.weight(1f).padding(start = if (back == null) 8.dp else 2.dp), fontSize = 24.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        buttons()
    }
}

@Composable private fun Welcome(busy: Boolean, signed: Boolean, go: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(20.dp)) {
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(22.dp)) {
            Surface(color = Color(0xff14131a), shape = RoundedCornerShape(38.dp)) {
                Image(painterResource(R.drawable.ic_foreground), null, Modifier.size(136.dp))
            }
            Text("cam.are.na", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        }
        Button(go, Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 12.dp).height(54.dp), enabled = !busy) {
            if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp) else Text(if (signed) "Try again" else "Sign in with Are.na")
        }
    }
}

@Composable private fun Appearance(theme: Int, oled: Boolean, columns: Int, setColumns: (Int) -> Unit, dismiss: () -> Unit, setTheme: (Int) -> Unit, setOled: (Boolean) -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 20.dp)) {
            Choice(listOf("Auto", "Light", "Dark"), theme, setTheme)
            Row(Modifier.fillMaxWidth().padding(top = 16.dp).toggleable(oled, role = Role.Switch, onValueChange = setOled),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Black (OLED)", Modifier.weight(1f)); Switch(oled, onCheckedChange = null)
            }
            Text("Gallery density", Modifier.padding(top = 16.dp, bottom = 6.dp), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Choice(listOf("3 across", "4 across", "5 across"), columns - 3) { setColumns(it + 3) }
        }
    }
}

/** A Material 3 Expressive connected button group with one selection. */
@Composable private fun Choice(names: List<String>, selected: Int, choose: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        names.forEachIndexed { i, name ->
            ToggleButton(checked = selected == i, onCheckedChange = { choose(i) },
                modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                // The default container is the sheet's own tone, which hides the unselected buttons.
                colors = ToggleButtonDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                shapes = when (i) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    names.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                }) { Text(name, maxLines = 1) }
        }
    }
}

@Composable private fun Account(profile: Profile, dismiss: () -> Unit, open: () -> Unit, history: () -> Unit, logout: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(profile.avatar, Modifier.size(88.dp)); Spacer(Modifier.height(10.dp))
            Text(profile.username ?: profile.name, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = open) { Text("are.na/${profile.slug}") }
            HistoryRow("Uploaded history", R.drawable.ic_uploaded, true, history)
            Spacer(Modifier.height(6.dp))
            FilledTonalButton(logout, Modifier.fillMaxWidth()) { Glyph(R.drawable.ic_logout); Spacer(Modifier.width(8.dp)); Text("Log out") }
        }
    }
}

@Composable private fun HistoryRow(title: String, icon: Int, enabled: Boolean, open: () -> Unit) {
    Surface(onClick = open, enabled = enabled, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(icon); Text(title, Modifier.weight(1f).padding(start = 12.dp), fontWeight = FontWeight.SemiBold); Glyph(R.drawable.ic_right)
        }
    }
}

@Composable private fun HistorySheet(saved: Int, preview: ImportedHistory?, existing: Int, busy: Boolean, dismiss: () -> Unit, back: () -> Unit,
    export: () -> Unit, load: () -> Unit, merge: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (preview == null) {
                Row(verticalAlignment = Alignment.CenterVertically) { Tool(R.drawable.ic_back, "Back", back); Text("Uploaded history", fontSize = 24.sp, fontWeight = FontWeight.Bold) }
                Text("$saved saved paths", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                HistoryRow("Export history", R.drawable.ic_open, !busy, export)
                HistoryRow("Import history", R.drawable.ic_upload, !busy, load)
                Spacer(Modifier.height(4.dp))
                Text("Includes file paths, not photos or videos.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("Import uploaded history?", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(preview.source, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("${preview.paths.size - existing} new paths"); Text("$existing already saved")
                    }
                }
                Button(merge, Modifier.fillMaxWidth().height(52.dp), enabled = !busy && preview.paths.size > existing) { Text("Import") }
                TextButton(back, Modifier.fillMaxWidth(), enabled = !busy) { Text("Cancel") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
        }
    }
}
