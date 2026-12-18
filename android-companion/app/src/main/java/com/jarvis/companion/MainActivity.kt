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
        "Allowed actions: open_app, flashlight, volume, whatsapp_message, call, alarm, timer. " +
        "For normal conversation reply in plain text, never JSON."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0D1117")
        window.navigationBarColor = Color.parseColor("#0D1117")

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setSpeechRate(1.0f)
                tts?.setPitch(0.95f)
            }
        }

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
            intent.removeExtra("voice_command")
            if (::statusText.isInitialized) {
                statusText.text = "Command from wake-word..."
                statusText.setTextColor(Color.parseColor("#58A6FF"))
            }
            sendMessage(cmd)
        }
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
            text = "Gemini API Key daalo"
            setTextColor(Color.parseColor("#8B949E"))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(24))
        }
        val keyInput = EditText(this).apply {
            hint = "AIza..."
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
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
                } else keyInput.error = "Valid key daalo"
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
            text = "Namaste! Main JARVIS hoon.\n"
        }
        scroll.addView(chatText)
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        input = EditText(this).apply {
            hint = "Type or speak..."
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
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
        val bgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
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
        startBackgroundService(false)
        requestNeededPermissions()
    }

    private fun startBackgroundService(listen: Boolean) {
        try {
            val svc = Intent(this, JarvisService::class.java).apply {
                if (listen) action = JarvisService.ACTION_START_LISTEN
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
            serviceRunning = true
            if (listen) {
                statusText.text = "BG Listen ON (Vosk wake-word)"
                statusText.setTextColor(Color.parseColor("#58A6FF"))
                Toast.makeText(this, "Say Hey JARVIS after model downloads (first time)", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Service: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopBackgroundService() {
        try {
            startService(Intent(this, JarvisService::class.java).apply { action = JarvisService.ACTION_STOP })
            serviceRunning = false
            statusText.text = "JARVIS ready"
            statusText.setTextColor(Color.parseColor("#3FB950"))
        } catch (_: Exception) {}
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 100)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if ((requestCode == 100 || requestCode == 101) && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (requestCode == 101) startListening()
        } else if (requestCode == 100 || requestCode == 101) {
            statusText.text = "Microphone permission denied"
            statusText.setTextColor(Color.parseColor("#F85149"))
        }
    }

    private fun appendChat(who: String, msg: String) {
        chatText.append("$who: $msg\n\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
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
        if (isListening) stopListening() else startListening()
    }

    private fun stopListening() {
        try { recognizer?.stopListening() } catch (_: Exception) {}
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
            return
        }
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
            override fun onEndOfSpeech() { runOnUiThread { statusText.text = "Processing..." } }
            override fun onError(error: Int) {
                isListening = false
                runOnUiThread {
                    statusText.text = "Ready"
                    statusText.setTextColor(Color.parseColor("#3FB950"))
                    micBtn.text = "🎤"
                    micBtn.background = roundedBg("#1F6FEB", 20f)
                }
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                runOnUiThread {
                    micBtn.text = "🎤"
                    micBtn.background = roundedBg("#1F6FEB", 20f)
                    if (spoken.isNotEmpty()) {
                        input.setText(spoken)
                        sendMessage(spoken)
                    }
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try { recognizer?.startListening(intent) } catch (e: Exception) {
            statusText.text = "Listen failed"
        }
    }

    private fun callGemini(userText: String): String {
        val key = getSharedPreferences("jarvis", Context.MODE_PRIVATE).getString("api_key", "") ?: ""
        if (key.isEmpty()) throw Exception("API key missing")
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
        val contents = JSONArray()
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
        contents.put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", "Samajh gaya."))))
        val start = maxOf(0, history.length() - 20)
        for (i in start until history.length()) contents.put(history.getJSONObject(i))
        contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))))
        val body = JSONObject().put("contents", contents).put("generationConfig", JSONObject().put("temperature", 0.7).put("maxOutputTokens", 1024))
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
        if (code !in 200..299) throw Exception("API $code")
        val text = JSONObject(response).getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text").trim()
        history.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))))
        history.put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", text))))
        while (history.length() > 20) { history.remove(0); history.remove(0) }
        return text
    }

    private fun handleReply(reply: String) {
        appendChat("JARVIS", reply)
        speak(reply)
    }

    override fun onDestroy() {
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }
}
