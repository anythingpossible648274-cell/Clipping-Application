package com.naahnotmedude.gta6clipper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

class ClipForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "gta6_bg_clipper_channel"
        const val NOTIF_ID = 1001
        const val ACTION_START_YOUTUBE = "com.naahnotmedude.gta6clipper.START_YT"
        const val ACTION_START_LOCAL = "com.naahnotmedude.gta6clipper.START_LOCAL"
        const val EXTRA_YT_URL = "extra_yt_url"
        const val EXTRA_LOCAL_URI = "extra_local_uri"
        const val EXTRA_CLIP_SEC = "extra_clip_sec"
        const val EXTRA_HOOK_TEXT = "extra_hook_text"
        const val EXTRA_VERTICAL_916 = "extra_vertical_916"
        const val PREFS_CLIPS = "gta6_generated_clips_prefs"
        const val KEY_CLIPS_JSON = "clips_json"
        const val KEY_LAST_LOG = "last_log"
        const val KEY_IS_RUNNING = "is_running"
        const val ACTION_PROGRESS_UPDATE = "com.naahnotmedude.gta6clipper.PROGRESS_UPDATE"
    }

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentJob: Job? = null

    private val appPrefs by lazy { getSharedPreferences("gta6_clipper_prefs", Context.MODE_PRIVATE) }
    private val clipPrefs by lazy { getSharedPreferences(PREFS_CLIPS, Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("GTA 6 Reels Studio running in background..."))

        val clipSec = (intent?.getIntExtra(EXTRA_CLIP_SEC, 30) ?: 30).coerceIn(10, 120)
        val hookText = intent?.getStringExtra(EXTRA_HOOK_TEXT)?.trim().orEmpty().ifEmpty { "WAIT FOR IT!" }
        val vertical916 = intent?.getBooleanExtra(EXTRA_VERTICAL_916, true) ?: true

        when (intent?.action) {
            ACTION_START_YOUTUBE -> {
                val url = intent.getStringExtra(EXTRA_YT_URL)?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    currentJob?.cancel()
                    currentJob = serviceScope.launch {
                        runYouTubeToMedia3Reels(url, clipSec, hookText, vertical916)
                    }
                } else {
                    stopSelfForeground()
                }
            }

            ACTION_START_LOCAL -> {
                val uriStr = intent.getStringExtra(EXTRA_LOCAL_URI)
                val uri = uriStr?.let { Uri.parse(it) }
                if (uri != null) {
                    currentJob?.cancel()
                    currentJob = serviceScope.launch {
                        runLocalMedia3Reels(uri, clipSec, hookText, vertical916)
                    }
                } else {
                    stopSelfForeground()
                }
            }

            else -> stopSelfForeground()
        }

        return START_NOT_STICKY
    }

    private suspend fun runYouTubeToMedia3Reels(
        url: String,
        clipSec: Int,
        hookText: String,
        vertical916: Boolean
    ) {
        setRunningState(true)
        clearSavedClips()
        try {
            publishStatus("Initializing YoutubeDL engine...")
            YoutubeDL.getInstance().init(applicationContext)
            FFmpeg.getInstance().init(applicationContext)

            try {
                publishStatus("Updating yt-dlp binary...")
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            } catch (_: Exception) {
                // Continue with bundled binary if update check fails
            }

            val workDir = File(cacheDir, "clips_work").apply { mkdirs() }
            val downloadedFile = File(workDir, "yt_downloaded_source.mp4")
            if (downloadedFile.exists()) downloadedFile.delete()

            val cookieFile = File(filesDir, "yt_cookies.txt")
            val req = YoutubeDLRequest(url).apply {
                addOption("-f", "best[height<=720][ext=mp4]/best[ext=mp4]/best")
                addOption("--no-playlist")
                addOption("-o", downloadedFile.absolutePath)
                if (cookieFile.exists() && cookieFile.length() > 0) {
                    addOption("--cookies", cookieFile.absolutePath)
                }
            }

            publishStatus("Downloading YouTube video in background...")
            YoutubeDL.getInstance().execute(req) { progress, _, line ->
                if (progress >= 0) {
                    publishStatus("YT Download [${progress.toInt()}%]: $line")
                }
            }

            if (!downloadedFile.exists() || downloadedFile.length() == 0L) {
                publishStatus("YouTube video download fail hua. Account sign-in ya video URL check karein.")
                return
            }

            processSourceFileWithGeminiAndMedia3(
                sourceFile = downloadedFile,
                workDir = workDir,
                clipSec = clipSec,
                hookText = hookText,
                vertical916 = vertical916,
                sourceTag = "YT"
            )
        } catch (e: Exception) {
            publishStatus("YouTube Clip Error: ${e.message}")
        } finally {
            setRunningState(false)
            stopSelfForeground()
        }
    }

    private suspend fun runLocalMedia3Reels(
        uri: Uri,
        clipSec: Int,
        hookText: String,
        vertical916: Boolean
    ) {
        setRunningState(true)
        clearSavedClips()
        try {
            publishStatus("Copying local video for Media3 9:16 clipping...")
            val workDir = File(cacheDir, "clips_work").apply { mkdirs() }
            val inputFile = File(workDir, "source_local_video.mp4")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(inputFile).use { output ->
                    input.copyTo(output)
                }
            } ?: run {
                publishStatus("Local video open nahi ho paayi.")
                return
            }

            processSourceFileWithGeminiAndMedia3(
                sourceFile = inputFile,
                workDir = workDir,
                clipSec = clipSec,
                hookText = hookText,
                vertical916 = vertical916,
                sourceTag = "Local"
            )
        } catch (e: Exception) {
            publishStatus("Media3 Clip Error: ${e.message}")
        } finally {
            setRunningState(false)
            stopSelfForeground()
        }
    }

    private suspend fun processSourceFileWithGeminiAndMedia3(
        sourceFile: File,
        workDir: File,
        clipSec: Int,
        hookText: String,
        vertical916: Boolean,
        sourceTag: String
    ) {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(sourceFile.absolutePath)
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val totalDuration = (durationMs / 1000L).toInt()
        if (totalDuration <= 0) {
            retriever.release()
            publishStatus("Video duration read nahi ho paayi.")
            return
        }

        val apiKey = getLockedGeminiKey()
        var usedAi = false
        val moments = if (apiKey != null) {
            publishStatus("Gemini AI frames analyze karke 5 hype moments dhoondh raha hai...")
            val aiRes = detectMomentsFromFramesWithGemini(apiKey, retriever, totalDuration, clipSec)
            if (!aiRes.isNullOrEmpty()) {
                usedAi = true
                aiRes
            } else {
                pickFallbackFiveMoments(totalDuration, clipSec)
            }
        } else {
            pickFallbackFiveMoments(totalDuration, clipSec)
        }
        retriever.release()

        val modeTag = if (usedAi) "Gemini AI" else "Auto Slots"
        val savedList = JSONArray()

        moments.forEachIndexed { idx, (startSec, endSec) ->
            val clipNum = idx + 1
            val outMp4 = File(workDir, "gta6_${sourceTag.lowercase(Locale.US)}_reel_${clipNum}_${startSec}_${endSec}.mp4")
            if (outMp4.exists()) outMp4.delete()

            publishStatus("[$sourceTag • $modeTag] Rendering MP4 [$clipNum/5] (${formatShortRange(startSec, endSec)}) • $hookText")

            val exported = renderSegmentWithMedia3(
                inputUri = Uri.fromFile(sourceFile),
                outputFile = outMp4,
                startMs = startSec * 1000L,
                endMs = endSec * 1000L,
                vertical916 = vertical916
            )

            if (exported && outMp4.exists() && outMp4.length() > 0) {
                savedList.put(
                    JSONObject()
                        .put("index", clipNum)
                        .put("startSec", startSec)
                        .put("endSec", endSec)
                        .put("hook", hookText)
                        .put("path", outMp4.absolutePath)
                )
                clipPrefs.edit().putString(KEY_CLIPS_JSON, savedList.toString()).apply()
                sendProgressBroadcast()
            } else {
                publishStatus("Clip $clipNum/5 Media3 export failed.")
            }
        }

        publishStatus("Done ($sourceTag • $modeTag)! ${savedList.length()} MP4 clips ready.")
    }

    private suspend fun renderSegmentWithMedia3(
        inputUri: Uri,
        outputFile: File,
        startMs: Long,
        endMs: Long,
        vertical916: Boolean
    ): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            try {
                val mediaItem = MediaItem.Builder()
                    .setUri(inputUri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(startMs)
                            .setEndPositionMs(endMs)
                            .build()
                    )
                    .build()

                val videoEffects = mutableListOf<Effect>()
                if (vertical916) {
                    videoEffects.add(
                        Presentation.createForWidthAndHeight(
                            720,
                            1280,
                            Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP
                        )
                    )
                }

                val editedItem = EditedMediaItem.Builder(mediaItem)
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build()

                val transformer = Transformer.Builder(applicationContext)
                    .setVideoMimeType("video/avc")
                    .setAudioMimeType("audio/mp4a-latm")
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            if (cont.isActive) cont.resume(false)
                        }
                    })
                    .build()

                cont.invokeOnCancellation {
                    transformer.cancel()
                }

                transformer.start(editedItem, outputFile.absolutePath)
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    private fun getLockedGeminiKey(): String? {
        val isLocked = appPrefs.getBoolean("gemini_api_locked", false)
        val key = appPrefs.getString("gemini_api_key", "")?.trim() ?: ""
        return if (isLocked && key.isNotEmpty()) key else null
    }

    private fun detectMomentsFromFramesWithGemini(
        apiKey: String,
        retriever: MediaMetadataRetriever,
        durationSec: Int,
        clipSec: Int
    ): List<Pair<Int, Int>>? {
        return try {
            val sampleCount = 6
            val framesBase64 = mutableListOf<Pair<Int, String>>()
            for (i in 0 until sampleCount) {
                val sec = ((durationSec.toDouble() * (i + 0.5)) / sampleCount).toInt()
                val bmp: Bitmap? = retriever.getFrameAtTime(sec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (bmp != null) {
                    val scaled = Bitmap.createScaledBitmap(bmp, 320, 180, true)
                    val baos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                    framesBase64.add(sec to Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                }
            }
            if (framesBase64.isEmpty()) return null

            val sampleListText = framesBase64.joinToString(", ") { "${it.first}s" }
            val prompt =
                "Sampled frames are from seconds: [$sampleListText] out of $durationSec seconds total. " +
                    "Pick 5 start_sec values (each a ${clipSec}s clip within 0..${max(0, durationSec - clipSec)}) for the most action-packed hype moments. " +
                    "Return ONLY a JSON array like [{\"start_sec\":45}]."

            callGeminiForStartSeconds(apiKey, prompt, framesBase64.map { it.second }, durationSec, clipSec)
        } catch (_: Exception) {
            null
        }
    }

    private fun callGeminiForStartSeconds(
        apiKey: String,
        prompt: String,
        jpegBase64List: List<String>,
        totalDuration: Int,
        clipSec: Int
    ): List<Pair<Int, Int>>? {
        val cleanKey = apiKey.trim()
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$cleanKey"
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            jpegBase64List.forEach { b64 ->
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "image/jpeg")
                            .put("data", b64)
                    )
                )
            }
        }
        val payload = JSONObject().put(
            "contents",
            JSONArray().put(JSONObject().put("parts", parts))
        )

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
                connectTimeout = 20000
                readTimeout = 25000
            }

            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                val errMsg = try {
                    JSONObject(responseText).optJSONObject("error")?.optString("message")
                } catch (_: Exception) {
                    null
                }
                publishStatus("Gemini HTTP $code: ${errMsg ?: "Check API key or quota"}")
                return null
            }

            val rawModelText = JSONObject(responseText)
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?: return null

            val cleanJson = rawModelText.replace("```json", "").replace("```", "").trim()
            val startIdx = cleanJson.indexOf('[')
            val endIdx = cleanJson.lastIndexOf(']')
            if (startIdx == -1 || endIdx <= startIdx) return null

            val arr = JSONArray(cleanJson.substring(startIdx, endIdx + 1))
            val result = mutableListOf<Pair<Int, Int>>()

            for (i in 0 until min(5, arr.length())) {
                val item = arr.opt(i)
                val rawStart = when (item) {
                    is JSONObject -> when {
                        item.has("start_sec") -> item.optInt("start_sec", -1)
                        item.has("start") -> item.optInt("start", -1)
                        item.has("timestamp") -> item.optInt("timestamp", -1)
                        else -> -1
                    }
                    is Int -> item
                    is Number -> item.toInt()
                    else -> -1
                }

                if (rawStart >= 0) {
                    val start = min(rawStart, max(0, totalDuration - clipSec))
                    val end = min(totalDuration, start + clipSec)
                    result.add(start to end)
                }
            }

            if (result.isEmpty()) null else result
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun pickFallbackFiveMoments(durationSec: Int, clipSec: Int): List<Pair<Int, Int>> {
        if (durationSec <= clipSec) {
            return listOf(0 to durationSec)
        }
        val margin = min(30, durationSec / 10)
        val safeStart = margin
        val safeEnd = max(safeStart + clipSec, durationSec - margin)
        val usableSpan = max(clipSec, safeEnd - safeStart - clipSec)

        return (0 until 5).map { i ->
            val fraction = (i + 0.5) / 5.0
            val start = safeStart + (usableSpan * fraction).toInt()
            val clampedStart = min(start, max(0, durationSec - clipSec))
            val clampedEnd = min(durationSec, clampedStart + clipSec)
            clampedStart to clampedEnd
        }
    }

    private fun publishStatus(message: String) {
        clipPrefs.edit().putString(KEY_LAST_LOG, message).apply()
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIF_ID, buildNotification(message))
        sendProgressBroadcast()
    }

    private fun sendProgressBroadcast() {
        sendBroadcast(Intent(ACTION_PROGRESS_UPDATE).setPackage(packageName))
    }

    private fun clearSavedClips() {
        clipPrefs.edit().putString(KEY_CLIPS_JSON, "[]").apply()
        sendProgressBroadcast()
    }

    private fun setRunningState(running: Boolean) {
        clipPrefs.edit().putBoolean(KEY_IS_RUNNING, running).apply()
        sendProgressBroadcast()
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("GTA 6 Reels Studio")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Clipping Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GTA6ClipStudio:BgClipWakeLock").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
    }

    private fun stopSelfForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun formatShortRange(start: Int, end: Int): String {
        fun fmt(x: Int) = String.format(Locale.US, "%02d:%02d", x / 60, x % 60)
        return "${fmt(start)} - ${fmt(end)}"
    }

    override fun onDestroy() {
        currentJob?.cancel()
        serviceJob.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
