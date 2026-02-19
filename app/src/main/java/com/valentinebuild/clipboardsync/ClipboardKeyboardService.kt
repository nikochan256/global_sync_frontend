package com.valentinebuild.clipboardsync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket

class ClipboardKeyboardService : InputMethodService() {

    private var lastClipText: String? = null
    private var lastServerText: String? = null   // tracks what we last received FROM laptop
    private var tvClipboardPreview: TextView? = null
    private var tvSyncStatus: TextView? = null
    private var clipboardManager: ClipboardManager? = null
    private var vibrator: Vibrator? = null
    private val httpClient = OkHttpClient()
    private val serverUrl = "http://192.168.137.1:5000/clipboard"
    private val handler = Handler(Looper.getMainLooper())
    private var isShifted = false
    private var isCapsLock = false
    private var lastShiftClick = 0L

    private val keyRepeatHandler = Handler(Looper.getMainLooper())
    private var keyRepeatRunnable: Runnable? = null
    private val keyRepeatDelay = 400L
    private val keyRepeatInterval = 80L

    // ── Incoming server (laptop → phone) ──────────────────────
    private val phoneServerPort = 5001
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile private var serverRunning = false

    // ── Theme ─────────────────────────────────────────────────
    private val keyColor      = Color.parseColor("#1c1c1e")
    private val keyDarkColor  = Color.parseColor("#141414")
    private val accentColor   = Color.parseColor("#0a84ff")
    private val textColor     = Color.parseColor("#f5f5f7")
    private val textDimColor  = Color.parseColor("#8e8e93")

    // ── Polling: phone clipboard → laptop (existing) ──────────
    private val pollingRunnable = object : Runnable {
        override fun run() {
            readAndSyncClipboard()
            handler.postDelayed(this, 500)
        }
    }

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        readAndSyncClipboard()
    }

    private val numberRow = arrayOf("1","2","3","4","5","6","7","8","9","0")
    private val qwertyRow = arrayOf("q","w","e","r","t","y","u","i","o","p")
    private val asdfRow   = arrayOf("a","s","d","f","g","h","j","k","l")
    private val zxcvRow   = arrayOf("z","x","c","v","b","n","m")

    companion object {
        const val KEY_LETTER = 0
        const val KEY_NUMBER = 1
        const val TAG = "ClipboardKeyboard"
    }

    // =========================================================
    //  Lifecycle
    // =========================================================

    override fun onCreateInputView(): View {
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        val root = layoutInflater.inflate(R.layout.keyboard_view, null)
        tvClipboardPreview = root.findViewById(R.id.tvClipboardPreview)
        tvSyncStatus = root.findViewById(R.id.tvSyncStatus)

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipboardListener)

        buildRow(root.findViewById(R.id.rowNumbers), numberRow, KEY_NUMBER)
        buildRow(root.findViewById(R.id.rowQwerty),  qwertyRow, KEY_LETTER)
        buildRow(root.findViewById(R.id.rowAsdf),    asdfRow,   KEY_LETTER)
        buildRow(root.findViewById(R.id.rowZxcv),    zxcvRow,   KEY_LETTER, withShift = true)
        buildBottomRow(root.findViewById(R.id.rowBottom))

        // Start existing phone→laptop clipboard poller
        handler.postDelayed(pollingRunnable, 500)
        readAndSyncClipboard()

        // Start new laptop→phone incoming server
        startPhoneServer()

        return root
    }

    override fun onDestroy() {
        super.onDestroy()
        clipboardManager?.removePrimaryClipChangedListener(clipboardListener)
        handler.removeCallbacks(pollingRunnable)
        keyRepeatHandler.removeCallbacksAndMessages(null)
        stopPhoneServer()
    }

    // =========================================================
    //  Incoming HTTP server (laptop → phone)
    //  Runs a minimal ServerSocket that speaks just enough HTTP
    //  to accept:  POST /clipboard  { "text": "..." }
    // =========================================================

    private fun startPhoneServer() {
        serverRunning = true
        serverThread = Thread {
            try {
                serverSocket = ServerSocket(phoneServerPort)
                Log.d(TAG, "[SERVER] Listening on port $phoneServerPort")

                while (serverRunning) {
                    try {
                        val client = serverSocket?.accept() ?: break
                        Thread { handleClient(client) }.start()
                    } catch (e: Exception) {
                        if (serverRunning) Log.e(TAG, "[SERVER] Accept error: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "[SERVER] Could not start: ${e.message}")
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun stopPhoneServer() {
        serverRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverThread?.interrupt()
        Log.d(TAG, "[SERVER] Stopped.")
    }

    // Handles one HTTP connection: reads request, parses JSON, responds.
    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = PrintWriter(socket.getOutputStream(), true)

            // ── Read request line ─────────────────────────────
            val requestLine = reader.readLine() ?: return
            Log.d(TAG, "[SERVER] $requestLine")

            val isPOST = requestLine.startsWith("POST")

            // ── Read headers to find Content-Length ──────────
            var contentLength = 0
            var line = reader.readLine()
            while (!line.isNullOrEmpty()) {
                if (line.lowercase().startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                line = reader.readLine()
            }

            if (!isPOST || contentLength == 0) {
                // Respond 200 to GET or empty requests so the laptop's health checks pass
                writer.print("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK")
                writer.flush()
                return
            }

            // ── Read body ────────────────────────────────────
            val buffer = CharArray(contentLength)
            reader.read(buffer, 0, contentLength)
            val bodyJson = String(buffer)

            val text = JSONObject(bodyJson).optString("text", "")

            if (text.isNotEmpty()) {
                Log.d(TAG, "[SERVER] Received from laptop: \"${text.take(60)}\"")

                handler.post {
                    setAndroidClipboard(text)
                    tvClipboardPreview?.text = text
                    // Blue indicator = received from laptop
                    tvSyncStatus?.setTextColor(Color.parseColor("#0a84ff"))
                }
            }

            // ── Respond 200 ───────────────────────────────────
            val responseBody = """{"message":"Clipboard updated."}"""
            writer.print(
                "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${responseBody.length}\r\n\r\n" +
                        responseBody
            )
            writer.flush()

        } catch (e: Exception) {
            Log.e(TAG, "[SERVER] Client error: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    // =========================================================
    //  Clipboard helpers
    // =========================================================

    // Called when the phone's own clipboard changes → push to laptop
    private fun readAndSyncClipboard() {
        try {
            val clipboard = clipboardManager ?: return
            if (!clipboard.hasPrimaryClip()) return
            val clip = clipboard.primaryClip ?: return
            if (clip.itemCount == 0) return

            val text = clip.getItemAt(0).coerceToText(this).toString()

            if (text.isNotEmpty() && text != lastClipText) {
                lastClipText = text
                Log.d(TAG, "✅ NEW Clipboard: $text")
                handler.post { tvClipboardPreview?.text = text }
                syncToServer(text)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error: ${e.message}")
        }
    }

    // Push phone clipboard text to the laptop server
    private fun syncToServer(text: String) {
        Thread {
            try {
                val json = JSONObject().put("text", text).toString()
                val body = json.toRequestBody("application/json".toMediaType())
                val request = Request.Builder().url(serverUrl).post(body).build()
                val response = httpClient.newCall(request).execute()
                Log.d(TAG, "Synced to laptop: ${response.code}")
                // Green indicator = sent to laptop
                handler.post { tvSyncStatus?.setTextColor(Color.parseColor("#30d158")) }
                response.close()
            } catch (e: Exception) {
                Log.e(TAG, "Sync error: ${e.message}")
                handler.post { tvSyncStatus?.setTextColor(Color.parseColor("#ff453a")) }
            }
        }.start()
    }

    // Set the Android clipboard without triggering an echo back to the laptop.
    // We update lastClipText FIRST so the clipboardListener ignores this change.
    private fun setAndroidClipboard(text: String) {
        try {
            lastClipText = text          // suppress echo — must be set before setPrimaryClip
            lastServerText = text        // remember what the server last gave us
            val clip = ClipData.newPlainText("synced", text)
            clipboardManager?.setPrimaryClip(clip)
            Log.d(TAG, "✅ Android clipboard set from laptop: ${text.take(60)}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set clipboard: ${e.message}")
        }
    }

    // =========================================================
    //  Key builders (unchanged)
    // =========================================================

    private fun buildRow(
        row: LinearLayout,
        keys: Array<String>,
        keyType: Int,
        withShift: Boolean = false
    ) {
        row.removeAllViews()
        if (withShift) row.addView(makeSpecialKey("⇧", 1.5f, accentColor) { onShiftClick() })
        keys.forEach { row.addView(makeLetterKey(it, keyType)) }
        if (withShift) row.addView(makeBackspaceKey())
    }

    private fun buildBottomRow(row: LinearLayout) {
        row.removeAllViews()
        row.addView(makeSpecialKey("?123", 1.8f, keyDarkColor) {})
        row.addView(makeSpaceKey())
        row.addView(makeSpecialKey("↵", 1.8f, accentColor) { onEnter() })
    }

    private fun makeLetterKey(char: String, keyType: Int): TextView {
        val tv = TextView(this)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        lp.setMargins(6, 4, 6, 4)
        tv.layoutParams = lp
        tv.gravity = Gravity.CENTER
        tv.text = applyShift(char)
        tv.setTextColor(textColor)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        tv.isHapticFeedbackEnabled = true
        tv.background = makeKeyBackground(
            if (keyType == KEY_NUMBER) keyDarkColor else keyColor
        )
        tv.tag = char
        attachKeyRepeat(tv) { onLetterKey(char) }
        return tv
    }

    private fun makeSpecialKey(
        label: String,
        weight: Float,
        bgCol: Int,
        action: () -> Unit
    ): TextView {
        val tv = TextView(this)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight)
        lp.setMargins(6, 4, 6, 4)
        tv.layoutParams = lp
        tv.gravity = Gravity.CENTER
        tv.text = label
        tv.setTextColor(if (bgCol == accentColor) Color.WHITE else textDimColor)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        tv.isHapticFeedbackEnabled = true
        tv.background = makeKeyBackground(bgCol)
        attachKeyRepeat(tv) { action() }
        return tv
    }

    private fun makeBackspaceKey(): TextView {
        val tv = TextView(this)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.5f)
        lp.setMargins(6, 4, 6, 4)
        tv.layoutParams = lp
        tv.gravity = Gravity.CENTER
        tv.text = "⌫"
        tv.setTextColor(textDimColor)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
        tv.isHapticFeedbackEnabled = true
        tv.background = makeKeyBackground(keyDarkColor)
        attachKeyRepeat(tv) { onBackspace() }
        return tv
    }

    private fun makeSpaceKey(): TextView {
        val tv = TextView(this)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 5f)
        lp.setMargins(6, 4, 6, 4)
        tv.layoutParams = lp
        tv.gravity = Gravity.CENTER
        tv.text = "space"
        tv.setTextColor(textDimColor)
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        tv.isHapticFeedbackEnabled = true
        tv.background = makeKeyBackground(keyColor)
        attachKeyRepeat(tv) { onSpace() }
        return tv
    }

    private fun makeKeyBackground(color: Int): StateListDrawable {
        val pressed = GradientDrawable().apply {
            setColor(lightenColor(color))
            cornerRadius = 15f
        }
        val normal = GradientDrawable().apply {
            setColor(color)
            cornerRadius = 15f
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun lightenColor(color: Int): Int {
        val factor = 1.4f
        val r = minOf(255, (Color.red(color) * factor).toInt())
        val g = minOf(255, (Color.green(color) * factor).toInt())
        val b = minOf(255, (Color.blue(color) * factor).toInt())
        return Color.rgb(r, g, b)
    }

    // =========================================================
    //  Key repeat (unchanged)
    // =========================================================

    private fun attachKeyRepeat(view: View, action: () -> Unit) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    action()
                    val repeatRunnable = object : Runnable {
                        override fun run() {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            action()
                            keyRepeatHandler.postDelayed(this, keyRepeatInterval)
                        }
                    }
                    keyRepeatRunnable = repeatRunnable
                    keyRepeatHandler.postDelayed(repeatRunnable, keyRepeatDelay)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    keyRepeatHandler.removeCallbacksAndMessages(null)
                    keyRepeatRunnable = null
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val x = event.x
                    val y = event.y
                    if (x < 0 || y < 0 || x > v.width || y > v.height) {
                        v.isPressed = false
                        keyRepeatHandler.removeCallbacksAndMessages(null)
                        keyRepeatRunnable = null
                    }
                    true
                }
                else -> true
            }
        }
    }

    // =========================================================
    //  Key actions (unchanged)
    // =========================================================

    private fun onLetterKey(char: String) {
        val out = if (isShifted || isCapsLock) char.uppercase() else char.lowercase()
        currentInputConnection?.commitText(out, 1)
        if (isShifted && !isCapsLock) {
            isShifted = false
            updateShiftState()
        }
    }

    private fun onShiftClick() {
        val now = System.currentTimeMillis()
        if (now - lastShiftClick < 300) {
            isCapsLock = !isCapsLock
            isShifted = isCapsLock
        } else {
            isShifted = !isShifted
            if (!isShifted) isCapsLock = false
        }
        lastShiftClick = now
        updateShiftState()
    }

    private fun onBackspace() {
        currentInputConnection?.deleteSurroundingText(1, 0)
    }

    private fun onSpace() {
        currentInputConnection?.commitText(" ", 1)
    }

    private fun onEnter() {
        currentInputConnection?.commitText("\n", 1)
    }


    
    private fun applyShift(char: String) =
        if (isShifted || isCapsLock) char.uppercase() else char

    private fun updateShiftState() {
        val view = window?.window?.decorView ?: return
        listOf(R.id.rowQwerty, R.id.rowAsdf, R.id.rowZxcv).forEach { rowId ->
            val row = view.findViewById<LinearLayout>(rowId) ?: return@forEach
            for (i in 0 until row.childCount) {
                val child = row.getChildAt(i) as? TextView ?: continue
                val tag = child.tag as? String ?: continue
                child.text = if (isShifted || isCapsLock) tag.uppercase() else tag.lowercase()
            }
        }
    }
}