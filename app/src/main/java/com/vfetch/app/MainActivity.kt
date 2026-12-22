package com.vfetch.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.DecimalFormat

class MainActivity : AppCompatActivity() {

    private lateinit var folderText: TextView
    private lateinit var pickFolderBtn: Button
    private lateinit var urlInput: EditText
    private lateinit var fetchBtn: Button
    private lateinit var bestBtn: Button
    private lateinit var downloadBtn: Button
    private lateinit var formatSpinner: Spinner
    private lateinit var videoInfo: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var logText: TextView

    private var selectedFolderUri: Uri? = null
    private var formats: List<FormatOption> = emptyList()
    private var pyModule: PyObject? = null
    private var busy = false

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: Exception) {
                // Some providers don't persist; still usable for this session.
            }
            saveFolderUri(uri)
            setFolder(uri)
            appendLog("Save folder set.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        folderText = findViewById(R.id.folderText)
        pickFolderBtn = findViewById(R.id.pickFolderBtn)
        urlInput = findViewById(R.id.urlInput)
        fetchBtn = findViewById(R.id.fetchBtn)
        bestBtn = findViewById(R.id.bestBtn)
        downloadBtn = findViewById(R.id.downloadBtn)
        formatSpinner = findViewById(R.id.formatSpinner)
        videoInfo = findViewById(R.id.videoInfo)
        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.statusText)
        logText = findViewById(R.id.logText)

        pickFolderBtn.setOnClickListener { launchFolderPicker() }
        fetchBtn.setOnClickListener { fetchFormats() }
        bestBtn.setOnClickListener { selectBestFormat() }
        downloadBtn.setOnClickListener { startDownload() }

        initPython()
        restoreFolderOrAsk()
        loadDefaultFormats()
    }

    private fun initPython() {
        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(this))
            }
            pyModule = Python.getInstance().getModule("android_bridge")
            appendLog("Python runtime ready.")
        } catch (e: Exception) {
            appendLog("Python init failed: ${e.message}")
            setStatus("Python runtime failed to start", true)
        }
    }

    private fun restoreFolderOrAsk() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val saved = prefs.getString(KEY_FOLDER_URI, null)
        if (saved != null) {
            val uri = Uri.parse(saved)
            val hasPerm = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
            if (hasPerm) {
                selectedFolderUri = uri
                setFolder(uri)
                return
            }
        }
        // First launch (or permission lost): ask for save folder.
        setStatus("Choose a save folder to continue.", false)
        launchFolderPicker()
    }

    private fun launchFolderPicker() {
        folderPicker.launch(null)
    }

    private fun saveFolderUri(uri: Uri) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_FOLDER_URI, uri.toString()).apply()
    }

    private fun setFolder(uri: Uri) {
        selectedFolderUri = uri
        folderText.text = uri.toString()
        folderText.setTextColor(resources.getColor(R.color.text, theme))
        updateDownloadEnabled()
    }

    private fun loadDefaultFormats() {
        val defaults = listOf(
            FormatOption("best", "Best (video+audio, auto)", "BEST"),
            FormatOption("bv*+ba/b", "Best video + best audio (merge if possible)", "BEST"),
            FormatOption("b", "Best single file", "BEST"),
            FormatOption("ba/b", "Audio only (best)", "AUDIO ONLY")
        )
        setFormats(defaults)
    }

    private fun setFormats(list: List<FormatOption>) {
        formats = list
        val labels = list.map { it.label }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        formatSpinner.adapter = adapter
        updateDownloadEnabled()
    }

    private fun selectBestFormat() {
        if (formats.isNotEmpty()) formatSpinner.setSelection(0)
    }

    private fun updateDownloadEnabled() {
        downloadBtn.isEnabled = !busy && selectedFolderUri != null && urlInput.text.toString().trim().isNotEmpty()
    }

    private fun setBusy(isBusy: Boolean) {
        busy = isBusy
        fetchBtn.isEnabled = !isBusy
        bestBtn.isEnabled = !isBusy
        pickFolderBtn.isEnabled = !isBusy
        downloadBtn.isEnabled = !isBusy && selectedFolderUri != null && urlInput.text.toString().trim().isNotEmpty()
    }

    private fun setStatus(msg: String, isError: Boolean = false) {
        statusText.text = msg
        statusText.setTextColor(resources.getColor(if (isError) R.color.danger else R.color.muted, theme))
    }

    private fun appendLog(msg: String) {
        val prev = logText.text?.toString().orEmpty()
        val line = msg.trim()
        logText.text = if (prev.isBlank()) line else (prev + "\n" + line)
    }

    private fun fetchFormats() {
        val url = urlInput.text.toString().trim()
        if (url.isEmpty()) {
            setStatus("Paste a video URL first.", true)
            return
        }
        val mod = pyModule
        if (mod == null) {
            setStatus("Python runtime not ready.", true)
            return
        }
        updateDownloadEnabled()
        setBusy(true)
        setStatus("Fetching formats...")
        progressBar.isIndeterminate = true
        appendLog("Fetching info for URL...")

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val res = mod.callAttr("fetch_info", url)
                    pyObjToJson(res).toString()
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", (e.message ?: e.toString())).toString()
                }
            }
            progressBar.isIndeterminate = false
            setBusy(false)
            handleFetchResult(result)
        }
    }

    private fun handleFetchResult(resultJson: String) {
        try {
            val obj = JSONObject(resultJson)
            if (!obj.optBoolean("ok", false)) {
                val err = obj.optString("error", "Failed to fetch formats")
                setStatus(err, true)
                appendLog("Error: $err")
                return
            }
            val title = obj.optString("title", "Untitled")
            val uploader = obj.optString("uploader", "")
            val duration = obj.optInt("duration", 0)
            videoInfo.text = buildString {
                append(title)
                if (uploader.isNotBlank()) append("\n").append(uploader)
                if (duration > 0) append("\nDuration: ").append(formatDuration(duration))
            }
            videoInfo.setTextColor(resources.getColor(R.color.text, theme))

            val arr = obj.optJSONArray("formats") ?: JSONArray()
            val options = mutableListOf<FormatOption>()
            options.add(FormatOption("best", "Best (auto)", "BEST"))
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                options.add(formatToOption(f))
            }
            // de-dup by format_id keeping first
            val seen = HashSet<String>()
            val dedup = options.filter { seen.add(it.id + "|" + it.label) }
            setFormats(dedup)
            setStatus("Formats loaded. Choose one and tap Download.")
            appendLog("Loaded ${dedup.size} format options.")
        } catch (e: Exception) {
            setStatus("Failed to parse format info: ${e.message}", true)
        }
    }

    private fun formatToOption(f: JSONObject): FormatOption {
        val id = f.optString("format_id", "")
        val group = f.optString("group", "")
        val ext = f.optString("ext", "")
        val h = f.optInt("height", 0)
        val fps = f.optDouble("fps", 0.0)
        val acodec = f.optString("acodec", "")
        val vcodec = f.optString("vcodec", "")
        val abr = f.optDouble("abr", 0.0)
        val note = f.optString("note", "")
        val label = buildString {
            append("[").append(group).append("] ")
            append(id)
            if (h > 0) append("  ").append(h).append("p")
            if (fps > 0) append("@").append(fps.toInt())
            if (ext.isNotBlank()) append("  ").append(ext)
            if (note.isNotBlank()) append("  (").append(note).append(")")
            if (group == "AUDIO ONLY" && abr > 0) append("  ").append(abr.toInt()).append("kbps")
            if (group == "VIDEO ONLY" && (acodec == "none" || acodec.isBlank())) append("  video-only")
            if (vcodec == "none" && acodec.isNotBlank()) append("  audio")
        }
        return FormatOption(id, label, group)
    }

    private fun startDownload() {
        val url = urlInput.text.toString().trim()
        val folderUri = selectedFolderUri
        if (url.isEmpty()) { setStatus("Paste a URL first.", true); return }
        if (folderUri == null) { setStatus("Choose a save folder first.", true); launchFolderPicker(); return }
        val mod = pyModule ?: run { setStatus("Python runtime not ready.", true); return }
        val selected = formats.getOrNull(formatSpinner.selectedItemPosition) ?: FormatOption("best", "Best (auto)", "BEST")

        setBusy(true)
        progressBar.isIndeterminate = false
        progressBar.progress = 0
        setStatus("Starting download...")
        appendLog("Download started (${selected.id})")

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    downloadWithPython(mod, url, selected.id, folderUri)
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", (e.message ?: e.toString())).toString()
                }
            }
            setBusy(false)
            handleDownloadResult(result)
        }
    }

    private fun downloadWithPython(mod: PyObject, url: String, formatId: String, folderUri: Uri): String {
        val cacheDir = File(cacheDir, "vfetch_downloads").apply { mkdirs() }
        // clean old temp files
        cacheDir.listFiles()?.forEach { it.delete() }

        val listener = ProgressListener { pct, status, speed, eta ->
            runOnUiThread {
                if (pct >= 0) {
                    progressBar.isIndeterminate = false
                    progressBar.progress = pct.toInt().coerceIn(0, 100)
                } else {
                    progressBar.isIndeterminate = true
                }
                val speedText = if (speed > 0) formatRate(speed) else ""
                val etaText = if (eta > 0) " ETA ${formatDuration(eta.toInt())}" else ""
                setStatus("${status.replaceFirstChar { it.uppercase() }} ${if (pct>=0) pct.toInt().toString()+"%" else ""} $speedText$etaText".trim())
            }
        }

        val pyResult = mod.callAttr("download_video", url, formatId, cacheDir.absolutePath, null, listener)
        val result = pyObjToJson(pyResult)
        if (!result.optBoolean("ok", false)) return result.toString()

        val tempPath = result.optString("path", "")
        val name = result.optString("name", "vfetch_download")
        val tempFile = File(tempPath)
        if (!tempFile.exists()) {
            return JSONObject().put("ok", false).put("error", "Temp file missing after download").toString()
        }

        runOnUiThread { setStatus("Saving to selected folder...") }
        val savedUri = copyToSafFolder(tempFile, folderUri, name)
        // cleanup temp file
        tempFile.delete()

        return JSONObject()
            .put("ok", true)
            .put("name", name)
            .put("savedUri", savedUri.toString())
            .toString()
    }

    private fun copyToSafFolder(src: File, treeUri: Uri, displayName: String): Uri {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val resolver = contentResolver
        val mime = guessMime(displayName)

        val existing = DocumentFile.fromTreeUri(this, treeUri)?.findFile(displayName)
        if (existing != null && existing.exists()) {
            existing.delete()
        }

        val destUri = DocumentsContract.createDocument(resolver, parentDocUri, mime, displayName)
            ?: throw IllegalStateException("Could not create file in selected folder. Check folder permissions.")

        resolver.openOutputStream(destUri, "w").use { out ->
            FileInputStream(src).use { input ->
                if (out == null) throw IllegalStateException("Could not open destination output stream.")
                input.copyTo(out)
                out.flush()
            }
        }
        return destUri
    }

    private fun handleDownloadResult(resultJson: String) {
        try {
            val obj = JSONObject(resultJson)
            if (!obj.optBoolean("ok", false)) {
                val err = obj.optString("error", "Download failed")
                setStatus(err, true)
                appendLog("Error: $err")
                progressBar.isIndeterminate = false
                return
            }
            val name = obj.optString("name", "file")
            val savedUri = obj.optString("savedUri", "")
            progressBar.isIndeterminate = false
            progressBar.progress = 100
            setStatus("Saved: $name", false)
            appendLog("Saved to folder: $name")
            if (savedUri.isNotBlank()) appendLog(savedUri)
            Toast.makeText(this, "Download saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            setStatus("Download result parse error: ${e.message}", true)
        }
    }

    private fun guessMime(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".mp4") -> "video/mp4"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".opus") -> "audio/opus"
            else -> "application/octet-stream"
        }
    }

    private fun formatDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun formatRate(bytesPerSec: Double): String {
        if (bytesPerSec <= 0) return ""
        val units = arrayOf("B/s", "KB/s", "MB/s", "GB/s")
        var v = bytesPerSec
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return DecimalFormat("#.##").format(v) + " " + units[i]
    }

    private fun pyObjToJson(obj: PyObject): JSONObject {
        // android_bridge returns Python dict with simple values/lists.
        val jsonStr = obj.toString()
        // PyObject.toString() for dict isn't strict JSON (single quotes). Use Python json.dumps.
        return try {
            val py = Python.getInstance()
            val jsonMod = py.getModule("json")
            val dumped = jsonMod.callAttr("dumps", obj).toString()
            JSONObject(dumped)
        } catch (_: Exception) {
            // Fallback: try parsing directly
            JSONObject(jsonStr)
        }
    }

    data class FormatOption(val id: String, val label: String, val group: String)

    class ProgressListener(private val cb: (Double, String, Double, Double) -> Unit) {
        // Called from Python (Chaquopy)
        fun onProgress(percent: Double, status: String, speed: Double, eta: Double) {
            cb(percent, status, speed, eta)
        }
    }

    companion object {
        private const val PREFS = "vfetch_prefs"
        private const val KEY_FOLDER_URI = "save_folder_uri"
    }
}
