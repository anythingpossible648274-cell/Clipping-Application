package com.naahnotmedude.gta6clipper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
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
                        runYouTubeMomentPlanner(url)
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
                        runLocalMomentExtractor(uri)
                    }
                } else {
                    stopSelfForeground()
                }
            }

            else -> stopSelfForeground()
        }

        return START_NOT_STICKY
    }

    private suspend fun runYouTubeMomentPlanner(url: String) {
        setRunningState(true)
        clearSavedClips()
        try {
            publishStatus("Analyzing YouTube link & detecting 5 moments...")
            val apiKey = getLockedGeminiKey()
            val defaultDuration = 7200
            val moments = if (apiKey != null) {
                detectMomentsWithGeminiMetadata(apiKey, url, defaultDuration)
                    ?: pickFallbackFiveMoments(defaultDuration)
            } else {
                pickFallbackFiveMoments(defaultDuration)
            }

            val workDir = File(cacheDir, "clips_work").apply { mkdirs() }
            val savedList = JSONArray()

            moments.forEachIndexed { idx, (startSec, endSec) ->
                val clipNum = idx + 1
                val cardFile = File(workDir, "yt_moment_${clipNum}_${startSec}_${endSec}.jpg")
                renderMomentCardBitmap(
                    title = "GTA 6 YT Moment #$clipNum (${formatTime(startSec)} - ${formatTime(endSec)})",
                    subtitle = "720p 30fps • Top/Bottom Blur Layout Ready • Source: $url",
                    baseFrame = null,
                    outFile = cardFile
                )

                savedList.put(
                    JSONObject()
                        .put("index", clipNum)
                        .put("startSec", startSec)
                        .put("endSec", endSec)
                        .put("path", cardFile.absolutePath)
                )
                clipPrefs.edit().putString(KEY_CLIPS_JSON, savedList.toString()).apply()
                sendProgressBroadcast()
                publishStatus("Background YT Moment [$clipNum/5] ready: ${formatTime(startSec)} -> ${formatTime(endSec)}")
            }

            publishStatus("Done! ${savedList.length()} YouTube moment cards generated in background.")
        } catch (e: Exception) {
            publishStatus("Background YT Error: ${e.message}")
        } finally {
            setRunningState(false)
            stopSelfForeground()
        }
    }

    private suspend fun runLocalMomentExtractor(uri: Uri) {
        setRunningState(true)
        clearSavedClips()
        try {
            publishStatus("Reading local video & extracting frames...")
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

            val savedList = JSONArray()

            moments.forEachIndexed { idx, (startSec, endSec) ->
                val clipNum = idx + 1
                publishStatus("Background Local [$clipNum/5]: Capturing ${formatTime(startSec)} -> ${formatTime(endSec)}...")
                val frame = retriever.getFrameAtTime(startSec * 1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                val outFile = File(workDir, "local_moment_${clipNum}_${startSec}_${endSec}.jpg")

                renderMomentCardBitmap(
                    title = "Clip #$clipNum (${endSec - startSec}s) • ${formatShortRange(startSec, endSec)}",
                    subtitle = "720x1280 30fps • Top & Bottom Blur Frame",
                    baseFrame = frame,
                    outFile = outFile
                )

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

            retriever.release()
            publishStatus("Finished in background! ${savedList.length()} local moment previews ready.")
        } catch (e: Exception) {
            publishStatus("Background Local Error: ${e.message}")
        } finally {
            setRunningState(false)
            stopSelfForeground()
        }
    }

    private fun renderMomentCardBitmap(
        title: String,
        subtitle: String,
        baseFrame: Bitmap?,
        outFile: File
    ) {
        val width = 720
        val height = 1280
        val canvasBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBitmap)

        // Top & Bottom blurred-style ambient bands
        val topPaint = Paint().apply { color = Color.parseColor("#1E293B") }
        val botPaint = Paint().apply { color = Color.parseColor("#0F172A") }
        canvas.drawRect(0f, 0f, width.toFloat(), 300f, topPaint)
        canvas.drawRect(0f, 980f, width.toFloat(), height.toFloat(), botPaint)

        // Center 16:9 area (720x680)
        if (baseFrame != null) {
            val scaledMid = Bitmap.createScaledBitmap(baseFrame, width, 680, true)
            canvas.drawBitmap(scaledMid, 0f, 300f, null)
            scaledMid.recycle()
        } else {
            val midPaint = Paint().apply { color = Color.parseColor("#172554") }
            canvas.drawRect(0f, 300f, width.toFloat(), 980f, midPaint)
        }

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8")
            textSize = 20f
        }

        canvas.drawText(title.take(44), 24f, 80f, textPaint)
        canvas.drawText(subtitle.take(52), 24f, 120f, subPaint)
        canvas.drawText(title.take(44), 24f, 1050f, textPaint)

        FileOutputStream(outFile).use { fos ->
            canvasBitmap.compress(Bitmap.CompressFormat.JPEG, 85, fos)
        }
        canvasBitmap.recycle()
    }

    private fun getLockedGeminiKey(): String? {
        val isLocked = appPrefs.getBoolean("gemini_api_locked", false)
        val key = appPrefs.getString("gemini_api_key", "")?.trim() ?: ""
        return if (isLocked && key.isNotEmpty()) key else null
    }

    private fun detectMomentsWithGeminiMetadata(
        apiKey: String,
        titleOrUrl: String,
        durationSec: Int
    ): List<Pair<Int, Int>>? {
        return try {
            val prompt =
                "Source: '$titleOrUrl'. Assumed duration: $durationSec seconds. " +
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
