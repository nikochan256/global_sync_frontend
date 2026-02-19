package com.valentinebuild.clipboardsync

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Request notification permission for Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                100
            )
        }

        // Start foreground service
        val intent = Intent(this, ClipboardForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        // If accessibility service is not enabled, send user to enable it
        if (!isAccessibilityServiceEnabled()) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        // Programmatic layout with test button
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
        }

        val testButton = Button(this).apply {
            text = "Test Clipboard"
        }

        testButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

            // Write to clipboard
            val clip = ClipData.newPlainText("test", "Hello from ClipboardSync!")
            clipboard.setPrimaryClip(clip)
            Log.d("ClipboardTest", "Written to clipboard")

            // Immediately read back
            val readBack = clipboard.primaryClip?.getItemAt(0)?.text
            Log.d("ClipboardTest", "Read back: $readBack")

            // Register listener
            clipboard.addPrimaryClipChangedListener {
                val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)
                Log.d("ClipboardTest", "Listener fired! Text: $text")
            }

            Toast.makeText(this, "Test done - check Logcat", Toast.LENGTH_SHORT).show()
        }

        layout.addView(testButton)
        setContentView(layout)
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expectedService = "$packageName/${ClipboardAccessibilityService::class.java.name}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(":").any {
            it.equals(expectedService, ignoreCase = true)
        }
    }
}