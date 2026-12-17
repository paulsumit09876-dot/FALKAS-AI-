package com.sumit.falkas

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {
    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var isTorchOn = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestAllPermissions()

        tts = TextToSpeech(this, this)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    request.grant(request.resources)
                }
            }
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)

        VoiceService.onSpeechResult = { text ->
            runOnUiThread {
                val safeText = JSONObject.quote(text)
                webView.evaluateJavascript("window.onNativeSpeech($safeText);", null)
            }
        }
        VoiceService.onPartialResult = { text ->
            runOnUiThread {
                val safeText = JSONObject.quote(text)
                webView.evaluateJavascript("window.onNativePartial($safeText);", null)
            }
        }
    }

    private fun requestAllPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { VoiceService.isSpeaking = true }
                override fun onDone(utteranceId: String?) { VoiceService.isSpeaking = false }
                override fun onError(utteranceId: String?) { VoiceService.isSpeaking = false }
            })
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun toggleSystem(turnOn: Boolean) {
            val intent = Intent(this@MainActivity, VoiceService::class.java)
            if (turnOn) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
                else startService(intent)
            } else {
                stopService(intent)
            }
        }

        @JavascriptInterface
        fun speakText(text: String, langCode: String, pitch: Float, rate: Float) {
            val locale = when {
                langCode.startsWith("bn") -> Locale("bn", "IN")
                langCode.startsWith("hi") -> Locale("hi", "IN")
                else -> Locale("en", "IN")
            }
            tts?.language = locale
            tts?.setPitch(pitch)
            tts?.setSpeechRate(rate)
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "falkas_utt")
        }

        @JavascriptInterface
        fun executeAction(jsonStr: String): String {
            return try {
                val obj = JSONObject(jsonStr)
                val action = obj.optString("action")
                val param = obj.optString("param")

                when (action) {
                    "open_app" -> openInstalledApp(param)
                    "play_media" -> {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://youtube.com{Uri.encode(param)}"))
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                        "Opening media for $param"
                    }
                    "call_contact" -> callPerson(param)
                    "flashlight" -> {
                        val cam = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                        isTorchOn = param.lowercase() != "off"
                        cam.setTorchMode(cam.cameraIdList[0], isTorchOn)
                        "Flashlight turned ${if (isTorchOn) "ON" else "OFF"}"
                    }
                    "volume" -> {
                        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        val dir = if (param.lowercase() == "down") AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE
                        am.adjustVolume(dir, AudioManager.FLAG_SHOW_UI)
                        "Volume adjusted"
                    }
                    "set_alarm" -> {
                        val parts = param.split(":")
                        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                            putExtra(AlarmClock.EXTRA_HOUR, parts.getOrNull(0)?.toIntOrNull() ?: 7)
                            putExtra(AlarmClock.EXTRA_MINUTES, parts.getOrNull(1)?.toIntOrNull() ?: 0)
                            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                        "Alarm set for $param"
                    }
                    "click_text" -> if (FalkasActionService.instance?.clickByText(param) == true) "Clicked $param" else "Enable Accessibility for FALKAS"
                    "type_text" -> if (FalkasActionService.instance?.typeText(param) == true) "Typed $param" else "No active input box"
                    "scroll" -> { FalkasActionService.instance?.scrollScreen(param != "up"); "Scrolled" }
                    "nav" -> { FalkasActionService.instance?.navAction(param); "Done" }
                    "open_accessibility" -> {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        "Opening Accessibility Settings"
                    }
                    else -> "Executed"
                }
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
        }
    }

    private fun openInstalledApp(appName: String): String {
        val pm = packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        val match = apps.firstOrNull {
            pm.getApplicationLabel(it).toString().contains(appName, ignoreCase = true)
        }
        return if (match != null) {
            val launch = pm.getLaunchIntentForPackage(match.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                "Opened ${pm.getApplicationLabel(match)}"
            } else "Cannot launch $appName"
        } else "App $appName not found"
    }

    private fun callPerson(nameOrNum: String): String {
        var number = nameOrNum.filter { it.isDigit() || it == '+' }
        if (number.length < 5) {
            val cursor = contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$nameOrNum%"), null
            )
            cursor?.use { if (it.moveToFirst()) number = it.getString(0) }
        }
        return if (number.isNotEmpty()) {
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$number")).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(intent)
            "Calling $nameOrNum"
        } else "Contact $nameOrNum not found"
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }
}
