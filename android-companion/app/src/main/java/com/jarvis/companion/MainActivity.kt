package com.jarvis.companion

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {

    // Confirmed available model (2026)
    private val model = "gemini-3.8-flash"
    private val history = JSONArray()
    private lateinit var chatText: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var statusText: TextView
    private lateinit var micBtn: Button
    private lateinit var stopSpeakBtn: Button
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var isSpeaking = false
    private var serviceRunning = false

    private val systemPrompt =
        "You are JARVIS, a personal AI assistant. Speak naturally in Hindi or Hinglish. " +
        "Be polite, friendly and concise. " +
        "When the user asks you to do something on the phone, reply with ONLY one JSON object and nothing else. " +
        "Allowed actions: " +
        "{\"action\":\"open_app\",\"app\":\"<app name in English as shown on the phone, e.g. YouTube>\"} , " +
        "{\"action\":\"flashlight\",\"state\":\"on\" or \"off\"} , " +
        "{\"action\":\"volume\",\"direction\":\"up\" or \"down\",\"steps\":2}, " +
        "{\"action\":\"whatsapp_message\",\"contact\":\"<contact name>\",\"text\":\"<message text>\"} , " +
        "{\"action\":\"call\",\"contact\":\"<contact name>\"} , " +
        "{\"action\":\"alarm\",\"hour\":6,\"minute\":30,\"label\":\"<short label>\"} , " +
        "{\"action\":\"timer\",\"seconds\":300}. " +
        "Write contact names in English letters as they would be saved in a phone. " +
        "Write the message text in the same language and style the user wanted. " +
        "Any action JSON may include an optional note field: one short Hinglish sentence telling the user which part of the request you could NOT do. " +
        "For any other phone action, say politely in plain text that you cannot do it yet. " +
        "For normal conversation reply in plain text, never JSON."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0D1117")
        window.navigationBarColor = Color.parseColor("#0D1117")

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                // Prefer male voice when available
                val voices = tts?.voices
                voices?.firstOrNull { it.locale.language == "hi" && it.name.contains("male", ignoreCase = true) }
                    ?.let { tts?.voice = it }
                tts?.setSpeechRate(1.0f)
                tts?.setPitch(0.95f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                        runOnUiThread {
                            stopSpeakBtn.isEnabled = true
                            statusText.text = "Speaking..."
                            statusText.setTextColor(Color.parseColor("#A371F7"))
                        }
                    }
                    override fun onDone(utteranceId: String?) {
                        isSpeaking = false
                        runOnUiThread {
                            stopSpeakBtn.isEnabled = false
                            if (!isListening) {
                                statusText.text = "JARVIS ready"
                                statusText.setTextColor(Color.parseColor("#3FB950"))
                            }
                        }
                    }
                    override fun onError(utteranceId: String?) {
                        isSpeaking = false
                        runOnUiThread { stopSpeakBtn.isEnabled = false }
                    }
                })
            }
        }

        val key = getSharedPreferences("jarvis", Context.MODE_PRIVATE).getString("api_key", "")
        if (key.isNullOrEmpty()) showKeyScreen() else showChatScreen()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(color: String, radius: Float = 16f): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = radius * resources.displayMetrics.density
        }
    }

    private fun applyInsets(v: LinearLayout) {
        v.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(dp(16), insets.systemWindowInsetTop + dp(12), dp(16), insets.systemWindowInsetBottom + dp(12))
            insets
        }
    }

    private fun showKeyScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            gravity = Gravity.CENTER
            applyInsets(this)
        }

        val title = TextView(this).apply {
            text = "JARVIS"
            setTextColor(Color.parseColor("#58A6FF"))
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }

        val sub = TextView(this).apply {
            text = "Gemini API Key daalo\n(Key is stored only on this device)"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(24))
        }

        val keyInput = EditText(this).apply {
            hint = "AIza..."
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = roundedBg("#161B22")
        }

        val saveBtn = Button(this).apply {
            text = "Save & Continue"
            setTextColor(Color.WHITE)
            background = roundedBg("#238636")
            setOnClickListener {
                val k = keyInput.text.toString().trim()
                if (k.length > 10) {
                    getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().putString("api_key", k).apply()
                    showChatScreen()
                } else {
                    keyInput.error = "Valid key daalo"
                }
            }
        }

        root.addView(title)
        root.addView(sub)
        root.addView(keyInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })
        root.addView(saveBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
    }

    private fun showChatScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D1117"))
            applyInsets(this)
        }

        statusText = TextView(this).apply {
            text = "JARVIS ready"
            setTextColor(Color.parseColor("#3FB950"))
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        }

        scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        chatText = TextView(this).apply {
            setTextColor(Color.parseColor("#C9D1D9"))
            textSize = 15f
            setPadding(dp(4), dp(4), dp(4), dp(4))
            text = "Namaste! Main JARVIS hoon. Kya kar sakta hoon aapke liye?\n"
        }
        scroll.addView(chatText)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }

        input = EditText(this).apply {
            hint = "Type or speak..."
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg("#161B22", 20f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        micBtn = Button(this).apply {
            text = "🎤"
            setTextColor(Color.WHITE)
            background = roundedBg("#1F6FEB", 20f)
            setOnClickListener { toggleListening() }
        }

        stopSpeakBtn = Button(this).apply {
            text = "⏹"
            setTextColor(Color.WHITE)
            background = roundedBg("#DA3633", 20f)
            isEnabled = false
            setOnClickListener { stopSpeaking() }
        }

        val sendBtn = Button(this).apply {
            text = "Send"
            setTextColor(Color.WHITE)
            background = roundedBg("#238636", 20f)
            setOnClickListener { sendMessage() }
        }

        inputRow.addView(input)
        inputRow.addView(micBtn, LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        inputRow.addView(stopSpeakBtn, LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })
        inputRow.addView(sendBtn, LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })

        // Background control row
        val bgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val startBgBtn = Button(this).apply {
            text = "Start BG Listen"
            setTextColor(Color.WHITE)
            background = roundedBg("#238636", 12f)
            setOnClickListener { startBackgroundService(true) }
        }
        val stopBgBtn = Button(this).apply {
            text = "Stop BG"
            setTextColor(Color.WHITE)
            background = roundedBg("#DA3633", 12f)
            setOnClickListener { stopBackgroundService() }
        }
        bgRow.addView(startBgBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        bgRow.addView(stopBgBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        root.addView(statusText)
        root.addView(scroll)
        root.addView(inputRow)
        root.addView(bgRow)
        setContentView(root)

        // Start foreground service (notification only; actual mic starts on user action)
        startBackgroundService(false)
        requestNeededPermissions()
    }

    private fun startBackgroundService(listen: Boolean) {
        try {
            val svc = Intent(this, JarvisService::class.java).apply {
                if (listen) action = JarvisService.ACTION_START_LISTEN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            serviceRunning = true
            if (listen) {
                statusText.text = "Background listening ON (see notification)"
                statusText.setTextColor(Color.parseColor("#58A6FF"))
                Toast.makeText(this, "Background listening started. Use notification to stop.", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Service start failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopBackgroundService() {
        try {
            val svc = Intent(this, JarvisService::class.java).apply { action = JarvisService.ACTION_STOP }
            startService(svc)
            serviceRunning = false
            statusText.text = "JARVIS ready"
            statusText.setTextColor(Color.parseColor("#3FB950"))
            Toast.makeText(this, "Background listening stopped", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) { /* ignore */ }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 100)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 || requestCode == 101) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (requestCode == 101) startListening()
            } else {
                statusText.text = "Microphone permission denied"
                statusText.setTextColor(Color.parseColor("#F85149"))
                Toast.makeText(this, "Mic permission zaroori hai. Settings se allow karo.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun appendChat(who: String, msg: String) {
        chatText.append("$who: $msg\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun speak(text: String) {
        val id = UUID.randomUUID().toString()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun stopSpeaking() {
        tts?.stop()
        isSpeaking = false
        stopSpeakBtn.isEnabled = false
        statusText.text = "JARVIS ready"
        statusText.setTextColor(Color.parseColor("#3FB950"))
    }

    private fun sendMessage(textOverride: String? = null) {
        val text = textOverride ?: input.text.toString().trim()
        if (text.isEmpty()) return
        if (textOverride == null) input.setText("")
        appendChat("You", text)
        statusText.text = "Thinking..."
        statusText.setTextColor(Color.parseColor("#D29922"))

        Thread {
            try {
                val reply = callGemini(text)
                runOnUiThread {
                    handleReply(reply)
                    if (!isSpeaking && !isListening) {
                        statusText.text = "JARVIS ready"
                        statusText.setTextColor(Color.parseColor("#3FB950"))
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    appendChat("JARVIS", "Error: ${e.message}")
                    statusText.text = "Error"
                    statusText.setTextColor(Color.parseColor("#F85149"))
                }
            }
        }.start()
    }

    private fun toggleListening() {
        if (isListening) {
            stopListening()
        } else {
            startListening()
        }
    }

    private fun stopListening() {
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {}
        isListening = false
        micBtn.text = "🎤"
        micBtn.background = roundedBg("#1F6FEB", 20f)
        statusText.text = "JARVIS ready"
        statusText.setTextColor(Color.parseColor("#3FB950"))
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText.text = "Speech recognition not available"
            statusText.setTextColor(Color.parseColor("#F85149"))
            Toast.makeText(this, "Google Speech Services install / enable karo", Toast.LENGTH_LONG).show()
            return
        }

        // Always recreate for reliability
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                runOnUiThread {
                    statusText.text = "Listening... (Hindi/Hinglish)"
                    statusText.setTextColor(Color.parseColor("#58A6FF"))
                    micBtn.text = "🔴"
                    micBtn.background = roundedBg("#DA3633", 20f)
                }
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                runOnUiThread {
                    statusText.text = "Processing speech..."
                    statusText.setTextColor(Color.parseColor("#D29922"))
                }
            }
            override fun onError(error: Int) {
                isListening = false
                val msg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Audio error"
                    SpeechRecognizer.ERROR_CLIENT -> "Client error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Permission denied"
                    SpeechRecognizer.ERROR_NETWORK -> "Network error"
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
                    SpeechRecognizer.ERROR_NO_MATCH -> "Kuch samajh nahi aaya"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy"
                    SpeechRecognizer.ERROR_SERVER -> "Server error"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Bolna shuru nahi hua"
                    else -> "Error $error"
                }
                runOnUiThread {
                    statusText.text = msg
                    statusText.setTextColor(Color.parseColor("#F85149"))
                    micBtn.text = "🎤"
                    micBtn.background = roundedBg("#1F6FEB", 20f)
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        // soft fail – ready again
                        statusText.postDelayed({
                            if (!isListening) {
                                statusText.text = "JARVIS ready"
                                statusText.setTextColor(Color.parseColor("#3FB950"))
                            }
                        }, 1500)
                    }
                }
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull() ?: ""
                runOnUiThread {
                    micBtn.text = "🎤"
                    micBtn.background = roundedBg("#1F6FEB", 20f)
                    if (spoken.isNotEmpty()) {
                        input.setText(spoken)
                        sendMessage(spoken)
                    } else {
                        statusText.text = "JARVIS ready"
                        statusText.setTextColor(Color.parseColor("#3FB950"))
                    }
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            // Prefer Hindi, fall back works for Hinglish/English
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // Prefer offline if available
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            statusText.text = "Start listen failed: ${e.message}"
            statusText.setTextColor(Color.parseColor("#F85149"))
        }
    }

    private fun callGemini(userText: String): String {
        val key = getSharedPreferences("jarvis", Context.MODE_PRIVATE).getString("api_key", "") ?: ""
        if (key.isEmpty()) throw Exception("API key missing")

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")

        val contents = JSONArray()
        // system as first user message for compatibility
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
        contents.put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", "Samajh gaya. Main JARVIS hoon."))))

        // Keep only last 10 turns (20 messages) to stay fast
        val start = maxOf(0, history.length() - 20)
        for (i in start until history.length()) {
            contents.put(history.getJSONObject(i))
        }
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))))

        val body = JSONObject()
            .put("contents", contents)
            .put("generationConfig", JSONObject()
                .put("temperature", 0.7)
                .put("maxOutputTokens", 1024)
            )

        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val response = stream.bufferedReader().use { it.readText() }

        if (code !in 200..299) {
            throw Exception("API $code: ${response.take(200)}")
        }

        val json = JSONObject(response)
        val candidates = json.optJSONArray("candidates")
            ?: throw Exception("No candidates in response")
        if (candidates.length() == 0) throw Exception("Empty candidates")

        val text = candidates
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()

        // save to history
        history.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))))
        history.put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", text))))
        while (history.length() > 20) {
            history.remove(0)
            history.remove(0)
        }

        return text
    }

    private fun handleReply(reply: String) {
        val trimmed = reply.trim()
        // Try to extract JSON even if model wraps it
        val jsonCandidate = if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            trimmed
        } else {
            val start = trimmed.indexOf('{')
            val end = trimmed.lastIndexOf('}')
            if (start >= 0 && end > start) trimmed.substring(start, end + 1) else null
        }

        if (jsonCandidate != null) {
            try {
                val obj = JSONObject(jsonCandidate)
                val action = obj.optString("action")
                if (action.isNotEmpty()) {
                    val result = when (action) {
                        "open_app" -> openApp(obj.optString("app"))
                        "flashlight" -> toggleFlashlight(obj.optString("state") == "on")
                        "volume" -> changeVolume(obj.optString("direction"), obj.optInt("steps", 1))
                        "whatsapp_message" -> sendWhatsApp(obj.optString("contact"), obj.optString("text"))
                        "call" -> makeCall(obj.optString("contact"))
                        "alarm" -> setAlarm(obj.optInt("hour"), obj.optInt("minute"), obj.optString("label", "Alarm"))
                        "timer" -> setTimer(obj.optInt("seconds", 60))
                        else -> "Ye action abhi support nahi hai."
                    }
                    val note = obj.optString("note", "")
                    val msg = if (note.isNotEmpty()) "$result\n$note" else result
                    appendChat("JARVIS", msg)
                    speak(msg)
                    return
                }
            } catch (_: Exception) {
                // fall through to normal text
            }
        }
        appendChat("JARVIS", trimmed)
        speak(trimmed)
    }

    private fun openApp(appName: String): String {
        return try {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(intent, 0)
            val match = apps.find {
                it.loadLabel(pm).toString().equals(appName, ignoreCase = true) ||
                it.activityInfo.packageName.contains(appName.replace(" ", "").lowercase())
            }
            if (match != null) {
                val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
                startActivity(launch)
                "$appName khol diya."
            } else {
                "$appName nahi mila."
            }
        } catch (e: Exception) {
            "App open nahi ho paya: ${e.message}"
        }
    }

    private fun toggleFlashlight(on: Boolean): String {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Flashlight nahi mila."
            cm.setTorchMode(id, on)
            if (on) "Flashlight on kar diya." else "Flashlight off kar diya."
        } catch (e: Exception) {
            "Flashlight control nahi ho paya."
        }
    }

    private fun changeVolume(direction: String, steps: Int): String {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val dir = if (direction == "up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            repeat(steps.coerceIn(1, 5)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            }
            "Volume ${if (direction == "up") "badha" else "ghata"} diya."
        } catch (e: Exception) {
            "Volume change nahi ho paya."
        }
    }

    private fun sendWhatsApp(contact: String, text: String): String {
        return try {
            // Prefer share intent so user can pick contact
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                setPackage("com.whatsapp")
            }
            startActivity(sendIntent)
            "WhatsApp khol diya. Contact choose karo: $contact"
        } catch (e: Exception) {
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    data = Uri.parse("https://api.whatsapp.com/send?text=${Uri.encode(text)}")
                }
                startActivity(intent)
                "WhatsApp khol diya."
            } catch (e2: Exception) {
                "WhatsApp nahi khula."
            }
        }
    }

    private fun makeCall(contact: String): String {
        return try {
            // Open dialer; full CALL_PHONE requires extra confirmation for safety
            val intent = Intent(Intent.ACTION_DIAL).apply {
                data = Uri.parse("tel:")
            }
            startActivity(intent)
            "Dialer khol diya. $contact ko call kar sakte ho."
        } catch (e: Exception) {
            "Call nahi lag paya."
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

    override fun onDestroy() {
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }
}
