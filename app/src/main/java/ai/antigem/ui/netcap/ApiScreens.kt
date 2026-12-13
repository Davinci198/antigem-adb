package ai.antigem.ui.netcap

import ai.antigem.ui.components.launchOpenDocument
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.netcap.ApiClient
import ai.antigem.data.netcap.ApiRow
import ai.antigem.data.netcap.NetRow
import ai.antigem.i18n.L
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// ---------------------------------------------------------------------------------------------------------------------
// Environments
// ---------------------------------------------------------------------------------------------------------------------

/** Environments (Local / Staging / Prod…) and the workspace's globals: variables, secret ones hidden. */
@Composable
internal fun ApiEnvsScreen() {
    val host = LocalNetHost.current
    val scope = rememberCoroutineScope()
    var envs by remember { mutableStateOf<ApiClient.Envs?>(null) }
    var editing by remember { mutableStateOf<String?>(null) } // env id, "" new, "@globals"
    LaunchedEffect(ApiUi.tick) { envs = netTry { ApiClient.envs() } }
    val e = envs
    editing?.let { id ->
        EnvEditor(id, e) { editing = null; ApiUi.reload() }
        return
    }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(L.netcap.api.environments, onBack = host.back)
        if (e == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Hint(L.netcap.api.envsHint("{{name}}")) }
            item { NewRowButton(L.netcap.api.newEnvironment) { editing = "" } }
            items(e.list, key = { it.id }) { env ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(AppColors.card).clickable { editing = env.id }
                        .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(env.id == e.active, { scope.launch { netTry { ApiClient.envAction("select", env.id) }; ApiUi.reload() } })
                    Column(Modifier.weight(1f)) {
                        Text(env.name, color = AppColors.onBackground, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
                        Hint(L.netcap.api.varsCount(env.values.size))
                    }
                    Icon(Icons.Outlined.ChevronRight, null, tint = AppColors.textSecondary)
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(AppColors.card).clickable { editing = "@globals" }.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.Public, null, tint = AppColors.primary)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(L.netcap.api.globals, color = AppColors.onBackground, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
                        Hint(L.netcap.api.globalsHint(e.globals.size))
                    }
                    Icon(Icons.Outlined.ChevronRight, null, tint = AppColors.textSecondary)
                }
            }
        }
    }
}

@Composable
private fun EnvEditor(id: String, envs: ApiClient.Envs?, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val globals = id == "@globals"
    val env = envs?.list?.firstOrNull { it.id == id }
    var name by remember { mutableStateOf(env?.name.orEmpty()) }
    val rows = remember {
        mutableStateListOf<ApiRow>().apply {
            (if (globals) envs?.globals.orEmpty() else env?.values.orEmpty()).forEach { add(ApiRow(it.key, it.value, it.on, it.secret)) }
        }
    }
    var confirmDelete by remember { mutableStateOf(false) }
    fun save() {
        scope.launch {
            val values = JSONArray().apply { rows.filter { it.key.isNotBlank() }.forEach { put(it.json(withSecret = true)) } }
            val ok = netTry {
                if (globals) ApiClient.envAction("globals", data = JSONObject().put("values", values))
                else ApiClient.envAction("save", id, JSONObject().put("name", name.ifBlank { L.netcap.api.newEnvironment }).put("values", values))
            }
            if (ok != null) onDone()
        }
    }
    androidx.activity.compose.BackHandler { save() }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(if (globals) L.netcap.api.globals else name.ifEmpty { L.netcap.api.newEnvironment }, onBack = { save() }) {
            if (!globals && id.isNotEmpty()) IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, L.common.delete, tint = AppColors.danger) }
            TextButton(onClick = { save() }) { Text(L.common.save) }
        }
        if (!globals) OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(L.netcap.api.name) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
        Hint(L.netcap.api.envEditHint, Modifier.padding(horizontal = 14.dp, vertical = 2.dp))
        ApiRowsEditor(rows, L.netcap.api.addVariable, secrets = true)
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(L.netcap.api.deleteTitle(name)) },
            confirmButton = { TextButton(onClick = { confirmDelete = false; scope.launch { netTry { ApiClient.envAction("delete", id) }; onDone() } }) { Text(L.common.delete, color = AppColors.danger) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(L.common.cancel) } }
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// History
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ApiHistoryScreen() {
    val host = LocalNetHost.current
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<ApiClient.HistoryEntry>?>(null) }
    var workspace by remember { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick) {
        workspace = netTry { ApiClient.tree().workspace }.orEmpty()
        list = netTry { ApiClient.history() } ?: emptyList()
    }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(L.netcap.api.history, onBack = host.back) {
            if (!list.isNullOrEmpty()) TextButton(onClick = { scope.launch { netTry { ApiClient.clearHistory() }; tick++ } }) { Text(L.common.clear) }
        }
        val l = list
        if (l == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        if (l.isEmpty()) { EmptyState(Icons.Outlined.History, L.netcap.api.noHistory); return@Column }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 40.dp)) {
            items(l, key = { it.flow }) { h ->
                Row(
                    Modifier.fillMaxWidth().clickable { host.navigate(NetDest.Detail(h.flow, ApiClient.sessionOf(workspace))) }.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(h.method.take(6), color = methodColor(h.method), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 11.sp, modifier = Modifier.width(52.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.name.ifEmpty { h.url }, color = AppColors.onBackground, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            fmtDateTime(h.at) + " · " + fmtMs(h.ms) + " · " + fmtSize(h.size) +
                                (if (h.testsOk + h.testsFailed > 0) " · " + L.netcap.api.testsCount(h.testsOk, h.testsOk + h.testsFailed) else ""),
                            color = if (h.testsFailed > 0) AppColors.danger else AppColors.textSecondary, fontSize = 11.5.sp, maxLines = 1
                        )
                    }
                    if (h.status > 0) Tag("${h.status}", statusColor(h.status)) else Tag("✗", AppColors.danger)
                    if (h.id.isNotEmpty()) IconButton(onClick = { host.navigate(NetDest.ApiRequest(h.id, null)) }) {
                        Icon(Icons.Outlined.EditNote, L.common.open, tint = AppColors.textSecondary)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Runner
// ---------------------------------------------------------------------------------------------------------------------

/** Runs a collection or folder ([startId], or picked here): iterations, data file, delay, stop on failure. */
@Composable
internal fun ApiRunnerScreen(startId: String?) {
    val host = LocalNetHost.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tree by remember { mutableStateOf<ApiClient.Tree?>(null) }
    var target by remember { mutableStateOf(startId) }
    var iterations by remember { mutableStateOf("1") }
    var delayMs by remember { mutableStateOf("0") }
    var stopOnFail by remember { mutableStateOf(false) }
    var dataFile by remember { mutableStateOf<String?>(null) }
    var run by remember { mutableStateOf<ApiClient.Run?>(null) }
    var runId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { tree = netTry { ApiClient.tree() } }
    // follow a running run
    LaunchedEffect(runId) {
        val id = runId ?: return@LaunchedEffect
        while (true) {
            val r = netTry { ApiClient.run(id) } ?: break
            run = r
            if (!r.running) break
            delay(400)
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            dataFile = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context), ".antigem/apis/files").apply { mkdirs() }
                    val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "data.csv"
                    val dst = File(dir, "data-" + name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                    context.contentResolver.openInputStream(uri)?.use { i -> dst.outputStream().use { i.copyTo(it) } }
                    dst.absolutePath
                }.getOrNull()
            }
        }
    }
    fun containers(items: List<ApiClient.Item>, depth: Int, out: MutableList<Pair<ApiClient.Item, Int>>) {
        items.forEach { i -> if (!i.isRequest) { out += i to depth; containers(i.children, depth + 1, out) } }
    }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(L.netcap.api.runner, onBack = host.back) {
            val r = run
            if (r?.running == true) TextButton(onClick = { scope.launch { netTry { ApiClient.stopRun(r.run) } } }) { Text(L.common.stop, color = AppColors.danger) }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                NetCard(L.netcap.api.whatToRun) {
                    val all = remember(tree) { ArrayList<Pair<ApiClient.Item, Int>>().also { containers(tree?.items.orEmpty(), 0, it) } }
                    if (all.isEmpty()) Hint(L.netcap.api.nothingToRun)
                    all.forEach { (i, depth) ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { target = i.id }.padding(start = (depth * 16).dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(target == i.id, { target = i.id })
                            Icon(if (i.kind == "collection") Icons.Outlined.Inventory2 else Icons.Outlined.Folder, null,
                                tint = if (i.kind == "collection") AppColors.primary else AppColors.warning, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(i.name, color = AppColors.onBackground, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            item {
                NetCard(L.netcap.api.runOptions) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(iterations, { iterations = it.filter(Char::isDigit).take(4) }, singleLine = true, label = { Text(L.netcap.api.iterations) }, modifier = Modifier.weight(1f))
                        OutlinedTextField(delayMs, { delayMs = it.filter(Char::isDigit).take(6) }, singleLine = true, label = { Text(L.netcap.api.delayMs) }, modifier = Modifier.weight(1f))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(stopOnFail, { stopOnFail = it })
                        Text(L.netcap.api.stopOnFail, color = AppColors.onBackground, fontSize = 13.5.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { picker.launchOpenDocument(context, "text/*", "application/json", "*/*") }) { Text(L.netcap.api.dataFile) }
                        Spacer(Modifier.width(8.dp))
                        Text(dataFile?.substringAfterLast('/') ?: L.netcap.api.noDataFile, color = AppColors.textSecondary, fontSize = 12.5.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (dataFile != null) IconButton(onClick = { dataFile = null }) { Icon(Icons.Outlined.Close, L.common.remove) }
                    }
                    Hint(L.netcap.api.dataFileHint("{{column}}"))
                    Spacer(Modifier.height(4.dp))
                    Button(enabled = target != null && run?.running != true, onClick = {
                        scope.launch {
                            run = null
                            runId = netTry { ApiClient.startRun(target!!, iterations.toIntOrNull()?.coerceAtLeast(1) ?: 1, delayMs.toIntOrNull() ?: 0, stopOnFail, dataFile) }
                        }
                    }) {
                        Icon(Icons.Outlined.PlayArrow, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(L.netcap.api.startRun)
                    }
                }
            }
            run?.let { r ->
                item {
                    NetCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (r.running) L.netcap.api.running(r.done, r.total) else L.netcap.api.runDone(r.passed, r.failed),
                                color = AppColors.onBackground, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)
                            )
                            if (r.failed > 0) Tag(L.netcap.api.failedCount(r.failed), AppColors.danger, filled = true)
                        }
                        LinearProgressIndicator(
                            progress = { if (r.total > 0) r.done.toFloat() / r.total else 0f }, modifier = Modifier.fillMaxWidth(),
                            color = if (r.failed > 0) AppColors.danger else AppColors.success
                        )
                    }
                }
                items(r.results.size) { i ->
                    val x = r.results[i]
                    val failed = x.tests.count { !it.ok } + if (x.error.isNotEmpty()) 1 else 0
                    var open by remember { mutableStateOf(false) }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(AppColors.card).clickable { open = !open }.padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (failed == 0) Icons.Outlined.CheckCircle else Icons.Outlined.Cancel, null,
                                tint = if (failed == 0) AppColors.success else AppColors.danger, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(x.name + if (r.results.any { it.iteration > 1 }) "  #${x.iteration}" else "", color = AppColors.onBackground, fontSize = 13.5.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(if (x.status > 0) "${x.status} · ${fmtMs(x.ms)}" else "✗", color = AppColors.textSecondary, fontSize = 12.sp)
                        }
                        if (open) {
                            if (x.error.isNotEmpty()) Text(x.error, color = AppColors.danger, fontSize = 12.sp, fontFamily = Mono)
                            x.tests.forEach { t ->
                                Text((if (t.ok) "✓ " else "✗ ") + t.name + if (t.error.isNotEmpty()) " — ${t.error}" else "",
                                    color = if (t.ok) AppColors.success else AppColors.danger, fontSize = 12.sp)
                            }
                            if (x.flow > 0) TextButton(onClick = { host.navigate(NetDest.Detail(x.flow, ApiClient.sessionOf(tree?.workspace.orEmpty()))) }) { Text(L.netcap.api.openFull) }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Import
// ---------------------------------------------------------------------------------------------------------------------

/** Paste or pick: a Postman collection / environment, OpenAPI (JSON or YAML), a cURL command or a HAR file. */
@Composable
internal fun ApiImportScreen(into: String?) {
    val host = LocalNetHost.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<String?>(null) }
    var format by remember { mutableStateOf("auto") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<List<String>, List<String>>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            file = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "api_import").apply { mkdirs() }
                    val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "import.json"
                    val dst = File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                    context.contentResolver.openInputStream(uri)?.use { i -> dst.outputStream().use { i.copyTo(it) } }
                    dst.absolutePath
                }.getOrNull()
            }
            if (file != null) text = ""
        }
    }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(L.netcap.api.importAction, onBack = host.back)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Hint(L.netcap.api.importHint)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("auto" to L.netcap.api.formatAuto, "postman" to "Postman", "postman_env" to L.netcap.api.formatPostmanEnv,
                    "openapi" to "OpenAPI", "curl" to "cURL", "har" to "HAR").forEach { (f, label) -> ToggleChip(label, format == f) { format = f } }
            }
            OutlinedButton(onClick = { picker.launchOpenDocument(context, "*/*") }) {
                Icon(Icons.Outlined.AttachFile, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(L.netcap.api.pickFile)
            }
            file?.let { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(f.substringAfterLast('/'), color = AppColors.onBackground, fontFamily = Mono, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = { file = null }) { Icon(Icons.Outlined.Close, L.common.remove) }
                }
            }
            if (file == null) OutlinedTextField(
                text, { text = it }, label = { Text(L.netcap.api.pasteHere) }, minLines = 6, maxLines = 14,
                textStyle = TextStyle(fontFamily = Mono, fontSize = 12.sp), modifier = Modifier.fillMaxWidth()
            )
            Button(enabled = !busy && (file != null || text.isNotBlank()), onClick = {
                busy = true
                scope.launch {
                    result = netTry { ApiClient.import(format, if (file == null) text else null, file, into) }
                    busy = false
                    if (result != null) ApiUi.reload()
                }
            }) { Text(L.netcap.api.importAction) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            result?.let { (created, warnings) ->
                NetCard {
                    Text(L.netcap.api.imported(created.size), color = AppColors.success, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    warnings.take(20).forEach { Text("• $it", color = AppColors.warning, fontSize = 12.5.sp) }
                    TextButton(onClick = { host.back() }) { Text(L.common.done) }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Workspaces
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ApiWorkspacesScreen() {
    val host = LocalNetHost.current
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<ApiClient.Workspace>?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var naming by remember { mutableStateOf<ApiClient.Workspace?>(null) } // id "" = new
    var deleting by remember { mutableStateOf<ApiClient.Workspace?>(null) }
    LaunchedEffect(tick) { list = netTry { ApiClient.workspaces() } }
    fun act(action: String, id: String = "", name: String = "") {
        scope.launch { netTry { ApiClient.workspaceAction(action, id, name) }; tick++; ApiUi.reload() }
    }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(L.netcap.api.workspaces, onBack = host.back)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Hint(L.netcap.api.workspacesHint) }
            item { NewRowButton(L.netcap.api.newWorkspace) { naming = ApiClient.Workspace("", "", false) } }
            items(list.orEmpty(), key = { it.id }) { w ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(AppColors.card).clickable { act("select", w.id) }.padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(w.selected, { act("select", w.id) })
                    Text(w.name, color = AppColors.onBackground, fontSize = 14.5.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = { naming = w }) { Icon(Icons.Outlined.DriveFileRenameOutline, L.netcap.api.rename, tint = AppColors.textSecondary) }
                    if (!w.selected) IconButton(onClick = { deleting = w }) { Icon(Icons.Outlined.Delete, L.common.delete, tint = AppColors.danger) }
                }
            }
        }
    }
    naming?.let { w ->
        var name by remember(w) { mutableStateOf(w.name) }
        AlertDialog(
            onDismissRequest = { naming = null },
            title = { Text(if (w.id.isEmpty()) L.netcap.api.newWorkspace else L.netcap.api.rename) },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(L.netcap.api.name) }) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    naming = null
                    if (w.id.isEmpty()) act("create", name = name.trim()) else act("rename", w.id, name.trim())
                }) { Text(L.common.save) }
            },
            dismissButton = { TextButton(onClick = { naming = null }) { Text(L.common.cancel) } }
        )
    }
    deleting?.let { w ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(L.netcap.api.deleteTitle(w.name)) },
            text = { Text(L.netcap.api.deleteWorkspaceText) },
            confirmButton = { TextButton(onClick = { deleting = null; act("delete", w.id) }) { Text(L.common.delete, color = AppColors.danger) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(L.common.cancel) } }
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Traffic → "Save to APIs"
// ---------------------------------------------------------------------------------------------------------------------

/** A captured request saved into a collection or folder of the APIs tab. */
@Composable
internal fun SaveToApisDialog(r: NetRow, onDismiss: () -> Unit) {
    val host = LocalNetHost.current
    val scope = rememberCoroutineScope()
    var tree by remember { mutableStateOf<ApiClient.Tree?>(null) }
    var name by remember { mutableStateOf("${r.method} ${r.path.ifEmpty { "/" }}".take(80)) }
    var target by remember { mutableStateOf<String?>(null) }
    var newCollection by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        tree = netTry { ApiClient.tree() }
        target = tree?.items?.firstOrNull()?.id
    }
    val lines = remember(tree) {
        val out = ArrayList<Pair<ApiClient.Item, Int>>()
        fun walk(list: List<ApiClient.Item>, d: Int) { list.forEach { i -> if (!i.isRequest) { out += i to d; walk(i.children, d + 1) } } }
        walk(tree?.items.orEmpty(), 0)
        out
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L.netcap.api.saveToApis) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(L.netcap.api.name) }, modifier = Modifier.fillMaxWidth())
                Hint(L.netcap.api.saveInto)
                lines.forEach { (i, d) ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { target = i.id }.padding(start = (d * 14).dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(target == i.id, { target = i.id })
                        Text(i.name, color = AppColors.onBackground, fontSize = 13.5.sp)
                    }
                }
                Row(Modifier.fillMaxWidth().clickable { target = "" }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(target == "", { target = "" })
                    OutlinedTextField(newCollection, { newCollection = it; target = "" }, singleLine = true, label = { Text(L.netcap.api.newCollection) }, modifier = Modifier.weight(1f))
                }
            }
        },
        confirmButton = {
            TextButton(enabled = target != null && (target != "" || newCollection.isNotBlank()), onClick = {
                scope.launch {
                    val into = target!!.ifEmpty {
                        netTry { ApiClient.saveItem("collection", JSONObject().put("name", newCollection.trim()), parent = "") } ?: return@launch
                    }
                    val id = netTry { ApiClient.fromFlow(r.id, into, name) } ?: return@launch
                    ApiUi.reload()
                    onDismiss()
                    AppToastHelper.showToast(L.netcap.api.savedToApis)
                    host.navigate(NetDest.ApiRequest(id, null))
                }
            }) { Text(L.common.save) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(L.common.cancel) } }
    )
}

// ---------------------------------------------------------------------------------------------------------------------
// Collection / folder settings: auth, variables, scripts and notes its requests inherit
// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun ApiFolderScreen(id: String) {
    val host = LocalNetHost.current
    val scope = rememberCoroutineScope()
    val d = remember { ai.antigem.data.netcap.ApiDraft() }
    var raw by remember { mutableStateOf<JSONObject?>(null) }
    val vars = remember { mutableStateListOf<ApiRow>() }
    var kind by remember { mutableStateOf("folder") }
    var part by remember { mutableIntStateOf(0) } // 0 auth, 1 variables, 2 scripts, 3 notes
    LaunchedEffect(id) {
        val o = netTry { ai.antigem.data.netcap.NetcapApi.get("/v1/api/item", mapOf("id" to id)) } ?: return@LaunchedEffect
        kind = o.optString("kind", "folder")
        val data = o.optJSONObject("data") ?: JSONObject()
        raw = data
        d.load(JSONObject(data.toString()).put("docs", data.optString("description")))
        vars.clear(); ai.antigem.data.netcap.objectsOf(data.optJSONArray("variables")).forEach { vars.add(ApiRow.parse(it)) }
    }
    fun save() {
        val base = raw ?: return
        val dj = d.toJson()
        val out = JSONObject(base.toString())
            .put("name", d.name)
            .put("description", d.docs)
            .put("auth", dj.getJSONObject("auth"))
            .put("scripts", dj.getJSONObject("scripts"))
        if (kind == "collection") out.put("variables", JSONArray().apply { vars.filter { it.key.isNotBlank() }.forEach { put(it.json(withSecret = true)) } })
        scope.launch { if (netTry { ApiClient.saveItem(kind, out, id = id) } != null) { ApiUi.reload(); host.back() } }
    }
    Column(Modifier.fillMaxSize()) {
        NetTopBar(d.name.ifEmpty { "…" }, subtitle = L.netcap.api.folderSettings, onBack = host.back) {
            TextButton(enabled = raw != null, onClick = { save() }) { Text(L.common.save) }
        }
        if (raw == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        Hint(L.netcap.api.folderSettingsHint, Modifier.padding(horizontal = 14.dp, vertical = 2.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleChip(L.netcap.api.tabAuth, part == 0) { part = 0 }
            if (kind == "collection") ToggleChip(L.netcap.api.variables, part == 1) { part = 1 }
            ToggleChip(L.netcap.api.tabScripts, part == 2) { part = 2 }
            ToggleChip(L.netcap.api.notes, part == 3) { part = 3 }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (part) {
                0 -> ApiAuthEditor(d, folder = true)
                1 -> ApiRowsEditor(vars, L.netcap.api.addVariable, secrets = true)
                2 -> ApiScriptsEditor(d)
                else -> Column(Modifier.fillMaxSize().padding(12.dp)) {
                    OutlinedTextField(d.docs, { d.docs = it }, label = { Text(L.netcap.api.docsHint) }, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}
