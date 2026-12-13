package ai.antigem.ui.netcap

import ai.antigem.ui.components.launchOpenDocument
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import ai.antigem.data.netcap.ApiClient
import ai.antigem.data.netcap.ApiDraft
import ai.antigem.data.netcap.ApiRow
import ai.antigem.data.netcap.NetFlow
import ai.antigem.data.netcap.NetcapApi
import ai.antigem.i18n.L
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.ide.CodeEditorView
import ai.antigem.ui.ide.EditorThemeColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** What the APIs tab keeps while the app runs: open folders, the last answer per request, a reload tick. */
internal object ApiUi {
    val expanded = mutableStateMapOf<String, Boolean>()
    /** The last answer of each request id ("" key: a new, unsaved request). */
    val lastResult = mutableStateMapOf<String, ApiClient.SendResult>()
    var tick by mutableIntStateOf(0)
    /** The request screen's tab, kept for the next request (like the flow detail's). */
    var tab by mutableIntStateOf(0)
    fun reload() { tick++ }
}

private enum class ApiTab { PARAMS, HEADERS, BODY, AUTH, SCRIPTS, SETTINGS, DOCS, RESPONSE }

/** `{{variables}}` shown in colour in the URL and other fields. */
private class VarHighlight(private val color: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val s = text.text
        if (!s.contains("{{")) return TransformedText(text, OffsetMapping.Identity)
        val out = buildAnnotatedString {
            append(s)
            Regex("\\{\\{[^{}]*\\}\\}").findAll(s).forEach { addStyle(SpanStyle(color = color, fontWeight = FontWeight.SemiBold), it.range.first, it.range.last + 1) }
        }
        return TransformedText(out, OffsetMapping.Identity)
    }
}

/**
 * One saved request ([id]) or a new one in [parent]: method + URL, then swipeable tabs (Params, Headers, Body, Auth,
 * Scripts, Settings, Docs, Response). Send works with unsaved changes; Save writes the request's file.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ApiRequestScreen(id: String?, parent: String?, prefill: JSONObject? = null) {
    val host = LocalNetHost.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val d = remember { ApiDraft() }
    var itemId by remember { mutableStateOf(id) }
    var loaded by remember { mutableStateOf(id == null) }
    var sending by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var askName by remember { mutableStateOf(false) }
    var askLeave by remember { mutableStateOf(false) }
    val resultKey = itemId ?: ""
    LaunchedEffect(id) {
        if (id != null) {
            netTry { d.load(ApiClient.item(id)) }
            loaded = true
        } else {
            d.load(prefill ?: JSONObject().put("name", L.netcap.api.newRequestName).put("method", "GET").put("url", "https://"))
            d.savedJson = "" // a new request counts as unsaved
        }
    }
    val tabs = ApiTab.entries
    val pager = rememberPagerState(initialPage = ApiUi.tab.coerceIn(0, tabs.size - 1)) { tabs.size }
    LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { ApiUi.tab = it } }

    suspend fun save(): Boolean {
        val data = d.toJson()
        val newId = netTry { ApiClient.saveItem("request", data, id = itemId, parent = if (itemId == null) parent else null) } ?: return false
        // a rename can give the file a new name (= a new id): the last answer moves with it
        val old = itemId ?: ""
        if (old != newId) ApiUi.lastResult[old]?.let { ApiUi.lastResult[newId] = it }
        itemId = newId
        d.savedJson = data.toString()
        ApiUi.reload()
        return true
    }

    fun send() {
        if (sending) return
        sending = true
        scope.launch {
            val r = netTry { ApiClient.send(itemId, d.toJson()) }
            sending = false
            if (r != null) {
                ApiUi.lastResult[resultKey] = r
                pager.animateScrollToPage(ApiTab.RESPONSE.ordinal)
            }
        }
    }

    // Back with unsaved changes asks first
    androidx.activity.compose.BackHandler(enabled = loaded && d.dirty && !askLeave) { askLeave = true }

    Column(Modifier.fillMaxSize()) {
        NetTopBar(
            title = d.name.ifEmpty { L.netcap.api.newRequestName },
            subtitle = if (d.dirty) L.netcap.api.unsaved else null,
            onBack = { if (d.dirty) askLeave = true else host.back() }
        ) {
            TextButton(enabled = loaded && (d.dirty || itemId == null), onClick = { if (itemId == null && d.name.isBlank()) askName = true else scope.launch { save() } }) {
                Text(L.common.save)
            }
            Button(
                onClick = { send() }, enabled = loaded && !sending,
                contentPadding = PaddingValues(horizontal = 14.dp), modifier = Modifier.padding(end = 2.dp)
            ) {
                if (sending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                else Icon(Icons.Outlined.Send, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(L.netcap.api.send)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, L.common.more, tint = AppColors.onBackground) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(L.netcap.api.rename) }, leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, null) },
                        onClick = { menu = false; askName = true })
                    if (itemId != null) DropdownMenuItem(text = { Text(L.netcap.api.duplicate) }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) }, onClick = {
                        menu = false
                        scope.launch { netTry { ApiClient.duplicate(itemId!!) }?.let { ApiUi.reload(); host.navigate(NetDest.ApiRequest(it, null)) } }
                    })
                    DropdownMenuItem(text = { Text(L.netcap.ui.copyCurl) }, leadingIcon = { Icon(Icons.Outlined.Terminal, null) }, onClick = {
                        menu = false
                        scope.launch { copyApiCode(context, itemId, d, resultKey, "curl") }
                    })
                    DropdownMenuItem(text = { Text(L.netcap.ui.copyPython) }, leadingIcon = { Icon(Icons.Outlined.Code, null) }, onClick = {
                        menu = false
                        scope.launch { copyApiCode(context, itemId, d, resultKey, "python") }
                    })
                    if (itemId != null) DropdownMenuItem(text = { Text(L.common.delete, color = AppColors.danger) }, leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = AppColors.danger) }, onClick = {
                        menu = false
                        scope.launch { netTry { ApiClient.delete(itemId!!) }?.let { ApiUi.reload(); host.back() } }
                    })
                }
            }
        }
        if (!loaded) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return@Column }
        UrlBar(d)
        ScrollableTabRow(
            selectedTabIndex = pager.currentPage, edgePadding = 8.dp, containerColor = Color.Transparent, contentColor = AppColors.primary,
            divider = { HorizontalDivider(color = AppColors.border) }
        ) {
            tabs.forEachIndexed { i, t ->
                val last = ApiUi.lastResult[resultKey]
                Tab(selected = pager.currentPage == i, onClick = { scope.launch { pager.animateScrollToPage(i) } }, text = {
                    Text(
                        when (t) {
                            ApiTab.PARAMS -> L.netcap.api.tabParams + countOf(d.params.count { it.on && it.key.isNotBlank() })
                            ApiTab.HEADERS -> L.netcap.api.tabHeaders + countOf(d.headers.count { it.on && it.key.isNotBlank() })
                            ApiTab.BODY -> L.netcap.api.tabBody + if (d.bodyMode != "none") " •" else ""
                            ApiTab.AUTH -> L.netcap.api.tabAuth
                            ApiTab.SCRIPTS -> L.netcap.api.tabScripts + if (d.preScript.isNotBlank() || d.testScript.isNotBlank()) " •" else ""
                            ApiTab.SETTINGS -> L.netcap.api.tabSettings
                            ApiTab.DOCS -> L.netcap.api.tabDocs
                            ApiTab.RESPONSE -> if (last == null) L.netcap.api.tabResponse else L.netcap.api.tabResponse + " " + (if (last.status > 0) "${last.status}" else "✗")
                        },
                        fontSize = 13.sp, maxLines = 1,
                        color = if (t == ApiTab.RESPONSE && last != null) statusColor(last.status, last.error) else Color.Unspecified
                    )
                })
            }
        }
        HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth(), beyondViewportPageCount = 0, key = { tabs[it] }) { page ->
            when (tabs[page]) {
                ApiTab.PARAMS -> ParamsTab(d)
                ApiTab.HEADERS -> ApiRowsEditor(d.headers, L.netcap.ui.addHeader, suggestions = listOf("Content-Type", "Authorization", "Accept", "User-Agent", "Cookie"))
                ApiTab.BODY -> ApiBodyTab(d)
                ApiTab.AUTH -> ApiAuthTab(d)
                ApiTab.SCRIPTS -> ApiScriptsTab(d)
                ApiTab.SETTINGS -> ApiSettingsTab(d)
                ApiTab.DOCS -> Column(Modifier.fillMaxSize().padding(12.dp)) {
                    OutlinedTextField(d.docs, { d.docs = it }, label = { Text(L.netcap.api.docsHint) }, modifier = Modifier.fillMaxSize())
                }
                ApiTab.RESPONSE -> ApiResponseTab(ApiUi.lastResult[resultKey], sending)
            }
        }
    }

    if (askName) {
        var name by remember { mutableStateOf(d.name) }
        AlertDialog(
            onDismissRequest = { askName = false },
            title = { Text(L.netcap.api.rename) },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(L.netcap.api.name) }) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    d.name = name.trim(); askName = false
                    scope.launch { save() }
                }) { Text(L.common.save) }
            },
            dismissButton = { TextButton(onClick = { askName = false }) { Text(L.common.cancel) } }
        )
    }
    if (askLeave) {
        AlertDialog(
            onDismissRequest = { askLeave = false },
            title = { Text(L.netcap.api.unsavedTitle) },
            text = { Text(L.netcap.api.unsavedText) },
            confirmButton = { TextButton(onClick = { askLeave = false; scope.launch { if (save()) host.back() } }) { Text(L.common.save) } },
            dismissButton = {
                Row {
                    TextButton(onClick = { askLeave = false }) { Text(L.common.cancel) }
                    TextButton(onClick = { askLeave = false; d.savedJson = d.toJson().toString(); host.back() }) { Text(L.netcap.api.discard, color = AppColors.danger) }
                }
            }
        )
    }
}

private fun countOf(n: Int) = if (n > 0) " $n" else ""

/** cURL / Python of this request: of the last send (exactly what went out), else exported from the saved request. */
private suspend fun copyApiCode(context: android.content.Context, id: String?, d: ApiDraft, resultKey: String, lang: String) {
    val last = ApiUi.lastResult[resultKey]
    if (last != null && last.flow > 0 && !d.dirty) {
        netTry { copyFlowCode(context, last.flow, lang, last.session) }
        return
    }
    if (id == null || d.dirty) { AppToastHelper.showToast(L.netcap.api.sendFirstForCode); return }
    netTry {
        val r = ApiClient.export(id, lang)
        val text = withContext(Dispatchers.IO) { File(r.getString("path")).readText() }
        copyText(context, lang, text)
    }
}

/** Method and URL; `{{variables}}` in colour. */
@Composable
private fun UrlBar(d: ApiDraft) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.Top) {
        var open by remember { mutableStateOf(false) }
        Box {
            Box(
                Modifier.clip(RoundedCornerShape(10.dp)).background(methodColor(d.method).copy(alpha = 0.15f)).clickable { open = true }
                    .padding(horizontal = 12.dp, vertical = 11.dp)
            ) { Text(d.method.ifEmpty { "GET" }, color = methodColor(d.method), fontFamily = Mono, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").forEach { m ->
                    DropdownMenuItem(text = { Text(m, fontFamily = Mono, color = methodColor(m)) }, onClick = { d.method = m; open = false })
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(AppColors.fill).padding(horizontal = 10.dp, vertical = 10.dp)) {
            if (d.url.isEmpty()) Text("https://api.example.com/v1/{{path}}", color = AppColors.textSecondary, fontFamily = Mono, fontSize = 13.sp)
            BasicTextField(
                d.url, { d.url = it.replace("\n", "") },
                textStyle = TextStyle(color = AppColors.onBackground, fontFamily = Mono, fontSize = 13.sp),
                visualTransformation = VarHighlight(AppColors.syntaxKeyword),
                cursorBrush = SolidColor(AppColors.primary), maxLines = 4, modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** Params: extra query values (added to the URL when sent); a URL's own query can be moved here. */
@Composable
private fun ParamsTab(d: ApiDraft) {
    Column(Modifier.fillMaxSize()) {
        if (d.url.contains('?')) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Hint(L.netcap.api.queryInUrl, Modifier.weight(1f))
                TextButton(onClick = {
                    val q = d.url.substringAfter('?', "")
                    d.url = d.url.substringBefore('?')
                    q.split('&').filter { it.isNotEmpty() }.forEach { p ->
                        val k = java.net.URLDecoder.decode(p.substringBefore('='), "UTF-8")
                        val v = if (p.contains('=')) java.net.URLDecoder.decode(p.substringAfter('='), "UTF-8") else ""
                        d.params.add(ApiRow(k, v))
                    }
                }) { Text(L.netcap.api.moveToParams) }
            }
        }
        ApiRowsEditor(d.params, L.netcap.api.addParam)
    }
}

/** Key / value rows with on/off and remove; [suggestions] as quick-add chips; [secrets]: a hide toggle per row. */
@Composable
internal fun ApiRowsEditor(
    rows: MutableList<ApiRow>, addText: String, suggestions: List<String> = emptyList(),
    secrets: Boolean = false, files: Boolean = false, onPickFile: ((ApiRow) -> Unit)? = null
) {
    val vars = VarHighlight(AppColors.syntaxKeyword)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 6.dp, end = 6.dp, bottom = 96.dp)) {
        if (suggestions.isNotEmpty()) item {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                suggestions.forEach { s -> ToggleChip("+ $s", false) { rows.add(ApiRow(s, "")) } }
            }
        }
        itemsIndexed(rows, key = { _, r -> System.identityHashCode(r) }) { _, r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(r.on, { r.on = it })
                Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(AppColors.fill).padding(horizontal = 8.dp, vertical = 6.dp)) {
                    Box {
                        if (r.key.isEmpty()) Text(L.netcap.api.key, color = AppColors.textSecondary, fontFamily = Mono, fontSize = 12.5.sp)
                        BasicTextField(r.key, { r.key = it.replace("\n", "") }, singleLine = true,
                            textStyle = TextStyle(color = AppColors.syntaxAttribute, fontFamily = Mono, fontSize = 12.5.sp),
                            cursorBrush = SolidColor(AppColors.primary), modifier = Modifier.fillMaxWidth())
                    }
                    if (files && r.type == "file") {
                        Text(r.file.ifEmpty { L.netcap.api.noFile }.substringAfterLast('/'), color = AppColors.onBackground, fontFamily = Mono, fontSize = 12.5.sp,
                            modifier = Modifier.clickable { onPickFile?.invoke(r) })
                    } else Box {
                        if (r.value.isEmpty()) Text(L.netcap.api.value, color = AppColors.textSecondary, fontFamily = Mono, fontSize = 12.5.sp)
                        BasicTextField(r.value, { r.value = it.replace("\n", "") },
                            textStyle = TextStyle(color = AppColors.onBackground, fontFamily = Mono, fontSize = 12.5.sp),
                            visualTransformation = if (secrets && r.secret) androidx.compose.ui.text.input.PasswordVisualTransformation() else vars,
                            cursorBrush = SolidColor(AppColors.primary), modifier = Modifier.fillMaxWidth())
                    }
                }
                if (files) {
                    IconButton(onClick = { r.type = if (r.type == "file") "text" else "file"; if (r.type == "file" && r.file.isEmpty()) onPickFile?.invoke(r) }) {
                        Icon(if (r.type == "file") Icons.Outlined.AttachFile else Icons.Outlined.TextFields, L.netcap.api.textOrFile,
                            tint = if (r.type == "file") AppColors.primary else AppColors.textSecondary)
                    }
                }
                if (secrets) {
                    IconButton(onClick = { r.secret = !r.secret }) {
                        Icon(if (r.secret) Icons.Outlined.Lock else Icons.Outlined.LockOpen, L.netcap.api.secret,
                            tint = if (r.secret) AppColors.warning else AppColors.textSecondary)
                    }
                }
                IconButton(onClick = { rows.remove(r) }) { Icon(Icons.Filled.Close, L.common.remove, tint = AppColors.textSecondary) }
            }
        }
        item {
            TextButton(onClick = { rows.add(ApiRow()) }) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text(addText) }
        }
    }
}

/** A code editor bound to a text (JSON, JavaScript, GraphQL); [onChange] gets every edit. */
@Composable
internal fun ApiCodeEditor(fileName: String, text: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val theme = EditorThemeColors.fromAppTheme()
    val current by rememberUpdatedState(onChange)
    AndroidView(
        factory = { ctx ->
            CodeEditorView(ctx).also { v ->
                v.applyThemeColors(theme)
                v.setFile(fileName, text)
                v.onContentChangeListener = { t -> current(t) }
            }
        },
        update = { v -> v.applyThemeColors(theme); v.updateContentIfDifferent(text) },
        onRelease = { v -> v.onContentChangeListener = null },
        modifier = modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp).clip(RoundedCornerShape(10.dp))
    )
}

/** Copies a picked file into the workspace's files folder (the engine reads it from there when sending). */
private suspend fun importPicked(context: android.content.Context, uri: android.net.Uri): String? = withContext(Dispatchers.IO) {
    runCatching {
        val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "file.bin"
        val dir = File(ai.antigem.data.local.LocalEnvironmentManager.getHomeDir(context), ".antigem/apis/files").apply { mkdirs() }
        val dst = File(dir, System.currentTimeMillis().toString(36) + "-" + name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        context.contentResolver.openInputStream(uri)?.use { input -> dst.outputStream().use { input.copyTo(it) } } ?: return@runCatching null
        dst.absolutePath
    }.getOrNull()
}

@Composable
private fun ApiBodyTab(d: ApiDraft) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pickFor by remember { mutableStateOf<ApiRow?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val path = importPicked(context, uri) ?: return@launch
            val row = pickFor
            if (row != null) { row.file = path; row.type = "file"; if (row.key.isBlank()) row.key = "file" } else d.bodyFile = path
            pickFor = null
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "none" to L.netcap.ui.bodyNone, "json" to "JSON", "raw" to L.netcap.ui.bodyText, "urlencoded" to L.netcap.api.bodyForm,
                "multipart" to L.netcap.api.bodyMultipart, "file" to L.netcap.ui.bodyFile, "graphql" to "GraphQL"
            ).forEach { (m, label) -> ToggleChip(label, d.bodyMode == m) { d.bodyMode = m } }
        }
        when (d.bodyMode) {
            "none" -> Hint(L.netcap.api.noBody, Modifier.padding(14.dp))
            "json", "raw" -> {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (d.bodyMode == "json") TextButton(onClick = {
                        val t = d.bodyRaw
                        scope.launch {
                            val p = withContext(Dispatchers.Default) { prettyMaybe(t) }
                            if (p != t) d.bodyRaw = p
                        }
                    }) { Icon(Icons.Outlined.DataObject, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(L.netcap.ui.formatJson) }
                    else OutlinedTextField(d.bodyContentType, { d.bodyContentType = it.trim() }, singleLine = true, label = { Text("Content-Type") },
                        placeholder = { Text("text/plain") }, modifier = Modifier.weight(1f).padding(horizontal = 6.dp))
                    Spacer(Modifier.weight(if (d.bodyMode == "json") 1f else 0.01f))
                    Hint(fmtSize(d.bodyRaw.length.toLong()))
                }
                if (d.bodyRaw.length > EDITOR_MAX) {
                    Hint(L.netcap.ui.tooBigForEditor(fmtSize(d.bodyRaw.length.toLong()), fmtSize(EDITOR_MAX)), Modifier.padding(14.dp), color = AppColors.warning)
                } else {
                    ApiCodeEditor(if (d.bodyMode == "json") "body.json" else "body.txt", d.bodyRaw, { d.bodyRaw = it }, Modifier.weight(1f))
                }
            }
            "urlencoded" -> ApiRowsEditor(d.form, L.netcap.api.addField)
            "multipart" -> ApiRowsEditor(d.form, L.netcap.api.addField, files = true, onPickFile = { r -> pickFor = r; picker.launchOpenDocument(context, "*/*") })
            "file" -> Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(L.netcap.api.fileBodyHint)
                OutlinedButton(onClick = { pickFor = null; picker.launchOpenDocument(context, "*/*") }) {
                    Icon(Icons.Outlined.AttachFile, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(L.netcap.api.pickFile)
                }
                if (d.bodyFile.isNotEmpty()) {
                    val f = remember(d.bodyFile) { File(d.bodyFile) }
                    Text(f.name, color = AppColors.onBackground, fontFamily = Mono, fontSize = 13.sp)
                    Hint(if (f.isFile) fmtSize(f.length()) else L.netcap.ui.fileMissing, color = if (f.isFile) AppColors.textSecondary else AppColors.danger)
                }
            }
            "graphql" -> Column(Modifier.fillMaxSize()) {
                Hint(L.netcap.api.graphqlQuery, Modifier.padding(horizontal = 14.dp))
                ApiCodeEditor("query.graphql", d.gqlQuery, { d.gqlQuery = it }, Modifier.weight(2f))
                Hint(L.netcap.api.graphqlVariables, Modifier.padding(horizontal = 14.dp))
                ApiCodeEditor("variables.json", d.gqlVariables, { d.gqlVariables = it }, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ApiAuthTab(d: ApiDraft) = ApiAuthEditor(d, folder = false)

/** Auth fields; [folder]: a collection's / folder's own (its "inherit" means: from the folder above it). */
@Composable
internal fun ApiAuthEditor(d: ApiDraft, folder: Boolean) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                "inherit" to L.netcap.api.authInherit, "none" to L.netcap.api.authNone, "bearer" to L.netcap.api.authBearer,
                "basic" to L.netcap.api.authBasic, "apikey" to L.netcap.api.authApiKey, "oauth2_cc" to L.netcap.api.authOauth
            ).forEach { (t, label) -> ToggleChip(label, d.authType == t) { d.authType = t } }
        }
        val vars = VarHighlight(AppColors.syntaxKeyword)
        @Composable
        fun field(v: String, set: (String) -> Unit, label: String, secret: Boolean = false) {
            var show by remember { mutableStateOf(false) }
            OutlinedTextField(
                v, set, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(fontFamily = Mono, fontSize = 13.sp),
                visualTransformation = if (secret && !show && !v.contains("{{")) androidx.compose.ui.text.input.PasswordVisualTransformation() else vars,
                trailingIcon = if (secret) {
                    { IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, null) } }
                } else null
            )
        }
        when (d.authType) {
            "inherit" -> Hint(if (folder) L.netcap.api.authInheritFolderHint else L.netcap.api.authInheritHint)
            "none" -> Hint(L.netcap.api.authNoneHint)
            "bearer" -> { field(d.authToken, { d.authToken = it }, L.netcap.api.token, secret = true); Hint(L.netcap.api.authBearerHint("{{token}}")) }
            "basic" -> { field(d.authUser, { d.authUser = it }, L.netcap.api.username); field(d.authPassword, { d.authPassword = it }, L.netcap.api.password, secret = true) }
            "apikey" -> {
                field(d.authKey, { d.authKey = it }, L.netcap.api.key)
                field(d.authValue, { d.authValue = it }, L.netcap.api.value, secret = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ToggleChip(L.netcap.api.inHeader, d.authIn == "header") { d.authIn = "header" }
                    ToggleChip(L.netcap.api.inQuery, d.authIn == "query") { d.authIn = "query" }
                }
            }
            "oauth2_cc" -> {
                field(d.authTokenUrl, { d.authTokenUrl = it }, L.netcap.api.tokenUrl)
                field(d.authClientId, { d.authClientId = it }, L.netcap.api.clientId)
                field(d.authClientSecret, { d.authClientSecret = it }, L.netcap.api.clientSecret, secret = true)
                field(d.authScope, { d.authScope = it }, L.netcap.api.scope)
                Hint(L.netcap.api.authOauthHint)
            }
        }
        Hint(L.netcap.api.varsHint("{{name}}"))
    }
}

/** Ready-made script lines (inserted at the end), like Postman's snippets. */
private val testSnippets: List<Pair<() -> String, String>> = listOf(
    { L.netcap.api.snipStatus200 } to "pm.test(\"Status is 200\", () => pm.response.to.have.status(200));",
    { L.netcap.api.snipFast } to "pm.test(\"Answers in under 500 ms\", () => pm.expect(pm.response.responseTime).to.be.below(500));",
    { L.netcap.api.snipJsonKey } to "pm.test(\"Has an id\", () => pm.expect(pm.response.json()).to.have.property(\"id\"));",
    { L.netcap.api.snipBodyHas } to "pm.test(\"Body has text\", () => pm.expect(pm.response.text()).to.include(\"ok\"));",
    { L.netcap.api.snipSaveToken } to "pm.environment.set(\"token\", pm.response.json().token);",
    { L.netcap.api.snipHeader } to "pm.test(\"JSON answer\", () => pm.response.to.have.header(\"Content-Type\"));"
)
private val preSnippets: List<Pair<() -> String, String>> = listOf(
    { L.netcap.api.snipSetVar } to "pm.variables.set(\"now\", Date.now());",
    { L.netcap.api.snipRandom } to "pm.variables.set(\"email\", `user${'$'}{Math.floor(Math.random() * 1e6)}@example.com`);",
    { L.netcap.api.snipAddHeader } to "pm.request.headers.upsert({ key: \"X-Request-Id\", value: pm.variables.replaceIn(\"{{${'$'}guid}}\") });",
    { L.netcap.api.snipLog } to "console.log(pm.request.url.toString());"
)

@Composable
private fun ApiScriptsTab(d: ApiDraft) = ApiScriptsEditor(d)

/** Pre-request and test scripts with ready-made lines (requests, folders and collections). */
@Composable
internal fun ApiScriptsEditor(d: ApiDraft) {
    var which by remember { mutableIntStateOf(1) } // 0 pre-request, 1 tests
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleChip(L.netcap.api.preRequest + if (d.preScript.isNotBlank()) " •" else "", which == 0) { which = 0 }
            ToggleChip(L.netcap.api.tests + if (d.testScript.isNotBlank()) " •" else "", which == 1) { which = 1 }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (if (which == 0) preSnippets else testSnippets).forEach { (label, code) ->
                ToggleChip("+ " + label(), false) {
                    if (which == 0) d.preScript = (d.preScript.trimEnd() + "\n" + code).trimStart()
                    else d.testScript = (d.testScript.trimEnd() + "\n" + code).trimStart()
                }
            }
        }
        Hint(if (which == 0) L.netcap.api.preHint else L.netcap.api.testsHint, Modifier.padding(horizontal = 14.dp))
        if (which == 0) ApiCodeEditor("pre-request.js", d.preScript, { d.preScript = it }, Modifier.weight(1f))
        else ApiCodeEditor("tests.js", d.testScript, { d.testScript = it }, Modifier.weight(1f))
    }
}

@Composable
private fun ApiSettingsTab(d: ApiDraft) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        @Composable
        fun sw(text: String, hint: String, on: Boolean, set: (Boolean) -> Unit) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(text, color = AppColors.onBackground, fontSize = 14.sp)
                    Hint(hint)
                }
                Switch(on, set)
            }
        }
        sw(L.netcap.ui.followRedirects, L.netcap.api.followHint, d.followRedirects) { d.followRedirects = it }
        sw(L.netcap.api.verifyTls, L.netcap.api.verifyTlsHint, d.verifyTls) { d.verifyTls = it }
        OutlinedTextField(d.timeoutMs, { d.timeoutMs = it.filter(Char::isDigit).take(7) }, singleLine = true, label = { Text(L.netcap.api.timeoutMs) })
    }
}

/** The last answer: status, time, size, tests; body / headers / tests / console. */
@Composable
private fun ApiResponseTab(r: ApiClient.SendResult?, sending: Boolean) {
    val host = LocalNetHost.current
    if (r == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (sending) CircularProgressIndicator() else EmptyState(Icons.Outlined.Send, L.netcap.api.sendToSee)
        }
        return
    }
    var flow by remember(r.flow, r.session) { mutableStateOf<NetFlow?>(null) }
    LaunchedEffect(r.flow, r.session) {
        if (r.flow > 0) flow = netTry { NetFlow.parse(NetcapApi.get("/v1/ui/flow", mapOf("session" to r.session, "id" to r.flow))) }
    }
    var part by remember { mutableIntStateOf(0) } // 0 body, 1 headers, 2 tests, 3 console
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (r.status > 0) Tag("${r.status} ${r.reason}".trim(), statusColor(r.status, r.error), filled = true)
            else Tag(L.netcap.api.failed, AppColors.danger, filled = true)
            Spacer(Modifier.width(8.dp))
            Text("${fmtMs(r.ms)} · ${fmtSize(r.size)}", color = AppColors.textSecondary, fontSize = 12.5.sp)
            Spacer(Modifier.weight(1f))
            if (r.flow > 0) TextButton(onClick = { host.navigate(NetDest.Detail(r.flow, r.session)) }) { Text(L.netcap.api.openFull) }
        }
        if (r.error.isNotEmpty()) Text(r.error, color = AppColors.danger, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 14.dp))
        val failed = r.tests.count { !it.ok }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ToggleChip(L.netcap.ui.body, part == 0) { part = 0 }
            ToggleChip(L.netcap.api.tabHeaders, part == 1) { part = 1 }
            ToggleChip(
                if (r.tests.isEmpty()) L.netcap.api.tests else L.netcap.api.testsCount(r.tests.size - failed, r.tests.size), part == 2,
                color = if (failed > 0) AppColors.danger else if (r.tests.isNotEmpty()) AppColors.success else AppColors.primary
            ) { part = 2 }
            if (r.console.isNotEmpty()) ToggleChip(L.netcap.api.console + " ${r.console.size}", part == 3) { part = 3 }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val f = flow
            when (part) {
                0 -> if (f == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { if (r.flow > 0) CircularProgressIndicator() }
                else CompositionLocalProvider(LocalNetSession provides r.session) { BodyView(r.flow, "res", f.res) }
                1 -> if (f != null) HeadersView(f.resHeaders, L.netcap.ui.noHeaders)
                2 -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (r.tests.isEmpty()) item { Hint(L.netcap.api.noTests) }
                    itemsIndexed(r.tests) { _, t ->
                        Row(verticalAlignment = Alignment.Top) {
                            Icon(if (t.ok) Icons.Outlined.CheckCircle else Icons.Outlined.Cancel, null,
                                tint = if (t.ok) AppColors.success else AppColors.danger, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(t.name, color = AppColors.onBackground, fontSize = 13.5.sp)
                                if (t.error.isNotEmpty()) Text(t.error, color = AppColors.danger, fontSize = 12.sp, fontFamily = Mono)
                            }
                        }
                    }
                }
                else -> MonoTextBlock(r.console.joinToString("\n"), Modifier.fillMaxSize().padding(10.dp))
            }
        }
    }
}
