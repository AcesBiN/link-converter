package com.acesbin.linkconverter

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    // ---- colours ----
    private val cBg = Color.parseColor("#111214")
    private val cCard = Color.parseColor("#1B1C20")
    private val cField = Color.parseColor("#0D0E10")
    private val cLine = Color.parseColor("#2A2C31")
    private val cText = Color.parseColor("#F2F2F3")
    private val cMute = Color.parseColor("#9A9CA3")
    private val cMp4 = Color.parseColor("#FF5A4E")
    private val cMp3 = Color.parseColor("#38C793")
    private val cErr = Color.parseColor("#FF8A80")

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var urlInput: EditText
    private lateinit var mp4Btn: TextView
    private lateinit var mp3Btn: TextView
    private lateinit var qualityRow: LinearLayout
    private lateinit var convertBtn: TextView
    private lateinit var statusCard: LinearLayout
    private lateinit var statusTitle: TextView
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var filesBox: LinearLayout
    private lateinit var updateBtn: TextView

    private var format = "mp4"
    private var quality = "720"
    @Volatile private var busy = false

    companion object {
        private val engineLock = Any()
        @Volatile private var engineReady = false
        private val URL_RE = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        private val ALLOWED_RE = Regex(
            """^https?://([a-z0-9-]+\.)*(youtube\.com|youtu\.be|instagram\.com)(/|$)""",
            RegexOption.IGNORE_CASE
        )
        private val QUALITIES = mapOf(
            "mp4" to listOf("360" to "360p", "480" to "480p", "720" to "720p", "1080" to "1080p"),
            "mp3" to listOf("128" to "128k", "192" to "192k", "320" to "320k")
        )
        private val DEFAULT_Q = mapOf("mp4" to "720", "mp3" to "192")
        private const val PREFS = "lc"
        private const val KEY_FILES = "files"
        private const val KEY_LAST_UPDATE = "lastEngineUpdate"
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = cBg
        window.navigationBarColor = cBg
        setContentView(buildUi())
        selectFormat("mp4")
        renderFiles()
        handleShare(intent)

        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
        prepareEngine()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = URL_RE.find(text)?.value ?: return
        urlInput.setText(url)
        urlInput.setSelection(url.length)
    }

    // ------------------------------------------------------------------ engine

    private fun prepareEngine() {
        if (engineReady) { maybeAutoUpdate(); return }
        showStatus("Getting ready…", "First launch only: setting up the converter.", null, cMute)
        setBusy(true)
        Thread {
            val err = try { ensureEngine(); null } catch (e: Throwable) { e.message ?: e.toString() }
            ui.post {
                setBusy(false)
                if (err == null) { hideStatus(); maybeAutoUpdate() }
                else showStatus("Setup failed", err, null, cErr)
            }
        }.start()
    }

    private fun ensureEngine() {
        synchronized(engineLock) {
            if (engineReady) return
            YoutubeDL.getInstance().init(applicationContext)
            FFmpeg.getInstance().init(applicationContext)
            engineReady = true
        }
    }

    /** Quietly refresh yt-dlp every 3 days so YouTube/Instagram changes don't break it. */
    private fun maybeAutoUpdate() {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE, 0L)
        if (System.currentTimeMillis() - last < TimeUnit.DAYS.toMillis(3)) return
        Thread {
            try {
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                prefs.edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
            } catch (_: Throwable) { /* try again next launch */ }
        }.start()
    }

    private fun manualUpdate() {
        if (busy) return
        setBusy(true)
        showStatus("Updating engine…", "Downloading the latest version.", -1, cMute)
        Thread {
            val msg = try {
                ensureEngine()
                val r = YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
                val v = YoutubeDL.getInstance().versionName(applicationContext) ?: ""
                if (r == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) "Already up to date $v".trim()
                else "Updated to $v".trim()
            } catch (e: Throwable) {
                "Update failed: " + (e.message ?: e.toString())
            }
            ui.post {
                setBusy(false)
                showStatus("Engine", msg, null, cMute)
            }
        }.start()
    }

    // ------------------------------------------------------------------ convert

    private fun startConvert() {
        if (busy) return
        val raw = urlInput.text.toString().trim()
        val url = URL_RE.find(raw)?.value ?: raw
        if (url.isEmpty()) { toast("Paste a link first"); return }
        if (!ALLOWED_RE.containsMatchIn(url)) { toast("That isn't a YouTube or Instagram link"); return }

        val fmt = format
        val q = quality
        val accent = if (fmt == "mp3") cMp3 else cMp4
        setBusy(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showStatus("Starting…", url, -1, accent)

        Thread {
            val work = File(cacheDir, "job_" + System.currentTimeMillis())
            try {
                ensureEngine()
                work.mkdirs()
                val req = YoutubeDLRequest(url)
                req.addOption("--no-playlist")
                req.addOption("--no-mtime")
                req.addOption("-o", work.absolutePath + "/%(title).80B [%(id)s].%(ext)s")
                if (fmt == "mp3") {
                    req.addOption("-f", "bestaudio/best")
                    req.addOption("-x")
                    req.addOption("--audio-format", "mp3")
                    req.addOption("--audio-quality", q + "K")
                    req.addOption("--embed-metadata")
                } else {
                    req.addOption(
                        "-f",
                        "bv*[height<=$q][ext=mp4]+ba[ext=m4a]/b[height<=$q][ext=mp4]/bv*[height<=$q]+ba/b[height<=$q]/b"
                    )
                    req.addOption("--merge-output-format", "mp4")
                    req.addOption("--remux-video", "mp4")
                }

                val pid = "job" + System.nanoTime()
                YoutubeDL.getInstance().execute(req, pid, false) { progress, _, line ->
                    ui.post {
                        when {
                            line.contains("[ExtractAudio]") || line.contains("[Merger]") ||
                                line.contains("[VideoRemuxer]") || line.contains("[Metadata]") ->
                                showStatus("Converting…", "Almost done", -1, accent)
                            progress > 0f ->
                                showStatus("Downloading ${progress.toInt()}%", url, progress.toInt(), accent)
                        }
                    }
                }

                val out = work.listFiles()
                    ?.filter { it.isFile && it.extension.equals(fmt, true) }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("Nothing was produced. Try another quality.")

                showOnUi("Saving…", out.nameWithoutExtension, -1, accent)
                val uri = saveToDownloads(out, fmt)
                addFile(out.name, uri.toString(), fmt, out.length())
                ui.post {
                    showStatus("Saved ✓", "Downloads/LinkConverter · tap it below to open", 100, accent)
                    urlInput.setText("")
                    renderFiles()
                }
            } catch (e: Throwable) {
                val msg = cleanError(e.message ?: e.toString())
                ui.post { showStatus("Couldn't convert", msg, null, cErr) }
            } finally {
                work.deleteRecursively()
                ui.post {
                    setBusy(false)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }.start()
    }

    private fun cleanError(raw: String): String {
        val line = raw.lines().lastOrNull { it.contains("ERROR") } ?: raw.lines().lastOrNull { it.isNotBlank() } ?: raw
        val msg = line.replace(Regex("""^.*?ERROR:\s*"""), "").trim()
        return when {
            msg.contains("login", true) || msg.contains("cookies", true) ->
                "This post needs a login (private or age-restricted). Only public videos work."
            msg.contains("Unable to resolve", true) || msg.contains("Network", true) ->
                "No internet connection?"
            else -> msg.take(240) + "\n\nIf this keeps happening, tap “Update engine”."
        }
    }

    private fun saveToDownloads(src: File, fmt: String): Uri {
        val mime = if (fmt == "mp3") "audio/mpeg" else "video/mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, src.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LinkConverter")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Couldn't create the file in Downloads")
            contentResolver.openOutputStream(uri).use { os ->
                requireNotNull(os) { "Couldn't write to Downloads" }
                src.inputStream().use { it.copyTo(os) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LinkConverter")
            dir.mkdirs()
            val dest = File(dir, src.name)
            src.copyTo(dest, overwrite = true)
            val latch = CountDownLatch(1)
            var result: Uri? = null
            MediaScannerConnection.scanFile(this, arrayOf(dest.absolutePath), arrayOf(mime)) { _, u ->
                result = u
                latch.countDown()
            }
            latch.await(10, TimeUnit.SECONDS)
            return result ?: Uri.fromFile(dest)
        }
    }

    // ------------------------------------------------------------------ saved files list

    private fun loadFiles(): JSONArray =
        try { JSONArray(getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_FILES, "[]")) }
        catch (_: Throwable) { JSONArray() }

    @Synchronized
    private fun addFile(name: String, uri: String, fmt: String, size: Long) {
        val old = loadFiles()
        val arr = JSONArray()
        arr.put(JSONObject().put("name", name).put("uri", uri).put("fmt", fmt).put("size", size))
        for (i in 0 until minOf(old.length(), 29)) arr.put(old.get(i))
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_FILES, arr.toString()).apply()
    }

    private fun renderFiles() {
        filesBox.removeAllViews()
        val arr = loadFiles()
        if (arr.length() == 0) {
            filesBox.addView(text("Nothing yet. Converted files show up here.", 14f, cMute))
            return
        }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val fmt = o.optString("fmt")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                isClickable = true
                background = rippleless()
                setOnClickListener { openFile(Uri.parse(o.optString("uri")), fmt) }
            }
            row.addView(tag(fmt))
            row.addView(text(o.optString("name").replace(Regex("""\s\[[^\]]+]\.(mp4|mp3)$"""), ""), 14f, cText).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), 0, dp(10), 0)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(text(sizeStr(o.optLong("size")), 12f, cMute))
            if (i > 0) filesBox.addView(divider())
            filesBox.addView(row)
        }
    }

    private fun openFile(uri: Uri, fmt: String) {
        val mime = if (fmt == "mp3") "audio/mpeg" else "video/mp4"
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            toast("No app found to play this file")
        } catch (_: Throwable) {
            toast("Couldn't open — it may have been deleted")
        }
    }

    // ------------------------------------------------------------------ UI state

    private fun selectFormat(f: String) {
        format = f
        quality = DEFAULT_Q.getValue(f)
        styleToggle(mp4Btn, f == "mp4", cMp4, Color.WHITE)
        styleToggle(mp3Btn, f == "mp3", cMp3, Color.parseColor("#06281B"))
        renderQualities()
    }

    private fun renderQualities() {
        qualityRow.removeAllViews()
        val accent = if (format == "mp3") cMp3 else cMp4
        QUALITIES.getValue(format).forEachIndexed { i, (value, label) ->
            val chip = text(label, 14f, cText).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                val on = value == quality
                background = rounded(if (on) cLine else cField, 10, if (on) accent else cLine)
                setTextColor(if (on) cText else cMute)
                typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setOnClickListener { quality = value; renderQualities() }
            }
            qualityRow.addView(chip, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (i > 0) leftMargin = dp(8)
            })
        }
    }

    private fun setBusy(b: Boolean) {
        busy = b
        convertBtn.alpha = if (b) 0.4f else 1f
        convertBtn.isEnabled = !b
        updateBtn.isEnabled = !b
        updateBtn.alpha = if (b) 0.4f else 1f
    }

    /** progress: null = hide bar, -1 = indeterminate, 0..100 = value */
    private fun showStatus(title: String, body: String, progress: Int?, accent: Int) {
        statusCard.visibility = View.VISIBLE
        statusTitle.text = title
        statusTitle.setTextColor(if (accent == cErr) cErr else cText)
        statusText.text = body
        if (progress == null) {
            progressBar.visibility = View.GONE
        } else {
            progressBar.visibility = View.VISIBLE
            progressBar.progressTintList = ColorStateList.valueOf(accent)
            progressBar.indeterminateTintList = ColorStateList.valueOf(accent)
            progressBar.isIndeterminate = progress < 0
            if (progress >= 0) progressBar.progress = progress
        }
    }

    private fun showOnUi(title: String, body: String, progress: Int?, accent: Int) =
        ui.post { showStatus(title, body, progress, accent) }

    private fun hideStatus() { statusCard.visibility = View.GONE }

    // ------------------------------------------------------------------ layout

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(32))
        }

        root.addView(text("Link Converter", 26f, cText).apply { typeface = Typeface.DEFAULT_BOLD })
        root.addView(text("YouTube & Instagram → MP4 or MP3", 14f, cMute).apply {
            setPadding(0, dp(2), 0, dp(18))
        })

        // --- main card
        val card = card()
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        urlInput = EditText(this).apply {
            hint = "Paste a YouTube or Instagram link"
            setHintTextColor(cMute)
            setTextColor(cText)
            textSize = 15f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { startConvert(); true } else false }
            background = rounded(cField, 12, cLine)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        inputRow.addView(urlInput, LinearLayout.LayoutParams(0, -2, 1f))
        val paste = button("Paste", cLine, cText).apply {
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()
                if (t.isNullOrBlank()) toast("Clipboard is empty")
                else { val u = URL_RE.find(t)?.value ?: t.trim(); urlInput.setText(u); urlInput.setSelection(u.length) }
            }
        }
        inputRow.addView(paste, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        card.addView(inputRow)

        val seg = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(14), 0, dp(4)) }
        mp4Btn = button("MP4 video", cField, cMute).apply { textSize = 17f; setPadding(0, dp(16), 0, dp(16)); setOnClickListener { selectFormat("mp4") } }
        mp3Btn = button("MP3 audio", cField, cMute).apply { textSize = 17f; setPadding(0, dp(16), 0, dp(16)); setOnClickListener { selectFormat("mp3") } }
        seg.addView(mp4Btn, LinearLayout.LayoutParams(0, -2, 1f))
        seg.addView(mp3Btn, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
        card.addView(seg)

        card.addView(text("Quality", 13f, cMute).apply { setPadding(dp(2), dp(10), 0, dp(6)) })
        qualityRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        card.addView(qualityRow)

        convertBtn = button("Convert", cText, Color.parseColor("#111214")).apply {
            textSize = 17f
            setPadding(0, dp(17), 0, dp(17))
            setOnClickListener { startConvert() }
        }
        card.addView(convertBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        root.addView(card)

        // --- status card
        statusCard = card().apply { visibility = View.GONE }
        statusTitle = text("", 15f, cText).apply { typeface = Typeface.DEFAULT_BOLD }
        statusText = text("", 13f, cMute).apply { setPadding(0, dp(4), 0, 0); maxLines = 6; ellipsize = TextUtils.TruncateAt.END }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressBackgroundTintList = ColorStateList.valueOf(cField)
        }
        statusCard.addView(statusTitle)
        statusCard.addView(progressBar, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(10) })
        statusCard.addView(statusText)
        root.addView(statusCard)

        // --- saved files
        root.addView(text("SAVED FILES", 12f, cMute).apply {
            letterSpacing = 0.08f
            setPadding(dp(4), dp(10), 0, dp(8))
        })
        filesBox = card()
        root.addView(filesBox)

        // --- footer
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        footer.addView(text("Saved to Downloads/LinkConverter", 12f, cMute), LinearLayout.LayoutParams(0, -2, 1f))
        updateBtn = button("Update engine", cCard, cText).apply {
            textSize = 13f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { manualUpdate() }
        }
        footer.addView(updateBtn)
        root.addView(footer)

        return ScrollView(this).apply {
            setBackgroundColor(cBg)
            isFillViewport = true
            addView(root)
        }
    }

    // ------------------------------------------------------------------ view helpers

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(fill: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun rippleless() = GradientDrawable().apply { setColor(Color.TRANSPARENT) }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(cCard, 16, cLine)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
    }

    private fun text(s: String, sp: Float, color: Int) = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(color)
    }

    private fun button(label: String, bg: Int, fg: Int) = text(label, 16f, fg).apply {
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        background = rounded(bg, 12)
        isClickable = true
        isFocusable = true
    }

    private fun styleToggle(v: TextView, on: Boolean, accent: Int, onText: Int) {
        v.background = rounded(if (on) accent else cField, 12, if (on) accent else cLine)
        v.setTextColor(if (on) onText else cMute)
    }

    private fun tag(fmt: String) = text(fmt.uppercase(), 11f, if (fmt == "mp3") Color.parseColor("#06281B") else Color.WHITE).apply {
        typeface = Typeface.DEFAULT_BOLD
        background = rounded(if (fmt == "mp3") cMp3 else cMp4, 6)
        setPadding(dp(6), dp(3), dp(6), dp(3))
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(cLine)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }

    private fun sizeStr(b: Long): String =
        if (b >= 1_000_000_000) String.format("%.1f GB", b / 1e9) else String.format("%.1f MB", b / 1e6)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
