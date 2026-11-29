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
import com.yausername.ffmpeg.FFmpeg
import com.yausername.ffmpeg.FFmpegExecuteResponse
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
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

    // Top blur (300px) + Center 16:9 gameplay (720x680) + Bottom blur (300px) = 720x1280 (9:16)
    private val blurFilterComplex =
        "[0:v]scale=720:1280,boxblur=20:5,crop=720:300:0:0[top];" +
            "[0:v]scale=720:1280,boxblur=20:5,crop=720:300:0:980[bot];" +
            "[0:v]scale=720:680:force_original_aspect_ratio=decrease,pad=720:680:(ow-iw)/2:(oh-ih)/2:black[mid];" +
            "[top][mid][bot]vstack=inputs=3,fps=30[vout]"

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("GTA 6 Clip Studio running in background..."))

        when (intent?.action) {
            ACTION_START_YOUTUBE -> {
                val url = intent.getStringExtra(EXTRA_YT_URL)?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    currentJob?.cancel()
                    currentJob = serviceScope.launch {
                        runYouTubePipeline(url)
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
                        runLocalPipeline(uri)
                    }
                } else {
                    stopSelfForeground()
                }
            }

            else -> stopSelfForeground()
        }

        return START_NOT_STICKY
    }

    private suspend fun runYouTubePipeline(url: String) {
        setRunningState(true)
        clearSavedClips()
        try {
            publishStatus("Initializing engines & analyzing livestream...")
            YoutubeDL.getInstance().init(applicationContext)
            FFmpeg.getInstance().init(applicationContext)
            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)

            val cookieFile = File(filesDir, "yt_cookies.txt")
            val info = YoutubeDL.getInstance().getInfo(url)
            val totalDuration = info.duration.toInt()
            if (totalDuration <= 0) {
                publishStatus("Could not read livestream duration. Ensure livestream has ended.")
                return
            }

            val apiKey = getLockedGeminiKey()
            val moments = if (apiKey != null) {
                publishStatus("Detecting 5 moments via Gemini API...")
                detectMomentsWithGeminiMetadata(apiKey, info.title ?: "GTA 6 Livestream", totalDuration)
                    ?: pickFallbackFiveMoments(totalDuration)
            } else {
                pickFallbackFiveMoments(totalDuration)
            }

            val workDir = File(cacheDir, "clips_work").apply { mkdirs() }
            val savedList = JSONArray()

            moments.forEachIndexed { idx, (startSec, endSec) ->
                val clipNum = idx + 1
                val startStr = formatTime(startSec)
                val endStr = formatTime(endSec)
                val outFile = File(workDir, "yt_clip_${clipNum}_${startSec}_${endSec}.mp4")
                if (outFile.exists()) outFile.delete()

                publishStatus("Background [$clipNum/5]: Rendering $startStr -> $endStr...")

                val req = YoutubeDLRequest(url).apply {
                    addOption("-f", "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/best")
                    addOption("--download-sections", "*$startStr-$endStr")
                    addOption("--force-keyframes-at-cuts")
                    addOption("--merge-output-format", "mp4")
                    addOption("-o", outFile.absolutePath)
                    if (cookieFile.exists()) {
                        addOption("--cookies", cookieFile.absolutePath)
                    }
                    addOption(
                        "--postprocessor-args",
                        "ffmpeg:-filter_complex \"$blurFilterComplex\" -map \"[vout]\" -map 0:a? -c:v libx264 -preset veryfast -crf 23 -c:a aac -b:a 128k -movflags +faststart"
                    )
                }

                YoutubeDL.getInstance().execute(req) { progress, _, line ->
                    publishStatus("Background Clip $clipNum/5 [$progress%]: $line")
                }

                if (outFile.exists() && outFile.length() > 0) {
                    savedList.put(
                        JSONObject()
                            .put("index", clipNum)
                            .put("startSec", startSec)
                            .put("endSec", endSec)
                            .put("path", outFile.absolutePath)
                    )
                    clipPrefs.edit().putString(KEY_CLIPS_JSON, savedList.toString()).apply()
                    sendProgressBroadcast()
                }
            }

            publishStatus("Finished in background! ${savedList.length()} clips ready to download.")
        } catch (e: Exception) {
            publishStatus("Background Error: ${e.message}")
        } finally {
            setRunningState(false)
            stopSelfForeground()
        }
    }

    private suspend fun runLocalPipeline(uri: Uri) {
        setRunningState(true)
        clearSavedClips()
        try {
            publishStatus("Initializing FFmpeg & reading local video...")
            FFmpeg.getInstance().init(applicationContext)

            val workDir = File(cacheDir, "clips_work").apply { mkdirs() }
            val inputFile = File(workDir, "source_local_video.mp4")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(inputFile).use { output ->
                    input.copyTo(output)
                }
            } ?: run {
                publishStatus("Failed to read selected local video.")
                return
            }

            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(inputFile.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val totalDuration = (durationMs / 1000L).toInt()
            if (totalDuration <= 0) {
                retriever.release()
                publishStatus("Invalid local video duration.")
                return
            }

            val apiKey = getLockedGeminiKey()
            val moments = if (apiKey != null) {
                publishStatus("Detecting 5 moments via Gemini API...")
                detectMomentsFromFramesWithGemini(apiKey, retriever, totalDuration)
                    ?: pickFallbackFiveMoments(totalDuration)
            } else {
                pickFallbackFiveMoments(totalDuration)
            }
            retriever.release()

            val savedList = JSONArray()

            moments.forEachIndexed { idx, (startSec, endSec) ->
                val clipNum = idx + 1
                val spanSec = max(1, endSec - startSec)
                val startStr = formatTime(startSec)
                val outFile = File(workDir, "local_clip_${clipNum}_${startSec}_${endSec}.mp4")
                if (outFile.exists()) outFile.delete()

                publishStatus("Background Local [$clipNum/5]: Rendering $startStr...")

                val args = listOf(
                    "-y",
                    "-ss", startStr,
                    "-t", spanSec.toString(),
                    "-i", inputFile.absolutePath,
                    "-filter_complex", blurFilterComplex,
                    "-map", "[vout]",
                    "-map", "0:a?",
                    "-c:v", "libx264",
                    "-preset", "veryfast",
                    "-crf", "23",
                    "-c:a", "aac",
                    "-b:a", "128k",
                    "-movflags", "+faststart",
                    outFile.absolutePath
                )

                val response: FFmpegExecuteResponse = FFmpeg.getInstance().execute(args) { line ->
                    publishStatus("Background Local $clipNum/5: $line")
                }

                if (response.returnCode == 0 && outFile.exists() && outFile.length() > 0) {
                    savedList.put(
                        JSONObject()
                            .put("index", clipNum)
                            .put("startSec", startSec)
                            .put("endSec", endSec)
                            .put("path", outFile.absolutePath)
                    )
                    clipPrefs.edit().putString(KEY_CLIPS_JSON, savedList.toString()).apply()
                    sendProgressBroadcast()
                }
            }

            publishStatus("Finished in background! ${savedList.length()} local clips ready.")
        } catch (e: Exception) {
            publishStatus("Background Local Error: ${e.message}")
        } finally {
            setRunningState(false)
            stopSelfForeground()
        }
    }

    private fun getLockedGeminiKey(): String? {
        val isLocked = appPrefs.getBoolean("gemini_api_locked", false)
        val key = appPrefs.getString("gemini_api_key", "")?.trim() ?: ""
        return if (isLocked && key.isNotEmpty()) key else null
    }

    private fun detectMomentsWithGeminiMetadata(
        apiKey: String,
        title: String,
        durationSec: Int
    ): List<Pair<Int, Int>>? {
        return try {
            val prompt =
                "Video title: '$title'. Total duration: $durationSec seconds. " +
                    "Return ONLY a JSON array of 5 objects with integer 'start_sec' (each 30s long, within 0..${max(0, durationSec - 30)}) " +
                    "representing engaging action/highlight moments. Example: [{\"start_sec\":120}]"
            callGeminiForStartSeconds(apiKey, prompt, emptyList(), durationSec)
        } catch (_: Exception) {
            null
        }
    }

    private fun detectMomentsFromFramesWithGemini(
        apiKey: String,
        retriever: MediaMetadataRetriever,
        durationSec: Int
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
                    "Pick 5 start_sec values (each a 30s clip within 0..${max(0, durationSec - 30)}) for the most action-packed/noteworthy moments. " +
                    "Return ONLY a JSON array like [{\"start_sec\":45}]."

            callGeminiForStartSeconds(apiKey, prompt, framesBase64.map { it.second }, durationSec)
        } catch (_: Exception) {
            null
        }
    }

    private fun callGeminiForStartSeconds(
        apiKey: String,
        prompt: String,
        jpegBase64List: List<String>,
        totalDuration: Int
    ): List<Pair<Int, Int>>? {
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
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

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            doOutput = true
            connectTimeout = 20000
            readTimeout = 25000
        }

        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            return null
        }

        val responseText = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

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
        val clipLen = 30
        val result = mutableListOf<Pair<Int, Int>>()

        for (i in 0 until min(5, arr.length())) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawStart = obj.optInt("start_sec", -1)
            if (rawStart >= 0) {
                val start = min(rawStart, max(0, totalDuration - clipLen))
                val end = min(totalDuration, start + clipLen)
                result.add(start to end)
            }
        }

        return if (result.isNotEmpty()) result else null
    }

    private fun pickFallbackFiveMoments(durationSec: Int): List<Pair<Int, Int>> {
        val clipLen = 30
        if (durationSec <= clipLen) {
            return listOf(0 to durationSec)
        }
        val margin = min(30, durationSec / 10)
        val safeStart = margin
        val safeEnd = max(safeStart + clipLen, durationSec - margin)
        val usableSpan = max(clipLen, safeEnd - safeStart - clipLen)

        return (0 until 5).map { i ->
            val fraction = (i + 0.5) / 5.0
            val start = safeStart + (usableSpan * fraction).toInt()
            val clampedStart = min(start, max(0, durationSec - clipLen))
            val clampedEnd = min(durationSec, clampedStart + clipLen)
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
            .setContentTitle("GTA 6 Clip Studio")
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

    private fun formatTime(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    override fun onDestroy() {
        currentJob?.cancel()
        serviceJob.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
