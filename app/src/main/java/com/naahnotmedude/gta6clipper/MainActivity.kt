package com.naahnotmedude.gta6clipper

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.util.Locale

data class GeneratedClip(
    val index: Int,
    val startSec: Int,
    val endSec: Int,
    val hookText: String,
    val file: File
)

class MainActivity : AppCompatActivity() {

    private lateinit var tvLogs: TextView
    private lateinit var tvLoginStatus: TextView
    private lateinit var tvSelectedVideo: TextView
    private lateinit var tvApiLockStatus: TextView
    private lateinit var etGeminiApiKey: EditText
    private lateinit var etHookHeader: EditText
    private lateinit var rgClipDuration: RadioGroup
    private lateinit var cbVertical916: CheckBox
    private lateinit var settingsPanel: LinearLayout
    private lateinit var webviewContainer: LinearLayout
    private lateinit var webView: WebView
    private lateinit var rvClips: RecyclerView

    private var cookieFile: File? = null
    private var selectedLocalVideoUri: Uri? = null
    private val generatedClips = mutableListOf<GeneratedClip>()
    private lateinit var clipAdapter: ClipAdapter

    private val prefs by lazy { getSharedPreferences("gta6_clipper_prefs", Context.MODE_PRIVATE) }
    private val clipPrefs by lazy { getSharedPreferences(ClipForegroundService.PREFS_CLIPS, Context.MODE_PRIVATE) }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* handled */ }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                selectedLocalVideoUri = uri
                tvSelectedVideo.text = "Selected: ${uri.lastPathSegment ?: uri}"
                log("Local video selected. Tap 'Cut 5 Viral MP4 Clips'.")
            } else {
                log("No video selected.")
            }
        }

    private val progressReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncStateFromServicePrefs()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        requestNotificationPermissionIfNeeded()

        tvLogs = findViewById(R.id.tvLogs)
        tvLoginStatus = findViewById(R.id.tvLoginStatus)
        tvSelectedVideo = findViewById(R.id.tvSelectedVideo)
        tvApiLockStatus = findViewById(R.id.tvApiLockStatus)
        etGeminiApiKey = findViewById(R.id.etGeminiApiKey)
        etHookHeader = findViewById(R.id.etHookHeader)
        rgClipDuration = findViewById(R.id.rgClipDuration)
        cbVertical916 = findViewById(R.id.cbVertical916)
        settingsPanel = findViewById(R.id.settingsPanel)
        webviewContainer = findViewById(R.id.webviewContainer)
        webView = findViewById(R.id.webView)
        rvClips = findViewById(R.id.rvClips)

        val btnToggleSettings = findViewById<Button>(R.id.btnToggleSettings)
        val btnLockApiKey = findViewById<Button>(R.id.btnLockApiKey)
        val btnUnlockApiKey = findViewById<Button>(R.id.btnUnlockApiKey)
        val btnHookWaitForIt = findViewById<Button>(R.id.btnHookWaitForIt)
        val btnHookInsane = findViewById<Button>(R.id.btnHookInsane)
        val btnYoutubeLogin = findViewById<Button>(R.id.btnYoutubeLogin)
        val btnDoneLogin = findViewById<Button>(R.id.btnDoneLogin)
        val btnAnalyzeAndClip = findViewById<Button>(R.id.btnAnalyzeAndClip)
        val btnPickLocalVideo = findViewById<Button>(R.id.btnPickLocalVideo)
        val btnClipLocalVideo = findViewById<Button>(R.id.btnClipLocalVideo)
        val etUrl = findViewById<EditText>(R.id.etUrl)

        loadSavedApiKeyState()
        checkExistingCookieFile()

        btnToggleSettings.setOnClickListener {
            settingsPanel.visibility =
                if (settingsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        btnLockApiKey.setOnClickListener {
            val key = etGeminiApiKey.text.toString().trim()
            if (key.isEmpty()) {
                Toast.makeText(this, "Pehle Gemini API Key daalein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit()
                .putString("gemini_api_key", key)
                .putBoolean("gemini_api_locked", true)
                .apply()
            applyLockUiState(isLocked = true, key = key)
            Toast.makeText(this, "Gemini API Key locked & saved", Toast.LENGTH_SHORT).show()
        }

        btnUnlockApiKey.setOnClickListener {
            prefs.edit().putBoolean("gemini_api_locked", false).apply()
            val savedKey = prefs.getString("gemini_api_key", "") ?: ""
            applyLockUiState(isLocked = false, key = savedKey)
        }

        btnHookWaitForIt.setOnClickListener {
            etHookHeader.setText("WAIT FOR IT!")
        }

        btnHookInsane.setOnClickListener {
            etHookHeader.setText("GTA 6 INSANE!")
        }

        clipAdapter = ClipAdapter(
            items = generatedClips,
            onPlay = { clip -> showClipPreviewDialog(clip) },
            onDownload = { clip -> saveClipToPublicDownloads(clip) }
        )
        rvClips.layoutManager = LinearLayoutManager(this)
        rvClips.adapter = clipAdapter

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        webView.webViewClient = WebViewClient()

        btnYoutubeLogin.setOnClickListener {
            webviewContainer.visibility = View.VISIBLE
            webView.loadUrl("https://accounts.google.com/ServiceLogin?service=youtube")
        }

        btnDoneLogin.setOnClickListener {
            CookieManager.getInstance().flush()
            exportYoutubeCookies()
            webviewContainer.visibility = View.GONE
        }

        btnAnalyzeAndClip.setOnClickListener {
            val url = etUrl.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, "YouTube video/stream link daalein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startBackgroundYouTubeMoments(url)
        }

        btnPickLocalVideo.setOnClickListener {
            pickVideoLauncher.launch("video/*")
        }

        btnClipLocalVideo.setOnClickListener {
            val uri = selectedLocalVideoUri
            if (uri == null) {
                Toast.makeText(this, "Pehle phone se koi video select karein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startBackgroundLocalMedia3(uri)
        }

        syncStateFromServicePrefs()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ClipForegroundService.ACTION_PROGRESS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(progressReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(progressReceiver, filter)
        }
        syncStateFromServicePrefs()
    }

    override fun onStop() {
        try {
            unregisterReceiver(progressReceiver)
        } catch (_: Exception) {
        }
        super.onStop()
    }

    private fun showClipPreviewDialog(clip: GeneratedClip) {
        if (!clip.file.exists() || clip.file.length() == 0L) {
            Toast.makeText(this, "Clip file not found.", Toast.LENGTH_SHORT).show()
            return
        }
        if (clip.file.extension.equals("txt", ignoreCase = true)) {
            Toast.makeText(this, "Yeh timestamp plan file hai—MP4 play karne ke liye Local Video cut karein.", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B1120.toInt())
            setPadding(24, 24, 24, 24)
        }

        val header = TextView(this).apply {
            text = "Reel #${clip.index} • ${clip.hookText}"
            setTextColor(0xFF38BDF8.toInt())
            textSize = 15f
            setPadding(0, 0, 0, 16)
        }

        val videoView = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                920
            )
            setVideoURI(Uri.fromFile(clip.file))
            setOnPreparedListener { mp ->
                mp.isLooping = true
                start()
            }
        }

        val closeBtn = Button(this).apply {
            text = "Close Preview"
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF334155.toInt())
            setOnClickListener {
                videoView.stopPlayback()
                dialog.dismiss()
            }
        }

        container.addView(header)
        container.addView(videoView)
        container.addView(closeBtn)

        dialog.setContentView(container)
        dialog.show()
    }

    private fun getSelectedClipSeconds(): Int {
        return when (rgClipDuration.checkedRadioButtonId) {
            R.id.rb20s -> 20
            R.id.rb60s -> 60
            else -> 30
        }
    }

    private fun getHookHeaderText(): String {
        return etHookHeader.text.toString().trim().ifEmpty { "WAIT FOR IT!" }
    }

    private fun startBackgroundYouTubeMoments(url: String) {
        val intent = Intent(this, ClipForegroundService::class.java).apply {
            action = ClipForegroundService.ACTION_START_YOUTUBE
            putExtra(ClipForegroundService.EXTRA_YT_URL, url)
            putExtra(ClipForegroundService.EXTRA_CLIP_SEC, getSelectedClipSeconds())
            putExtra(ClipForegroundService.EXTRA_HOOK_TEXT, getHookHeaderText())
            putExtra(ClipForegroundService.EXTRA_VERTICAL_916, cbVertical916.isChecked)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "Gemini AI hype timestamps background mein nikal raha hai!", Toast.LENGTH_LONG).show()
    }

    private fun startBackgroundLocalMedia3(uri: Uri) {
        val intent = Intent(this, ClipForegroundService::class.java).apply {
            action = ClipForegroundService.ACTION_START_LOCAL
            putExtra(ClipForegroundService.EXTRA_LOCAL_URI, uri.toString())
            putExtra(ClipForegroundService.EXTRA_CLIP_SEC, getSelectedClipSeconds())
            putExtra(ClipForegroundService.EXTRA_HOOK_TEXT, getHookHeaderText())
            putExtra(ClipForegroundService.EXTRA_VERTICAL_916, cbVertical916.isChecked)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        Toast.makeText(this, "Media3 9:16 MP4 clipping background mein shuru!", Toast.LENGTH_LONG).show()
    }

    private fun syncStateFromServicePrefs() {
        val lastLog = clipPrefs.getString(ClipForegroundService.KEY_LAST_LOG, null)
        if (!lastLog.isNullOrBlank()) {
            tvLogs.text = lastLog
        }

        val jsonStr = clipPrefs.getString(ClipForegroundService.KEY_CLIPS_JSON, "[]") ?: "[]"
        val arr = JSONArray(jsonStr)
        val restored = mutableListOf<GeneratedClip>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val path = obj.optString("path", "")
            val f = File(path)
            if (f.exists() && f.length() > 0) {
                restored.add(
                    GeneratedClip(
                        index = obj.optInt("index", i + 1),
                        startSec = obj.optInt("startSec", 0),
                        endSec = obj.optInt("endSec", 30),
                        hookText = obj.optString("hook", "WAIT FOR IT!"),
                        file = f
                    )
                )
            }
        }
        generatedClips.clear()
        generatedClips.addAll(restored)
        clipAdapter.notifyDataSetChanged()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun checkExistingCookieFile() {
        val f = File(filesDir, "yt_cookies.txt")
        if (f.exists() && f.length() > 0) {
            cookieFile = f
            tvLoginStatus.text = "YouTube Status: Account Synced"
            tvLoginStatus.setTextColor(0xFF4ADE80.toInt())
        }
    }

    private fun loadSavedApiKeyState() {
        val savedKey = prefs.getString("gemini_api_key", "") ?: ""
        val isLocked = prefs.getBoolean("gemini_api_locked", false) && savedKey.isNotEmpty()
        applyLockUiState(isLocked = isLocked, key = savedKey)
    }

    private fun applyLockUiState(isLocked: Boolean, key: String) {
        etGeminiApiKey.setText(key)
        etGeminiApiKey.isEnabled = !isLocked
        if (isLocked) {
            tvApiLockStatus.text = "Gemini API Key: LOCKED & SAVED"
            tvApiLockStatus.setTextColor(0xFF4ADE80.toInt())
        } else {
            tvApiLockStatus.text = "Gemini API Key: Unlocked"
            tvApiLockStatus.setTextColor(0xFFFBBF24.toInt())
        }
    }

    private fun exportYoutubeCookies() {
        val cookieManager = CookieManager.getInstance()
        val ytCookies = cookieManager.getCookie("https://www.youtube.com") ?: ""
        val googleCookies = cookieManager.getCookie("https://accounts.google.com") ?: ""

        if (ytCookies.isEmpty()) {
            log("No YouTube cookies found. Please sign in first.")
            return
        }

        val file = File(filesDir, "yt_cookies.txt")
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")

        fun appendCookies(raw: String, domain: String) {
            raw.split(";").forEach { item ->
                val parts = item.trim().split("=", limit = 2)
                if (parts.size == 2) {
                    sb.append("$domain\tTRUE\t/\tTRUE\t2147483647\t${parts[0]}\t${parts[1]}\n")
                }
            }
        }

        appendCookies(ytCookies, ".youtube.com")
        appendCookies(googleCookies, ".google.com")

        file.writeText(sb.toString())
        cookieFile = file
        tvLoginStatus.text = "YouTube Status: Account Synced"
        tvLoginStatus.setTextColor(0xFF4ADE80.toInt())
        log("Cookies saved locally.")
    }

    private fun saveClipToPublicDownloads(clip: GeneratedClip) {
        try {
            val ext = clip.file.extension.lowercase(Locale.US).ifEmpty { "mp4" }
            val mime = if (ext == "txt") "text/plain" else "video/mp4"
            val displayName = "GTA6_Reel_${clip.index}_${formatTime(clip.startSec).replace(":", "-")}.$ext"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/GTA6_Clips")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                uri?.let { targetUri ->
                    contentResolver.openOutputStream(targetUri)?.use { outStream ->
                        FileInputStream(clip.file).use { inStream ->
                            inStream.copyTo(outStream)
                        }
                    }
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "GTA6_Clips").apply { mkdirs() }
                clip.file.copyTo(File(dir, displayName), overwrite = true)
            }
            Toast.makeText(this, "Saved: $displayName", Toast.LENGTH_SHORT).show()
            log("Saved to Downloads/GTA6_Clips/$displayName")
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatTime(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun log(msg: String) {
        runOnUiThread {
            tvLogs.text = msg
        }
    }

    private class ClipAdapter(
        private val items: List<GeneratedClip>,
        private val onPlay: (GeneratedClip) -> Unit,
        private val onDownload: (GeneratedClip) -> Unit
    ) : RecyclerView.Adapter<ClipAdapter.ClipViewHolder>() {

        class ClipViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvTitle: TextView = view.findViewById(R.id.tvClipTitle)
            val tvMeta: TextView = view.findViewById(R.id.tvClipMeta)
            val btnPlay: Button = view.findViewById(R.id.btnPlayClip)
            val btnDownload: Button = view.findViewById(R.id.btnDownloadClip)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ClipViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_clip_result, parent, false)
            return ClipViewHolder(v)
        }

        override fun onBindViewHolder(holder: ClipViewHolder, position: Int) {
            val clip = items[position]
            val dur = clip.endSec - clip.startSec
            holder.tvTitle.text = "Reel ${clip.index} (${dur}s) • ${formatRange(clip.startSec, clip.endSec)}"
            holder.tvMeta.text = "Hook: ${clip.hookText} • ${maxOf(1L, clip.file.length() / (1024 * 1024))} MB"
            holder.btnPlay.setOnClickListener { onPlay(clip) }
            holder.btnDownload.setOnClickListener { onDownload(clip) }
        }

        override fun getItemCount(): Int = items.size

        private fun formatRange(start: Int, end: Int): String {
            fun fmt(x: Int) = String.format(Locale.US, "%02d:%02d", x / 60, x % 60)
            return "${fmt(start)} - ${fmt(end)}"
        }
    }
}
