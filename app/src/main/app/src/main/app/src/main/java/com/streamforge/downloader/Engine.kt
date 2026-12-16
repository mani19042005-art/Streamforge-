package com.streamforge.downloader

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.URLConnection
import java.util.UUID

class App : Application() {
    companion object {
        const val DOWNLOAD_CHANNEL_ID = "streamforge_downloads"
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active video and audio downloads"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        try {
            YoutubeDL.getInstance().init(this)
            FFmpeg.getInstance().init(this)
            Aria2c.getInstance().init(this)
        } catch (e: Exception) {
            Log.e("StreamForge", "Engine init failed", e)
        }
    }
}

enum class MediaMode { VIDEO, AUDIO }

enum class DownloadStatus { QUEUED, DOWNLOADING, AUTO_FIXING, COMPLETED, FAILED, CANCELED }

data class DownloadTemplate(
    val id: String,
    val name: String,
    val mode: MediaMode,
    val formatSelector: String,
    val audioFormat: String = "mp3",
    val mergeFormat: String = "mp4",
    val embedThumbnail: Boolean = true,
    val embedSubtitles: Boolean = false,
    val useAria2c: Boolean = true,
    val outputPattern: String = "%(title).120B.%(ext)s"
)

data class StreamFormat(
    val formatId: String,
    val ext: String,
    val isVideo: Boolean,
    val isAudio: Boolean,
    val height: Int,
    val fps: Int,
    val vcodec: String,
    val acodec: String,
    val abrKbps: Int,
    val tbrKbps: Int,
    val fileSizeBytes: Long,
    val note: String
) {
    val label: String
        get() = if (isVideo) {
            val res = if (height > 0) "${height}p" else note.ifBlank { formatId }
            val fpsTag = if (fps > 30) "$fps" else ""
            val muxTag = if (isAudio) " (Muxed)" else " + Best Audio"
            "$res$fpsTag • ${ext.uppercase()} • ${shortCodec(vcodec)}$muxTag"
        } else {
            val kbps = if (abrKbps > 0) "$abrKbps kbps" else "$tbrKbps kbps"
            "Audio • ${ext.uppercase()} • $kbps • ${shortCodec(acodec)}"
        }

    val sizeLabel: String
        get() = when {
            fileSizeBytes <= 0L -> "~Size unknown"
            fileSizeBytes >= 1_073_741_824L -> "%.2f GB".format(fileSizeBytes / 1_073_741_824.0)
            fileSizeBytes >= 1_048_576L -> "%.1f MB".format(fileSizeBytes / 1_048_576.0)
            else -> "${fileSizeBytes / 1024} KB"
        }

    private fun shortCodec(raw: String): String = when {
        raw.startsWith("avc1") -> "H.264"
        raw.startsWith("vp9") || raw.startsWith("vp09") -> "VP9"
        raw.startsWith("av01") -> "AV1"
        raw.startsWith("mp4a") -> "AAC"
        raw.contains("opus") -> "Opus"
        else -> raw.take(8)
    }
}

data class MediaInfo(
    val url: String,
    val title: String,
    val uploader: String,
    val durationSec: Long,
    val thumbnailUrl: String,
    val videoFormats: List<StreamFormat>,
    val audioFormats: List<StreamFormat>,
    val usedAutoFixNote: String? = null
)

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val title: String,
    val thumbnailUrl: String,
    val mode: MediaMode,
    val formatSelector: String,
    val template: DownloadTemplate,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progress: Float = 0f,
    val statusLine: String = "Waiting in queue...",
    val errorMessage: String? = null,
    val needsLoginCookies: Boolean = false,
    val autoFixAttempted: Boolean = false,
    val savedUri: Uri? = null,
    val savedDisplayPath: String? = null
)

object DefaultTemplates {
    val presets = listOf(
        DownloadTemplate(
            id = "best_video",
            name = "Best Video (MP4)",
            mode = MediaMode.VIDEO,
            formatSelector = "bestvideo+bestaudio/best",
            mergeFormat = "mp4"
        ),
        DownloadTemplate(
            id = "1080p",
            name = "1080p Full HD",
            mode = MediaMode.VIDEO,
            formatSelector = "bestvideo[height<=1080]+bestaudio/best[height<=1080]",
            mergeFormat = "mp4"
        ),
        DownloadTemplate(
            id = "720p_saver",
            name = "720p Data Saver",
            mode = MediaMode.VIDEO,
            formatSelector = "bestvideo[height<=720]+bestaudio/best[height<=720]",
            mergeFormat = "mp4"
        ),
        DownloadTemplate(
            id = "mp3_audio",
            name = "Audio MP3 (320k)",
            mode = MediaMode.AUDIO,
            formatSelector = "bestaudio/best",
            audioFormat = "mp3"
        ),
        DownloadTemplate(
            id = "m4a_audio",
            name = "Original Audio (M4A)",
            mode = MediaMode.AUDIO,
            formatSelector = "bestaudio[ext=m4a]/bestaudio/best",
            audioFormat = "m4a"
        )
    )
}

object CookieHelper {
    private const val COOKIE_FILENAME = "cookies.txt"

    fun getCookieFile(context: Context): File = File(context.filesDir, COOKIE_FILENAME)

    fun hasCookies(context: Context): Boolean {
        val file = getCookieFile(context)
        return file.exists() && file.length() > 30
    }

    fun clearCookies(context: Context) {
        getCookieFile(context).delete()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    }

    fun saveRawNetscapeCookies(context: Context, rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return false
        val normalized = if (trimmed.startsWith("# Netscape") || trimmed.startsWith("# HTTP Cookie")) {
            trimmed
        } else {
            "# Netscape HTTP Cookie File\n$trimmed"
        }
        getCookieFile(context).writeText(normalized)
        return true
    }

    fun exportWebViewCookies(context: Context): Int {
        val cm = CookieManager.getInstance()
        cm.flush()

        val targets = listOf(
            "https://www.youtube.com" to ".youtube.com",
            "https://m.youtube.com" to ".youtube.com",
            "https://accounts.google.com" to ".google.com",
            "https://www.google.com" to ".google.com"
        )

        val expiry = (System.currentTimeMillis() / 1000L) + 31_536_000L
        val seen = LinkedHashMap<String, String>()

        for ((url, domain) in targets) {
            val rawCookieHeader = cm.getCookie(url) ?: continue
            rawCookieHeader.split(";").forEach { pair ->
                val parts = pair.trim().split("=", limit = 2)
                if (parts.size == 2) {
                    val name = parts[0].trim()
                    val value = parts[1].trim()
                    if (name.isNotEmpty()) {
                        seen["$domain|$name"] = "$domain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value"
                    }
                }
            }
        }

        if (seen.isEmpty()) return 0

        val content = buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine("# Generated locally by StreamForge")
            seen.values.forEach { appendLine(it) }
        }
        getCookieFile(context).writeText(content)
        return seen.size
    }
}

object MediaStoreHelper {
    data class PublishedFile(val uri: Uri?, val displayPath: String)

    fun publishToDevice(context: Context, sourceFile: File, isAudio: Boolean): PublishedFile {
        val mime = URLConnection.guessContentTypeFromName(sourceFile.name)
            ?: if (isAudio) "audio/mpeg" else "video/mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val baseDir = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_DOWNLOADS
            val relativePath = "$baseDir/StreamForge"
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, sourceFile.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values)
                ?: return PublishedFile(null, sourceFile.absolutePath)

            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            sourceFile.delete()

            return PublishedFile(uri, "$relativePath/${sourceFile.name}")
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_DOWNLOADS
                ),
                "StreamForge"
            )
            if (!dir.exists()) dir.mkdirs()
            val dest = File(dir, sourceFile.name)
            sourceFile.copyTo(dest, overwrite = true)
            sourceFile.delete()
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
            return PublishedFile(Uri.fromFile(dest), dest.absolutePath)
        }
    }
}

object YtDlpEngine {
    private val youtubeClientStrategies = listOf(
        null,
        "youtube:player_client=android_vr",
        "youtube:player_client=ios,web",
        "youtube:player_client=tv_embedded",
        "youtube:player_client=web_creator"
    )

    fun updateEngineToNightly(context: Context): String {
        val status = YoutubeDL.getInstance().updateYoutubeDL(
            context.applicationContext,
            YoutubeDL.UpdateChannel.NIGHTLY
        )
        return status?.name ?: "UNKNOWN"
    }

    fun isBotOrLoginError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("sign in to confirm") ||
            lower.contains("not a bot") ||
            lower.contains("confirm your age") ||
            lower.contains("login_required") ||
            lower.contains("cookies") ||
            lower.contains("http error 403")
    }

    fun fetchInfoWithAutoFix(
        context: Context,
        url: String,
        onStatus: (String) -> Unit
    ): MediaInfo {
        var lastError: Exception? = null
        var updatedOnce = false

        for ((index, clientArg) in youtubeClientStrategies.withIndex()) {
            try {
                if (index > 0) {
                    onStatus("Auto-fixing: trying client strategy #$index...")
                }
                val request = YoutubeDLRequest(url).apply {
                    addOption("--dump-single-json")
                    addOption("--no-playlist")
                    addOption("--no-warnings")
                    addOption("--socket-timeout", "20")
                    if (CookieHelper.hasCookies(context)) {
                        addOption("--cookies", CookieHelper.getCookieFile(context).absolutePath)
                    }
                    if (clientArg != null) {
                        addOption("--extractor-args", clientArg)
                    }
                }

                val response = YoutubeDL.getInstance().execute(request)
                val json = JSONObject(response.out)
                val note = if (index > 0) "Auto-fixed using fallback strategy #$index" else null
                return parseJsonToMediaInfo(url, json, note)
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if (!updatedOnce && !isBotOrLoginError(msg)) {
                    updatedOnce = true
                    onStatus("Auto-fixing: updating yt-dlp nightly...")
                    runCatching { updateEngineToNightly(context) }
                }
            }
        }
        throw lastError ?: IllegalStateException("Failed to fetch video metadata.")
    }

    fun downloadWithAutoFix(
        context: Context,
        task: DownloadTask,
        workDir: File,
        onProgress: (progress: Float, statusLine: String) -> Unit,
        onAutoFixState: (String) -> Unit
    ): File {
        if (!workDir.exists()) workDir.mkdirs()
        workDir.listFiles()?.forEach { it.delete() }

        var lastError: Exception? = null
        var updatedNightly = false

        val attempts = listOf(
            null to task.template.useAria2c,
            "youtube:player_client=android_vr" to false,
            "youtube:player_client=ios,web" to false,
            "youtube:player_client=tv_embedded" to false
        )

        for ((idx, attempt) in attempts.withIndex()) {
            val (clientArg, useAria) = attempt
            if (idx > 0) {
                onAutoFixState("Auto-fixing download (attempt ${idx + 1}/${attempts.size})...")
                workDir.listFiles()?.forEach { it.delete() }
            }

            try {
                val request = buildDownloadRequest(context, task, workDir, clientArg, useAria)
                YoutubeDL.getInstance().execute(request, task.id) { progress, eta, line ->
                    val cleanLine = line.ifBlank {
                        if (progress >= 0) "%.1f%% • ETA %ds".format(progress, eta) else "Downloading..."
                    }
                    onProgress(progress.coerceIn(0f, 100f), cleanLine)
                }

                val outputFile = workDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("Output file not found after download.")

                return outputFile
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                if (msg.contains("CanceledException", ignoreCase = true) ||
                    msg.contains("destroyed", ignoreCase = true)
                ) {
                    throw e
                }
                if (!updatedNightly && !isBotOrLoginError(msg)) {
                    updatedNightly = true
                    onAutoFixState("Auto-fixing: updating yt-dlp to latest nightly...")
                    runCatching { updateEngineToNightly(context) }
                }
            }
        }

        if (task.mode == MediaMode.VIDEO) {
            try {
                onAutoFixState("Auto-fixing: trying compatible MP4 fallback (format 18)...")
                workDir.listFiles()?.forEach { it.delete() }
                val fallbackTask = task.copy(formatSelector = "18/best[ext=mp4]/best")
                val request = buildDownloadRequest(context, fallbackTask, workDir, null, false)
                YoutubeDL.getInstance().execute(request, task.id) { progress, eta, line ->
                    onProgress(progress.coerceIn(0f, 100f), line.ifBlank { "%.1f%% (ETA %ds)".format(progress, eta) })
                }
                val outputFile = workDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") }
                    ?.maxByOrNull { it.length() }
                if (outputFile != null) return outputFile
            } catch (e: Exception) {
                lastError = e
            }
        }

        throw lastError ?: IllegalStateException("Download failed after auto-fix attempts.")
    }

    private fun buildDownloadRequest(
        context: Context,
        task: DownloadTask,
        workDir: File,
        clientArg: String?,
        useAria2c: Boolean
    ): YoutubeDLRequest {
        val outputTemplate = File(workDir, task.template.outputPattern).absolutePath
        return YoutubeDLRequest(task.url).apply {
            addOption("-o", outputTemplate)
            addOption("--no-mtime")
            addOption("--no-playlist")
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")

            if (CookieHelper.hasCookies(context)) {
                addOption("--cookies", CookieHelper.getCookieFile(context).absolutePath)
            }
            if (clientArg != null) {
                addOption("--extractor-args", clientArg)
            }

            if (task.mode == MediaMode.AUDIO) {
                addOption("-f", task.formatSelector)
                addOption("-x")
                addOption("--audio-format", task.template.audioFormat)
                addOption("--audio-quality", "0")
                addOption("--embed-metadata")
                if (task.template.embedThumbnail) {
                    addOption("--embed-thumbnail")
                }
            } else {
                addOption("-f", task.formatSelector)
                addOption("--merge-output-format", task.template.mergeFormat)
                addOption("--embed-metadata")
                if (task.template.embedSubtitles) {
                    addOption("--write-auto-subs")
                    addOption("--embed-subs")
                }
                if (task.template.embedThumbnail) {
                    addOption("--embed-thumbnail")
                }
            }

            if (useAria2c) {
                addOption("--downloader", "libaria2c.so")
                addOption("--external-downloader-args", "aria2c:\"--summary-interval=1\"")
            }
        }
    }

    private fun parseJsonToMediaInfo(url: String, json: JSONObject, note: String?): MediaInfo {
        val formatsArray = json.optJSONArray("formats")
        val videos = mutableListOf<StreamFormat>()
        val audios = mutableListOf<StreamFormat>()

        if (formatsArray != null) {
            for (i in 0 until formatsArray.length()) {
                val f = formatsArray.getJSONObject(i)
                val vcodec = f.optString("vcodec", "none")
                val acodec = f.optString("acodec", "none")
                val ext = f.optString("ext", "")
                if (ext == "mhtml") continue

                val hasVideo = vcodec != "none" && vcodec.isNotBlank()
                val hasAudio = acodec != "none" && acodec.isNotBlank()
                val size = f.optLong("filesize", 0L).let {
                    if (it > 0) it else f.optLong("filesize_approx", 0L)
                }

                val item = StreamFormat(
                    formatId = f.optString("format_id"),
                    ext = ext,
                    isVideo = hasVideo,
                    isAudio = hasAudio,
                    height = f.optInt("height", 0),
                    fps = f.optInt("fps", 0),
                    vcodec = vcodec,
                    acodec = acodec,
                    abrKbps = f.optInt("abr", 0),
                    tbrKbps = f.optInt("tbr", 0),
                    fileSizeBytes = size,
                    note = f.optString("format_note", "")
                )

                if (hasVideo) videos.add(item) else if (hasAudio) audios.add(item)
            }
        }

        return MediaInfo(
            url = url,
            title = json.optString("title", "Untitled Video"),
            uploader = json.optString("uploader", json.optString("channel", "Unknown")),
            durationSec = json.optLong("duration", 0L),
            thumbnailUrl = json.optString("thumbnail", ""),
            videoFormats = videos.sortedWith(
                compareByDescending<StreamFormat> { it.height }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.tbrKbps }
            ),
            audioFormats = audios.sortedByDescending { if (it.abrKbps > 0) it.abrKbps else it.tbrKbps },
            usedAutoFixNote = note
        )
    }
}

object DownloadRepository {
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks = _tasks.asStateFlow()

    fun enqueue(task: DownloadTask) {
        _tasks.update { listOf(task) + it }
    }

    fun updateTask(id: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    fun cancelTask(id: String) {
        YoutubeDL.getInstance().destroyProcessById(id)
        updateTask(id) { it.copy(status = DownloadStatus.CANCELED, statusLine = "Canceled by user") }
    }

    fun removeTask(id: String) {
        _tasks.update { list -> list.filterNot { it.id == id } }
    }

    fun getTask(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }
}

class DownloadService : Service() {

    companion object {
        private const val EXTRA_TASK_ID = "task_id"
        private const val NOTIF_ID = 1001

        fun startDownload(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                putExtra(EXTRA_TASK_ID, taskId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val taskId = intent?.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
        val task = DownloadRepository.getTask(taskId) ?: return START_NOT_STICKY

        val notification = buildNotification("Starting download...", task.title, 0, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        activeCount++
        scope.launch {
            runDownload(taskId)
            activeCount--
            if (activeCount <= 0) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun runDownload(taskId: String) {
        val task = DownloadRepository.getTask(taskId) ?: return
        val workDir = File(getExternalFilesDir("work"), taskId)
        val nm = getSystemService(NotificationManager::class.java)

        DownloadRepository.updateTask(taskId) {
            it.copy(
                status = DownloadStatus.DOWNLOADING,
                progress = 0f,
                statusLine = "Preparing yt-dlp...",
                errorMessage = null,
                needsLoginCookies = false
            )
        }

        try {
            val downloadedFile = YtDlpEngine.downloadWithAutoFix(
                context = applicationContext,
                task = task,
                workDir = workDir,
                onProgress = { pct, line ->
                    DownloadRepository.updateTask(taskId) {
                        if (it.status == DownloadStatus.CANCELED) it
                        else it.copy(status = DownloadStatus.DOWNLOADING, progress = pct, statusLine = line)
                    }
                    nm.notify(NOTIF_ID, buildNotification(task.title, line, pct.toInt(), pct <= 0f))
                },
                onAutoFixState = { msg ->
                    DownloadRepository.updateTask(taskId) {
                        it.copy(status = DownloadStatus.AUTO_FIXING, statusLine = msg, autoFixAttempted = true)
                    }
                    nm.notify(NOTIF_ID, buildNotification(task.title, msg, 0, true))
                }
            )

            DownloadRepository.updateTask(taskId) {
                it.copy(statusLine = "Saving to device storage...", progress = 99f)
            }

            val published = MediaStoreHelper.publishToDevice(
                context = applicationContext,
                sourceFile = downloadedFile,
                isAudio = task.mode == MediaMode.AUDIO
            )

            DownloadRepository.updateTask(taskId) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    progress = 100f,
                    statusLine = "Saved: ${published.displayPath}",
                    savedUri = published.uri,
                    savedDisplayPath = published.displayPath
                )
            }
        } catch (e: Exception) {
            val current = DownloadRepository.getTask(taskId)
            if (current?.status == DownloadStatus.CANCELED) return

            val msg = e.message ?: "Unknown download error"
            val loginNeeded = YtDlpEngine.isBotOrLoginError(msg)
            DownloadRepository.updateTask(taskId) {
                it.copy(
                    status = DownloadStatus.FAILED,
                    statusLine = if (loginNeeded) "YouTube requested login/cookies" else "Download failed",
                    errorMessage = msg,
                    needsLoginCookies = loginNeeded
                )
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun buildNotification(title: String, text: String, progress: Int, indeterminate: Boolean): Notification {
        return NotificationCompat.Builder(this, App.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, indeterminate)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
