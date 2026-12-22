package com.jarvis.companion

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import android.Manifest
import android.content.pm.PackageManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.telecom.TelecomManager

class MainActivity : Activity() {

    private val model = "gemini-2.0-flash"
    private val history = JSONArray()
    private lateinit var chatText: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var statusText: TextView
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    private val callReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.jarvis.companion.INCOMING_CALL") {
                val name = intent.getStringExtra("name") ?: "Unknown"
                val number = intent.getStringExtra("number") ?: ""
                val msg = if (number.isNotEmpty()) "$name ($number) se call aa raha hai" else "$name se call aa raha hai"
                append("ULTRON", msg)
            }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == UltronService.ACTION_STATE) {
                val state = intent.getStringExtra(UltronService.EXTRA_STATE) ?: ""
                val msg = intent.getStringExtra(UltronService.EXTRA_MESSAGE) ?: ""
                runOnUiThread {
                    if (::statusText.isInitialized) {
                        statusText.text = "$state • $msg"
                        statusText.setTextColor(when (state) {
                            "STANDBY" -> Color.parseColor("#3FB950")
                            "LISTENING_CMD", "ACKNOWLEDGING" -> Color.parseColor("#58A6FF")
                            "PROCESSING", "SPEAKING" -> Color.parseColor("#D29922")
                            "ERROR" -> Color.parseColor("#F85149")
                            else -> Color.parseColor("#8B949E")
                        })
                    }
                }
            }
        }
    }

    private val systemPrompt =
        "You are ULTRON, a personal AI assistant. Speak naturally in Hindi or Hinglish. " +
        "Be polite, friendly and concise. " +
        "When the user asks you to do something on the phone, reply with ONLY one JSON object and nothing else. " +
        "Allowed actions: " +
        "{\"action\":\"open_app\",\"app\":\"<app name in English as shown on the phone, e.g. YouTube>\"} , " +
        "{\"action\":\"flashlight\",\"state\":\"on\" or \"off\"} , " +
        "{\"action\":\"volume\",\"direction\":\"up\" or \"down\",\"steps\":2} , " +
        "{\"action\":\"whatsapp_message\",\"contact\":\"<contact name>\",\"text\":\"<message text>\"} , " +
        "{\"action\":\"call\",\"contact\":\"<contact name>\"} , " +
        "{\"action\":\"alarm\",\"hour\":6,\"minute\":30,\"label\":\"<short label>\"} , " +
        "{\"action\":\"timer\",\"seconds\":300} , " +
        "{\"action\":\"vibrate\"} , " +
        "{\"action\":\"battery\"} , " +
        "{\"action\":\"reject_call\"}. " +
        "Write contact names in English letters as they would be saved in a phone. " +
        "Any action JSON may include an optional note field. " +
        "You cannot automatically answer/pick incoming calls because of Android security. " +
        "Reject call is best-effort and may not work on all phones. " +
        "For any other phone action, say politely in plain text that you cannot do it yet. " +
        "For normal conversation reply in plain text, never JSON."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this) {
            if (it == TextToSpeech.SUCCESS) tts?.language = Locale("hi", "IN")
        }
        IncomingCallReceiver.initTts(this)
        requestPhonePermissions()

        val key = getSharedPreferences("jarvis", Context.MODE_PRIVATE).getString("api_key", "")
        if (key.isNullOrEmpty()) showKeyScreen() else {
            showChatScreen()
            handleVoiceCommandExtra(intent)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleVoiceCommandExtra(intent)
    }

    private fun handleVoiceCommandExtra(intent: Intent?) {
        val cmd = intent?.getStringExtra("voice_command")?.trim()
        if (!cmd.isNullOrEmpty()) {
            intent?.removeExtra("voice_command")
            if (::statusText.isInitialized) {
                statusText.text = "Command from wake-word: ${cmd.take(30)}"
                statusText.setTextColor(Color.parseColor("#58A6FF"))
            }
            // Treat as if user typed/spoke it
            append("You", cmd)
            val low = cmd.lowercase()
            when {
                listOf("battery", "battery status", "battery level", "battery kitni", "battery check", "phone battery").any { low.contains(it) } -> {
                    append("ULTRON", batteryText())
                }
                listOf("vibrate", "phone vibrate", "vibrate phone").any { low.contains(it) } -> {
                    vibratePhone()
                    append("ULTRON", "Phone vibrate kar diya.")
                }
                listOf("flashlight on", "torch on", "flash on", "light on", "flashlight on karo", "torch on karo").any { low.contains(it) } -> {
                    append("ULTRON", setFlashlight(true))
                }
                listOf("flashlight off", "torch off", "flash off", "light off", "flashlight off karo", "torch off karo", "flashlight band", "torch band").any { low.contains(it) } -> {
                    append("ULTRON", setFlashlight(false))
                }
                listOf("volume up", "volume badhao", "awaz badhao", "sound badhao").any { low.contains(it) } -> {
                    append("ULTRON", changeVolume(true, 2))
                }
                listOf("volume down", "volume kam", "awaz kam", "sound kam").any { low.contains(it) } -> {
                    append("ULTRON", changeVolume(false, 2))
                }
                else -> askGemini(cmd)
            }
        }
    }

    private fun requestPhonePermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CALL_LOG)
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 10)
        }
    }

    override fun onResume() {
        super.onResume()
        val callFilter = IntentFilter("com.jarvis.companion.INCOMING_CALL")
        val stateFilter = IntentFilter(UltronService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(callReceiver, callFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(stateReceiver, stateFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(callReceiver, callFilter)
            registerReceiver(stateReceiver, stateFilter)
        }
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(callReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(stateReceiver) } catch (_: Exception) {}
    }

    private fun applyInsets(v: LinearLayout) {
        v.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(32, insets.systemWindowInsetTop + 16, 32, insets.systemWindowInsetBottom + 16)
            insets
        }
    }

    private fun showKeyScreen() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0D1117"))
        }
        applyInsets(layout)
        val label = TextView(this).apply {
            text = "Gemini API key daalo (sirf is phone me save hogi)"
            setTextColor(Color.WHITE)
            textSize = 16f
        }
        val keyInput = EditText(this).apply {
            hint = "API key"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val save = Button(this).apply {
            text = "Save"
            setOnClickListener {
                val k = keyInput.text.toString().trim()
                if (k.isNotEmpty()) {
                    getSharedPreferences("jarvis", Context.MODE_PRIVATE)
                        .edit().putString("api_key", k).apply()
                    showChatScreen()
                }
            }
        }
        layout.addView(label)
        layout.addView(keyInput)
        layout.addView(save)
        setContentView(layout)
    }

    private fun showChatScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
        }
        applyInsets(root)

        val title = TextView(this).apply {
            text = "ULTRON"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#58A6FF"))
        }

        statusText = TextView(this).apply {
            text = "Service: IDLE"
            textSize = 13f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 8, 0, 8)
        }

        chatText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#C9D1D9"))
        }
        scroll = ScrollView(this).apply { addView(chatText) }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        input = EditText(this).apply {
            hint = "Kuch likho ya bolo..."
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val send = Button(this).apply {
            text = "Send"
            setOnClickListener { onSend() }
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val mic = Button(this).apply {
            text = "🎤"
            setOnClickListener { startListening() }
        }
        row.addView(mic)
        row.addView(send)

        // BG controls
        val bgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 0)
        }
        val startBg = Button(this).apply {
            text = "Start BG Listen"
            setOnClickListener { startBackgroundService(true) }
        }
        val stopBg = Button(this).apply {
            text = "Stop BG"
            setOnClickListener { stopBackgroundService() }
        }
        bgRow.addView(startBg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bgRow.addView(stopBg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        root.addView(title)
        root.addView(statusText)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(row)
        root.addView(bgRow)
        setContentView(root)

        append("ULTRON", "Namaste! Main ULTRON hoon. Start BG Listen dabao, phir kahin se bhi \"Hey ULTRON\" bolo.")
    }

    private fun startBackgroundService(listen: Boolean) {
        try {
            val needed = mutableListOf<String>()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (needed.isNotEmpty()) {
                requestPermissions(needed.toTypedArray(), 1)
                statusText.text = "Permission allow karo, phir Start dabao"
                statusText.setTextColor(Color.parseColor("#F0A500"))
                return
            }
            val svc = Intent(this, UltronService::class.java).apply {
                if (listen) action = UltronService.ACTION_START_LISTEN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
            statusText.text = "Starting BG Listen..."
            statusText.setTextColor(Color.parseColor("#58A6FF"))
        } catch (e: Exception) {
            statusText.text = "Service error: ${e.message}"
            statusText.setTextColor(Color.parseColor("#F85149"))
        }
    }

    private fun stopBackgroundService() {
        try {
            startService(Intent(this, UltronService::class.java).apply { action = UltronService.ACTION_STOP })
            statusText.text = "Service stopped"
            statusText.setTextColor(Color.parseColor("#8B949E"))
        } catch (_: Exception) {}
    }

    private fun append(who: String, msg: String) {
        if (who == "ULTRON" && !msg.startsWith("Error")) {
            tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "ultron")
        }
        runOnUiThread {
            chatText.append("$who: $msg\n\n")
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun onSend() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        append("You", text)
        val low = text.lowercase()

        when {
            listOf("battery", "battery status", "battery level", "battery kitni", "battery check", "phone battery").any { low.contains(it) } -> {
                append("ULTRON", batteryText())
            }
            listOf("vibrate", "phone vibrate", "vibrate phone", "vibrate my phone").any { low.contains(it) } -> {
                vibratePhone()
                append("ULTRON", "Phone vibrate kar diya.")
            }
            listOf("flashlight on", "torch on", "flash on", "light on", "flashlight on karo", "torch on karo").any { low.contains(it) } -> {
                append("ULTRON", setFlashlight(true))
            }
            listOf("flashlight off", "torch off", "flash off", "light off", "flashlight off karo", "torch off karo", "flashlight band", "torch band").any { low.contains(it) } -> {
                append("ULTRON", setFlashlight(false))
            }
            listOf("volume up", "volume badhao", "awaz badhao", "sound badhao").any { low.contains(it) } -> {
                append("ULTRON", changeVolume(true, 2))
            }
            listOf("volume down", "volume kam", "awaz kam", "sound kam").any { low.contains(it) } -> {
                append("ULTRON", changeVolume(false, 2))
            }
            listOf("call reject", "reject call", "call cut", "call kaato", "call katao", "reject karo", "call cut karo").any { low.contains(it) } -> {
                val ok = tryRejectCall()
                append("ULTRON", if (ok) "Call reject kar diya." else "Call reject nahi ho paya.")
            }
            else -> askGemini(text)
        }
    }

    private fun tryRejectCall(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val telecom = getSystemService(TELECOM_SERVICE) as TelecomManager
                telecom.endCall()
            } else false
        } catch (e: Exception) {
            false
        }
    }

    private fun batteryText(): String {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return "Battery $pct percent hai, " + if (charging) "charger laga hai." else "charger nahi laga hai."
    }

    private fun vibratePhone() {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(150)
        }
    }

    private fun askGemini(text: String) {
        val key = getSharedPreferences("jarvis", Context.MODE_PRIVATE).getString("api_key", "") ?: ""
        history.put(
            JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text)))
        )
        Thread {
            try {
                val body = JSONObject()
                    .put("systemInstruction", JSONObject().put("parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))))
                    .put("contents", history)

                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                conn.connectTimeout = 20000
                conn.readTimeout = 120000
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                if (code !in 200..299) throw RuntimeException("API error $code")
                val resp = conn.inputStream.bufferedReader().use { it.readText() }

                val parts = JSONObject(resp).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                val sb = StringBuilder()
                for (j in 0 until parts.length()) sb.append(parts.getJSONObject(j).optString("text"))
                val answer = sb.toString().ifEmpty { "(khali jawab aaya)" }

                history.put(
                    JSONObject().put("role", "model")
                        .put("parts", JSONArray().put(JSONObject().put("text", answer)))
                )
                while (history.length() > 30) {
                    history.remove(0)
                    history.remove(0)
                }
                val act = extractJson(answer)
                if (act != null) runOnUiThread { handleAction(act) } else append("ULTRON", answer)
            } catch (e: Exception) {
                if (history.length() > 0) history.remove(history.length() - 1)
                append("ULTRON", "Error: ${e.message}")
            }
        }.start()
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            append("ULTRON", "Is phone me speech recognition available nahi hai.")
            return
        }
        tts?.stop()
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrEmpty()) { input.setText(t); onSend() }
            }
            override fun onError(error: Int) {
                input.hint = "Kuch likho ya bolo..."
                if (error != 11 && error != 5) append("ULTRON", "Sun nahi paya (error $error). Dobara try karo.")
            }
            override fun onReadyForSpeech(p: Bundle?) { input.hint = "Sun raha hoon..." }
            override fun onEndOfSpeech() { input.hint = "Kuch likho ya bolo..." }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
        }
        recognizer?.startListening(i)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (granted) {
                // Prefer starting BG service if user was trying to enable hands-free
                if (::statusText.isInitialized && statusText.text.toString().contains("Permission", ignoreCase = true)) {
                    startBackgroundService(true)
                } else {
                    startListening()
                }
            } else {
                if (::statusText.isInitialized) {
                    statusText.text = "Mic / notification permission denied"
                    statusText.setTextColor(Color.parseColor("#F85149"))
                }
            }
        }
        if (requestCode == 10 && grantResults.isNotEmpty()) {
            // general permissions granted
        }
    }

    override fun onDestroy() {
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }

    private fun extractJson(s: String): JSONObject? {
        val a = s.indexOf('{')
        val b = s.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return try {
            JSONObject(s.substring(a, b + 1)).takeIf { it.has("action") }
        } catch (e: Exception) {
            null
        }
    }

    private fun handleAction(a: JSONObject) {
        when (a.optString("action")) {
            "open_app" -> {
                val name = a.optString("app").trim()
                append("ULTRON", openApp(name))
            }
            "flashlight" -> {
                val on = a.optString("state").lowercase() != "off"
                append("ULTRON", setFlashlight(on))
            }
            "volume" -> {
                val up = a.optString("direction").lowercase() != "down"
                val steps = a.optInt("steps", 2).coerceIn(1, 5)
                append("ULTRON", changeVolume(up, steps))
            }
            "vibrate" -> {
                vibratePhone()
                append("ULTRON", "Phone vibrate kar diya.")
            }
            "battery" -> {
                append("ULTRON", batteryText())
            }
            "reject_call" -> {
                val ok = tryRejectCall()
                append("ULTRON", if (ok) "Call reject kar diya." else "Call reject nahi ho paya.")
            }
            "whatsapp_message" -> {
                val c = a.optString("contact").trim()
                val t = a.optString("text").trim()
                if (c.isEmpty() || t.isEmpty()) {
                    append("ULTRON", "Kisko kya msg bhejna hai, ye samajh nahi aaya.")
                    return
                }
                append("ULTRON", withContact(c) { num -> sendWhatsApp(num, t) })
            }
            "call" -> {
                val c = a.optString("contact").trim()
                if (c.isEmpty()) {
                    append("ULTRON", "Kisko call karna hai, ye samajh nahi aaya.")
                    return
                }
                append("ULTRON", withContact(c) { num -> dial(num) })
            }
            "alarm" -> {
                val h = a.optInt("hour", -1)
                val mi = a.optInt("minute", 0)
                if (h !in 0..23 || mi !in 0..59) {
                    append("ULTRON", "Alarm ka time samajh nahi aaya.")
                    return
                }
                val label = a.optString("label", "ULTRON")
                append("ULTRON", setAlarm(h, mi, label))
            }
            "timer" -> {
                val s = a.optInt("seconds", 0)
                if (s !in 1..86400) {
                    append("ULTRON", "Timer ka time samajh nahi aaya.")
                    return
                }
                append("ULTRON", setTimer(s))
            }
            else -> {
                append("ULTRON", "Ye kaam abhi allowed nahi hai.")
            }
        }
    }

    private fun openApp(name: String): String {
        if (name.isEmpty()) return "App ka naam samajh nahi aaya."
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
        val q = name.lowercase()
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            ?: return "$name naam ka app nahi mila."
        val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return "$name khul nahi paya."
        startActivity(intent)
        return "$name khol diya."
    }

    private fun setFlashlight(on: Boolean): String {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                val c = cm.getCameraCharacteristics(it)
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: return "Is phone me flashlight nahi mili."
            cm.setTorchMode(id, on)
            if (on) "Flashlight on kar di." else "Flashlight off kar di."
        } catch (e: Exception) {
            "Flashlight nahi chal payi: ${e.message}"
        }
    }

    private fun changeVolume(up: Boolean, steps: Int): String {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        repeat(steps) {
            am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                if (it == steps - 1) AudioManager.FLAG_SHOW_UI else 0
            )
        }
        return if (up) "Volume badha diya." else "Volume kam kar diya."
    }

    private val skipWords = setOf("bhai", "bhaiya", "bhaiyya", "didi", "sir", "ji", "mam", "madam")

    private fun findContacts(name: String): List<Pair<String, String>> {
        val out = LinkedHashMap<String, Pair<String, String>>()
        val words = listOf(name) + name.split(" ").filter { it.length >= 3 && it.lowercase() !in skipWords }
        for (w in words) {
            val cur = contentResolver.query(
                Uri.parse("content://com.android.contacts/data/phones"),
                arrayOf("display_name", "data1"),
                "display_name LIKE ?", arrayOf("%$w%"), null
            )
            cur?.use {
                while (it.moveToNext()) {
                    val n = it.getString(0) ?: continue
                    val num = it.getString(1) ?: continue
                    out[n + num] = n to num
                }
            }
        }
        return out.values.toList()
    }

    private fun withContact(name: String, done: (String) -> String): String {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 2)
            return "Contacts permission chahiye. Allow karke dobara bolo."
        }
        val found = findContacts(name)
        if (found.isEmpty()) return "\"$name\" naam ka contact nahi mila."
        if (found.size == 1) return done(found[0].second)
        append("ULTRON", "Kai contacts mile. Pehla wala use kar raha hoon.")
        return done(found[0].second)
    }

    private fun waNumber(raw: String): String {
        val plus = raw.trim().startsWith("+")
        var d = raw.filter { it.isDigit() }
        if (!plus) {
            if (d.length == 11 && d.startsWith("0")) d = d.substring(1)
            if (d.length == 10) d = "91$d"
        }
        return d
    }

    private fun sendWhatsApp(rawNumber: String, text: String): String {
        val uri = Uri.parse("https://wa.me/" + waNumber(rawNumber) + "?text=" + Uri.encode(text))
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg))
                return "WhatsApp mein msg likh diya. Send tumhe dabana hai."
            } catch (e: Exception) {}
        }
        return "WhatsApp nahi khul paya."
    }

    private fun dial(num: String): String {
        return try {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num")))
            "Dialer khol diya. Call button tumhe dabana hai."
        } catch (e: Exception) {
            "Dialer nahi khul paya."
        }
    }

    private fun setAlarm(h: Int, m: Int, label: String): String {
        return try {
            val i = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, h)
                .putExtra(AlarmClock.EXTRA_MINUTES, m)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            startActivity(i)
            "Alarm laga diya: %02d:%02d".format(h, m)
        } catch (e: Exception) {
            "Alarm nahi lag paya: ${e.message}"
        }
    }

    private fun setTimer(seconds: Int): String {
        return try {
            val i = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            startActivity(i)
            "Timer laga diya: ${seconds / 60} min ${seconds % 60} sec"
        } catch (e: Exception) {
            "Timer nahi lag paya: ${e.message}"
        }
    }
}
