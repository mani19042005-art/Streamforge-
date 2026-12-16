package com.streamforge.downloader

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(
    val urlInput: String = "",
    val selectedTemplate: DownloadTemplate = DefaultTemplates.presets.first(),
    val customTemplates: List<DownloadTemplate> = DefaultTemplates.presets,
    val isFetchingInfo: Boolean = false,
    val fetchStatusMessage: String = "",
    val fetchedInfo: MediaInfo? = null,
    val fetchError: String? = null,
    val fetchNeedsLogin: Boolean = false,
    val hasCookies: Boolean = false,
    val engineUpdateMessage: String? = null,
    val showCookieDialog: Boolean = false,
    val showWebLoginDialog: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(
        MainUiState(hasCookies = CookieHelper.hasCookies(application))
    )
    val uiState = _uiState.asStateFlow()
    val downloadTasks = DownloadRepository.tasks

    fun onUrlChanged(newUrl: String) {
        _uiState.update { it.copy(urlInput = newUrl, fetchError = null, fetchNeedsLogin = false) }
    }

    fun selectTemplate(template: DownloadTemplate) {
        _uiState.update { it.copy(selectedTemplate = template) }
    }

    fun updateCustomTemplateSettings(
        outputPattern: String,
        embedThumb: Boolean,
        embedSubs: Boolean,
        useAria2c: Boolean
    ) {
        val current = _uiState.value.selectedTemplate
        val updated = current.copy(
            outputPattern = outputPattern.ifBlank { "%(title).120B.%(ext)s" },
            embedThumbnail = embedThumb,
            embedSubtitles = embedSubs,
            useAria2c = useAria2c
        )
        _uiState.update { state ->
            state.copy(
                selectedTemplate = updated,
                customTemplates = state.customTemplates.map { if (it.id == updated.id) updated else it }
            )
        }
    }

    fun fetchFormats() {
        val url = _uiState.value.urlInput.trim()
        if (url.isBlank()) return

        _uiState.update {
            it.copy(
                isFetchingInfo = true,
                fetchStatusMessage = "Fetching available formats...",
                fetchError = null,
                fetchNeedsLogin = false
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val info = YtDlpEngine.fetchInfoWithAutoFix(
                    context = getApplication(),
                    url = url,
                    onStatus = { status ->
                        _uiState.update { it.copy(fetchStatusMessage = status) }
                    }
                )
                _uiState.update {
                    it.copy(isFetchingInfo = false, fetchedInfo = info, fetchStatusMessage = "")
                }
            } catch (e: Exception) {
                val msg = e.message ?: "Could not parse link"
                _uiState.update {
                    it.copy(
                        isFetchingInfo = false,
                        fetchError = msg,
                        fetchNeedsLogin = YtDlpEngine.isBotOrLoginError(msg),
                        fetchStatusMessage = ""
                    )
                }
            }
        }
    }

    fun dismissFormatSheet() {
        _uiState.update { it.copy(fetchedInfo = null) }
    }

    fun quickDownloadWithTemplate() {
        val url = _uiState.value.urlInput.trim()
        if (url.isBlank()) return
        val template = _uiState.value.selectedTemplate
        enqueueDownload(url, url, "", template.mode, template.formatSelector, template)
    }

    fun startFormatDownload(info: MediaInfo, mode: MediaMode, formatSelector: String) {
        val baseTemplate = _uiState.value.selectedTemplate.copy(mode = mode)
        enqueueDownload(info.url, info.title, info.thumbnailUrl, mode, formatSelector, baseTemplate)
        dismissFormatSheet()
    }

    private fun enqueueDownload(
        url: String,
        title: String,
        thumbnail: String,
        mode: MediaMode,
        formatSelector: String,
        template: DownloadTemplate
    ) {
        val task = DownloadTask(
            url = url,
            title = title,
            thumbnailUrl = thumbnail,
            mode = mode,
            formatSelector = formatSelector,
            template = template
        )
        DownloadRepository.enqueue(task)
        DownloadService.startDownload(getApplication(), task.id)
    }

    fun retryTask(task: DownloadTask) {
        DownloadRepository.updateTask(task.id) {
            it.copy(status = DownloadStatus.QUEUED, progress = 0f, statusLine = "Retrying...", errorMessage = null)
        }
        DownloadService.startDownload(getApplication(), task.id)
    }

    fun cancelTask(id: String) = DownloadRepository.cancelTask(id)
    fun removeTask(id: String) = DownloadRepository.removeTask(id)

    fun updateYtDlpManually() {
        _uiState.update { it.copy(engineUpdateMessage = "Updating yt-dlp nightly...") }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { YtDlpEngine.updateEngineToNightly(getApplication()) }
                .getOrElse { "Update error: ${it.message}" }
            _uiState.update { it.copy(engineUpdateMessage = "yt-dlp status: $result") }
        }
    }

    fun openCookieDialog(show: Boolean) = _uiState.update { it.copy(showCookieDialog = show) }
    fun openWebLogin(show: Boolean) = _uiState.update { it.copy(showWebLoginDialog = show) }

    fun savePastedCookies(raw: String) {
        val ok = CookieHelper.saveRawNetscapeCookies(getApplication(), raw)
        _uiState.update {
            it.copy(hasCookies = ok || CookieHelper.hasCookies(getApplication()), showCookieDialog = false)
        }
    }

    fun saveWebViewCookies() {
        val count = CookieHelper.exportWebViewCookies(getApplication())
        _uiState.update {
            it.copy(
                hasCookies = count > 0,
                showWebLoginDialog = false,
                showCookieDialog = false,
                engineUpdateMessage = if (count > 0) "Saved $count session cookies locally"
                else "No cookies found yet—make sure you signed in."
            )
        }
    }

    fun clearCookies() {
        CookieHelper.clearCookies(getApplication())
        _uiState.update { it.copy(hasCookies = false) }
    }
}

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShareIntent(intent)

        setContent {
            val colorScheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (isSystemInDarkTheme()) dynamicDarkColorScheme(this)
                    else dynamicLightColorScheme(this)
                }
                isSystemInDarkTheme() -> darkColorScheme()
                else -> lightColorScheme()
            }

            MaterialTheme(colorScheme = colorScheme) {
                StreamForgeApp(viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val urlRegex = Regex("https?://\\S+")
            val extracted = urlRegex.find(sharedText)?.value ?: sharedText
            viewModel.onUrlChanged(extracted)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StreamForgeApp(viewModel: MainViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val tasks by viewModel.downloadTasks.collectAsStateWithLifecycle()
    var selectedTab by remember { mutableIntStateOf(0) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val activeCount = tasks.count {
        it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.QUEUED ||
            it.status == DownloadStatus.AUTO_FIXING
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("StreamForge", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { viewModel.openCookieDialog(true) }) {
                        BadgedBox(badge = { if (uiState.hasCookies) Badge() }) {
                            Icon(Icons.Default.Key, contentDescription = "Cookies / Login")
                        }
                    }
                    IconButton(onClick = { viewModel.updateYtDlpManually() }) {
                        Icon(Icons.Default.SystemUpdate, contentDescription = "Update yt-dlp")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Download") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = {
                        BadgedBox(badge = { if (activeCount > 0) Badge { Text("$activeCount") } }) {
                            Icon(Icons.Default.Download, contentDescription = null)
                        }
                    },
                    label = { Text("Downloads") }
                )
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when (selectedTab) {
                0 -> HomeScreen(uiState, viewModel, onGoToDownloads = { selectedTab = 1 })
                1 -> DownloadsScreen(tasks, viewModel)
            }
        }
    }

    uiState.fetchedInfo?.let { info ->
        FormatPickerSheet(
            info = info,
            onDismiss = { viewModel.dismissFormatSheet() },
            onSelectFormat = { mode, selector ->
                viewModel.startFormatDownload(info, mode, selector)
                selectedTab = 1
            }
        )
    }

    if (uiState.showCookieDialog) {
        CookieDialog(
            hasCookies = uiState.hasCookies,
            onDismiss = { viewModel.openCookieDialog(false) },
            onOpenWebLogin = { viewModel.openWebLogin(true) },
            onSaveRawCookies = { viewModel.savePastedCookies(it) },
            onClearCookies = { viewModel.clearCookies() }
        )
    }

    if (uiState.showWebLoginDialog) {
        WebLoginDialog(
            onDismiss = { viewModel.openWebLogin(false) },
            onSaveCookies = { viewModel.saveWebViewCookies() }
        )
    }
}

@Composable
fun HomeScreen(
    uiState: MainUiState,
    viewModel: MainViewModel,
    onGoToDownloads: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var showTemplateEditor by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        uiState.engineUpdateMessage?.let { msg ->
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Text(msg, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Paste Video or Audio Link", style = MaterialTheme.typography.titleMedium)

                OutlinedTextField(
                    value = uiState.urlInput,
                    onValueChange = viewModel::onUrlChanged,
                    placeholder = { Text("https://youtube.com/watch?v=...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    trailingIcon = {
                        Row {
                            if (uiState.urlInput.isNotEmpty()) {
                                IconButton(onClick = { viewModel.onUrlChanged("") }) {
                                    Icon(Icons.Default.Clear, contentDescription = "Clear")
                                }
                            }
                            IconButton(onClick = {
                                clipboard.getText()?.text?.let { viewModel.onUrlChanged(it) }
                            }) {
                                Icon(Icons.Default.ContentPaste, contentDescription = "Paste")
                            }
                        }
                    }
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { viewModel.fetchFormats() },
                        enabled = !uiState.isFetchingInfo && uiState.urlInput.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (uiState.isFetchingInfo) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Analyzing...")
                        } else {
                            Icon(Icons.Default.Tune, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("All Qualities")
                        }
                    }

                    FilledTonalButton(
                        onClick = {
                            viewModel.quickDownloadWithTemplate()
                            onGoToDownloads()
                        },
                        enabled = uiState.urlInput.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Bolt, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Quick DL")
                    }
                }

                if (uiState.isFetchingInfo && uiState.fetchStatusMessage.isNotBlank()) {
                    Text(
                        uiState.fetchStatusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                uiState.fetchError?.let { err ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (uiState.fetchNeedsLogin) {
                                Button(
                                    onClick = { viewModel.openCookieDialog(true) },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                ) {
                                    Icon(Icons.Default.Login, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Login / Paste Cookies to Fix")
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Templates", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { showTemplateEditor = !showTemplateEditor }) {
                Text(if (showTemplateEditor) "Hide Options" else "Customize Template")
            }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            uiState.customTemplates.forEach { tpl ->
                FilterChip(
                    selected = uiState.selectedTemplate.id == tpl.id,
                    onClick = { viewModel.selectTemplate(tpl) },
                    label = { Text(tpl.name) },
                    leadingIcon = {
                        Icon(
                            if (tpl.mode == MediaMode.VIDEO) Icons.Default.Videocam else Icons.Default.MusicNote,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )
            }
        }

        if (showTemplateEditor) {
            val tpl = uiState.selectedTemplate
            var pattern by remember(tpl.id) { mutableStateOf(tpl.outputPattern) }
       
