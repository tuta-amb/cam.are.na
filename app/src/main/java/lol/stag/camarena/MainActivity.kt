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
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

internal class MainActivity : ComponentActivity() {
    private val callback = MutableStateFlow<Uri?>(null)
    private val resume = MutableStateFlow(0)
    override fun onResume() { super.onResume(); resume.value++ }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); receive(intent) }
    private fun receive(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) callback.value = intent.data
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        receive(intent)
        setContent { Root(application as CamApp) }
    }
    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val permissions get() = if (Build.VERSION.SDK_INT >= 33) buildList {
        add(Manifest.permission.READ_MEDIA_IMAGES); add(Manifest.permission.READ_MEDIA_VIDEO)
        if (Build.VERSION.SDK_INT >= 34) add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    }.toTypedArray() else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    private fun open(url: Uri): Boolean = runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)); true }.getOrDefault(false)

    @Composable private fun Root(app: CamApp) {
        val scope = rememberCoroutineScope()
        val callbackUri by callback.collectAsState()
        val resumed by resume.collectAsState()
        val updated by app.store.collectAsState()
        val transfer by app.transfer.collectAsState()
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
        var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
        var uploaded by remember { mutableStateOf<Set<String>>(emptySet()) }
        var library by remember { mutableStateOf<List<Media>>(emptyList()) }
        var libraryReady by remember { mutableStateOf(false) }
        var scan by remember { mutableIntStateOf(0) }
        var entries by remember { mutableStateOf<List<Entry>>(emptyList()) }
        var batch by remember { mutableStateOf<Batch?>(null) }
        var permission by remember { mutableStateOf(permissions.any(::allowed)) }
        var location by remember { mutableStateOf(allowed(Manifest.permission.ACCESS_MEDIA_LOCATION)) }
        var theme by remember { mutableIntStateOf(app.settings.getInt("theme", 0)) }
        var oled by remember { mutableStateOf(app.settings.getBoolean("oled", false)) }
        var showUploaded by rememberSaveable { mutableStateOf(false) }
        var sheet by remember { mutableStateOf("") }
        var startTarget by remember { mutableStateOf<Channel?>(null) }
        var starting by remember { mutableStateOf(false) }
        var delete by remember { mutableStateOf<DeletePlan?>(null) }
        var remaining by remember { mutableStateOf<List<Media>>(emptyList()) }
        var deleteTotal by remember { mutableIntStateOf(0) }
        var deleteDone by remember { mutableIntStateOf(0) }
        var deletePermanent by remember { mutableStateOf(false) }
        var deleting by remember { mutableStateOf(false) }
        val mediaPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permission = permissions.any(::allowed); scan++
        }
        val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { location = it }
        val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        var advance by remember { mutableStateOf<(() -> Unit)?>(null) }
        val remove = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val chunk = remaining.take(1000)
            if (result.resultCode == Activity.RESULT_OK && chunk.isNotEmpty()) scope.launch {
                withContext(Dispatchers.IO) { app.db.deleted(chunk.map { it.id }) }
                remaining = remaining.drop(chunk.size)
                deleteDone += chunk.size
                app.changed()
                scan++
                if (remaining.isEmpty()) { deleting = false; fault = if (deletePermanent) "Deleted $deleteDone" else "Moved $deleteDone to trash" }
                else advance?.invoke()
            } else {
                deleting = false; remaining = emptyList()
                if (deleteDone > 0) fault = "Stopped after $deleteDone files"
            }
        }
        SideEffect {
            advance = {
                scope.launch {
                    val candidates = remaining.take(1000)
                    val valid = withContext(Dispatchers.IO) { candidates.filter { matchesMedia(contentResolver, it) } }
                    if (valid.size != candidates.size) {
                        deleting = false; remaining = emptyList(); fault = "Some files changed on this device. Nothing else was removed."
                    } else if (valid.isNotEmpty()) {
                        val uris = valid.map { Uri.parse(it.uri) }
                        runCatching {
                            val pending = if (deletePermanent) MediaStore.createDeleteRequest(contentResolver, uris)
                                else MediaStore.createTrashRequest(contentResolver, uris, true)
                            remove.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                        }.onFailure { deleting = false; remaining = emptyList(); fault = "Couldn't remove these files" }
                    } else deleting = false
                }
            }
        }
        LaunchedEffect(callbackUri) {
            val uri = callbackUri ?: return@LaunchedEffect
            signBusy = true
            try { if (app.auth.finish(uri)) { signedIn = true; profileAttempt++ } }
            catch (e: Exception) { if (e is CancellationException) throw e; fault = "Couldn't sign in. Try again." }
            finally { callback.value = null; signBusy = false }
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
            location = allowed(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
        LaunchedEffect(profile?.id, resumed, scan, permission) {
            if (profile == null || !permission) { library = emptyList(); libraryReady = false; return@LaunchedEffect }
            try { library = withContext(Dispatchers.IO) { scanMedia(contentResolver) }; libraryReady = true }
            catch (e: Exception) { if (e is CancellationException) throw e; fault = "Couldn't open your library"; libraryReady = true }
        }
        LaunchedEffect(sessionIssue) {
            sessionIssue?.let {
                if (it == 401) { app.auth.clear(); signedIn = false; fault = "Sign in again to resume" }
                else fault = "Upload paused. Try again."
                app.uploadIssue.value = null
            }
        }
        LaunchedEffect(profile?.id, updated) {
            val account = profile?.id ?: return@LaunchedEffect
            val snapshot = withContext(Dispatchers.IO) {
                Triple(app.db.batch()?.takeIf { it.account == account }, app.db.entries(), app.db.paths(account))
            }
            batch = snapshot.first; entries = if (batch != null) snapshot.second else emptyList(); uploaded = snapshot.third
        }
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(fault) { fault?.let { snackbar.showSnackbar(it); fault = null } }
        val dark = when (theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
        val isOled = dark && oled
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
            BackHandler(enabled = pick || album != null || (canSeeJob && !active), onBack = back)
            Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { inset ->
                Box(Modifier.fillMaxSize().padding(inset)) {
                    when {
                        account == null -> Welcome(signBusy, signedIn) {
                            if (signedIn) profileAttempt++ else if (!runCatching { open(app.auth.start()) }.getOrDefault(false)) fault = "Couldn't open Are.na"
                        }
                        canSeeJob && current != null -> JobScreen(current, entries, transfer, active, deleting, deleteDone, deleteTotal, back,
                            open = { open(Uri.parse(current.channel.url)) }, retry = {
                                if (!location) { sheet = "location" } else if (!starting) scope.launch {
                                    starting = true
                                    withContext(Dispatchers.IO) { if (!current.running) app.db.retry() }
                                    app.changed()
                                    runCatching { startForegroundService(Intent(this@MainActivity, UploadService::class.java)) }.onFailure { fault = "Couldn't start upload" }
                                    starting = false
                                }
                            }, trash = { forever ->
                                delete = DeletePlan(forever, entries.filter { it.status == Status.SENT && !it.removed },
                                    entries.filter { it.status == Status.BIG && !it.removed }, entries.filter { it.status in setOf(Status.FAILED, Status.UNKNOWN) && !it.removed })
                            })
                        pick -> Picker(app, account, back) { startTarget = it; sheet = if (location) "start" else "location" }
                        else -> Gallery(library, libraryReady, permission, { mediaPermission.launch(permissions) }, album,
                            { album = it }, selected, { selected = it }, uploaded, showUploaded, { showUploaded = it },
                            { sheet = it }, current != null, { jobView = true }, { pick = true })
                    }
                }
            }
            val target = startTarget
            when (sheet) {
                "appearance" -> Appearance(theme, oled, dismiss = { sheet = "" }, setTheme = { theme = it; app.settings.edit().putInt("theme", it).apply() },
                    setOled = { oled = it; app.settings.edit().putBoolean("oled", it).apply() })
                "account" -> account?.let {
                    Account(it, { sheet = "" }, { open(Uri.parse("https://www.are.na/${Uri.encode(it.slug)}")) }) {
                        sheet = ""; app.auth.clear(); profile = null; signedIn = false; selected = emptySet(); jobView = false; batch = null; entries = emptyList()
                    }
                }
                "location" -> AlertDialog(onDismissRequest = { sheet = ""; startTarget = null }, title = { Text("Keep original files") },
                    text = { Text("Allow photo location access so uploads keep every byte, including GPS if present.") },
                    dismissButton = { TextButton(onClick = { sheet = ""; startTarget = null }) { Text("Cancel") } },
                    confirmButton = { TextButton(onClick = { sheet = if (target == null) "" else "start"; locationPermission.launch(Manifest.permission.ACCESS_MEDIA_LOCATION) }) { Text("Allow") } })
                "start" -> if (target != null && account != null) AlertDialog(onDismissRequest = { sheet = ""; startTarget = null },
                    title = { Text("Upload to ${target.title}?") }, text = { if (target.visibility != "private") Text("This channel is visible to anyone. Original files can include GPS.") else Text("${selected.size} selected") },
                    dismissButton = { TextButton(onClick = { sheet = ""; startTarget = null }) { Text("Cancel") } }, confirmButton = {
                        TextButton(enabled = location && !starting, onClick = {
                            sheet = ""; startTarget = null
                            val items = library.filter { it.id in selected }
                            if (items.isNotEmpty()) scope.launch {
                                starting = true
                                withContext(Dispatchers.IO) { app.db.newBatch(account.id, target, items); app.recent(account.id, target) }
                                pick = false; jobView = true; selected = emptySet(); app.changed()
                                runCatching { startForegroundService(Intent(this@MainActivity, UploadService::class.java)) }.onFailure { fault = "Couldn't start upload" }
                                if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                starting = false
                            }
                        }) { Text("Upload") }
                    })
            }
            delete?.let { plan -> DeleteDialog(plan, { delete = null }) { list ->
                delete = null; deleteDone = 0; deleteTotal = list.size; deletePermanent = plan.permanent; remaining = list
                deleting = true; advance?.invoke()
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

@Composable private fun Appearance(theme: Int, oled: Boolean, dismiss: () -> Unit, setTheme: (Int) -> Unit, setOled: (Boolean) -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 20.dp)) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("Auto", "Light", "Dark").forEachIndexed { i, name ->
                    SegmentedButton(selected = theme == i, onClick = { setTheme(i) }, shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(name) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Black (OLED)", Modifier.weight(1f)); Switch(oled, setOled)
            }
        }
    }
}

@Composable private fun Account(profile: Profile, dismiss: () -> Unit, open: () -> Unit, logout: () -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(profile.avatar, Modifier.size(88.dp)); Spacer(Modifier.height(10.dp))
            Text(profile.username ?: profile.name, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = open) { Text("are.na/${profile.slug}") }
            FilledTonalButton(logout, Modifier.fillMaxWidth()) { Glyph(R.drawable.ic_logout); Spacer(Modifier.width(8.dp)); Text("Log out") }
        }
    }
}
