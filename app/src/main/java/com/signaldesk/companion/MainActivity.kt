package com.signaldesk.companion

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var etServerUrl: EditText
    private lateinit var etPairingCode: EditText
    private lateinit var tvStatus: TextView
    private lateinit var tvSentCount: TextView
    private lateinit var btnPair: Button
    private lateinit var btnStart: Button
    private lateinit var btnPause: Button
    private lateinit var btnResume: Button
    private lateinit var btnStop: Button

    private val prefs by lazy { getSharedPreferences("signaldesk_prefs", MODE_PRIVATE) }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val url = etServerUrl.text.toString().trim()
            val code = etPairingCode.text.toString().trim().uppercase()
            val sid = prefs.getString("session_id", "") ?: ""
            val tok = prefs.getString("companion_token", "") ?: ""
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenCaptureService.EXTRA_SERVER_URL, url)
                putExtra(ScreenCaptureService.EXTRA_PAIRING_CODE, code)
                putExtra(ScreenCaptureService.EXTRA_SESSION_ID, sid)
                putExtra(ScreenCaptureService.EXTRA_COMPANION_TOKEN, tok)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            tvStatus.text = "Screen capture permission cancel kar di gayi."
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        requestMediaProjection()
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getStringExtra(ScreenCaptureService.EXTRA_STATE) ?: return
            val count = intent.getIntExtra(ScreenCaptureService.EXTRA_SENT_COUNT, 0)
            val msg = intent.getStringExtra(ScreenCaptureService.EXTRA_MESSAGE) ?: ""
            tvStatus.text = msg
            tvSentCount.text = "Frames bheje gaye: $count"
            updateButtonsForState(state)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etServerUrl = findViewById(R.id.etServerUrl)
        etPairingCode = findViewById(R.id.etPairingCode)
        tvStatus = findViewById(R.id.tvStatus)
        tvSentCount = findViewById(R.id.tvSentCount)
        btnPair = findViewById(R.id.btnPair)
        btnStart = findViewById(R.id.btnStart)
        btnPause = findViewById(R.id.btnPause)
        btnResume = findViewById(R.id.btnResume)
        btnStop = findViewById(R.id.btnStop)

        // Restore last user-entered Server URL & Pairing Code (never hardcoded)
        etServerUrl.setText(prefs.getString("server_url", ""))
        etPairingCode.setText(prefs.getString("pairing_code", ""))

        btnPair.setOnClickListener { pairWithServer() }
        btnStart.setOnClickListener { startSharingFlow() }
        btnPause.setOnClickListener { sendServiceAction(ScreenCaptureService.ACTION_PAUSE) }
        btnResume.setOnClickListener { sendServiceAction(ScreenCaptureService.ACTION_RESUME) }
        btnStop.setOnClickListener { sendServiceAction(ScreenCaptureService.ACTION_STOP) }

        updateButtonsForState("stopped")
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ScreenCaptureService.BROADCAST_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }

    private fun validateInputs(): Pair<String, String>? {
        val url = etServerUrl.text.toString().trim().trimEnd('/')
        val code = etPairingCode.text.toString().trim().uppercase()
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            tvStatus.text = "Sahi Server URL daalein (https://... jo SignalDesk web app mein dikh raha hai)."
            return null
        }
        if (!code.matches(Regex("^SD-[A-Z0-9]{4,8}$"))) {
            tvStatus.text = "Sahi Pairing Code daalein (example: SD-4829)."
            return null
        }
        prefs.edit().putString("server_url", url).putString("pairing_code", code).apply()
        return url to code
    }

    private fun pairWithServer() {
        val (url, code) = validateInputs() ?: return
        tvStatus.text = "Server se pair ho raha hai..."
        btnPair.isEnabled = false

        CoroutineScope(Dispatchers.IO).launch {
            val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
            val res = ApiClient.pair(url, code, deviceName)
            withContext(Dispatchers.Main) {
                btnPair.isEnabled = true
                if (res.ok) {
                    val sid = res.json?.optString("sessionId", "") ?: ""
                    val tok = res.json?.optString("companionToken", "") ?: ""
                    prefs.edit()
                        .putString("session_id", sid)
                        .putString("companion_token", tok)
                        .apply()
                    tvStatus.text = if (sid.isNotBlank()) {
                        "Paired (Session: $sid)! Ab 'Start Sharing' dabakar 1M chart feed chalu karein."
                    } else {
                        "Paired! Ab 'Start Sharing' dabakar 1M chart feed chalu karein."
                    }
                    btnStart.isEnabled = true
                } else {
                    tvStatus.text = res.errorHinglish ?: "Pairing fail ho gayi."
                }
            }
        }
    }

    private fun startSharingFlow() {
        validateInputs() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestMediaProjection()
    }

    private fun requestMediaProjection() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, ScreenCaptureService::class.java).apply { this.action = action }
        startService(intent)
    }

    private fun updateButtonsForState(state: String) {
        when (state) {
            "sharing" -> {
                btnStart.isEnabled = false
                btnPause.isEnabled = true
                btnResume.isEnabled = false
                btnStop.isEnabled = true
            }
            "paused" -> {
                btnStart.isEnabled = false
                btnPause.isEnabled = false
                btnResume.isEnabled = true
                btnStop.isEnabled = true
            }
            else -> {
                btnStart.isEnabled = true
                btnPause.isEnabled = false
                btnResume.isEnabled = false
                btnStop.isEnabled = false
            }
        }
    }
}
