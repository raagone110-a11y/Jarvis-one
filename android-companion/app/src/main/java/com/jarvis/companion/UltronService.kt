package com.jarvis.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream

/**
 * ULTRON Foreground Service – hands-free voice cycle
 *
 * States:
 *   STANDBY          → waiting for "Hey ULTRON" (Vosk offline, AudioRecord active)
 *   ACKNOWLEDGING    → mic released, speaking "Ji, boliye"
 *   LISTENING_CMD    → Android SpeechRecognizer has exclusive mic
 *   PROCESSING       → executing action
 *   SPEAKING         → speaking result
 *   then back to STANDBY (AudioRecord restarted)
 *
 * CRITICAL FIX: AudioRecord MUST be stopped before SpeechRecognizer starts.
 * Only one client can own the microphone. Holding AudioRecord during STT
 * causes silent failures (green privacy dot stays on, but no speech results).
 */
class UltronService : Service() {

    enum class State {
        IDLE, STANDBY, ACKNOWLEDGING, LISTENING_CMD, PROCESSING, SPEAKING, ERROR
    }

    companion object {
        const val CHANNEL_ID = "ultron_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.jarvis.companion.STOP"
        const val ACTION_START_LISTEN = "com.jarvis.companion.START_LISTEN"
        const val ACTION_STOP_LISTEN = "com.jarvis.companion.STOP_LISTEN"
        const val ACTION_STATE = "com.jarvis.companion.STATE_CHANGED"
        const val EXTRA_STATE = "state"
        const val EXTRA_MESSAGE = "message"

        private const val TAG = "UltronService"
        private const val MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        private const val MODEL_DIR_NAME = "vosk-model-small-en-us-0.15"
        private const val SAMPLE_RATE = 16000

        private val WAKE_PHRASES = listOf(
            "hey ultron", "hey ultron.", "hey ultron,",
            "hi ultron", "okay ultron", "ok ultron",
            "ultron", "hey ultra", "hey altrun", "hey oltron",
            "hey alteron", "hey altrón"
        )
    }

    private val state = AtomicReference(State.IDLE)
    private var wakeLock: PowerManager.WakeLock? = null
    private val listening = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val micPaused = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var voskRecognizer: Recognizer? = null
    private var model: Model? = null
    private var listenThread: Thread? = null
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastWakeMs = 0L
    private var commandTimeoutRunnable: Runnable? = null
    private val audioFocusLock = Any()

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ULTRON::BgWakeLock").apply {
            setReferenceCounted(false)
        }
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setSpeechRate(1.05f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        when (utteranceId) {
                            "ack" -> mainHandler.post { startCommandListening() }
                            "result" -> mainHandler.post { returnToStandby() }
                            else -> {}
                        }
                    }
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { returnToStandby() }
                    }
                })
            }
        }
        Log.i(TAG, "UltronService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_LISTEN -> {
                setState(State.IDLE, "Stopped")
                stopListeningInternal()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_LISTEN -> {
                acquireWakeLock()
                // startForeground MUST be called immediately (Android 12+ timeout)
                startForeground(NOTIF_ID, buildNotification("ULTRON", "Starting..."))
                startListeningInternal()
                return START_STICKY
            }
            else -> {
                acquireWakeLock()
                startForeground(NOTIF_ID, buildNotification("ULTRON", "Background ready"))
                return START_STICKY
            }
        }
    }

    private fun setState(newState: State, message: String) {
        state.set(newState)
        updateNotification(stateLabel(newState), message)
        sendBroadcast(Intent(ACTION_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, newState.name)
            putExtra(EXTRA_MESSAGE, message)
        })
        Log.i(TAG, "State → $newState : $message")
    }

    private fun stateLabel(s: State): String = when (s) {
        State.STANDBY -> "ULTRON STANDBY"
        State.ACKNOWLEDGING -> "ULTRON"
        State.LISTENING_CMD -> "ULTRON LISTENING"
        State.PROCESSING -> "ULTRON PROCESSING"
        State.SPEAKING -> "ULTRON SPEAKING"
        State.ERROR -> "ULTRON ERROR"
        else -> "ULTRON"
    }

    private fun startListeningInternal() {
        // If a previous start is stuck (listening=true but not in a live state), force reset
        if (listening.get()) {
            val s = state.get()
            if (s == State.STANDBY || s == State.ACKNOWLEDGING || s == State.LISTENING_CMD
                || s == State.PROCESSING || s == State.SPEAKING) {
                Log.i(TAG, "Already listening in state $s – skip duplicate start")
                updateNotification(stateLabel(s), "Already running")
                return
            }
            Log.w(TAG, "Stuck in state $s with listening=true – forcing restart")
            stopListeningInternal()
        }
        listening.set(true)
        updateNotification("ULTRON", "Loading offline model...")
        Thread({
            try {
                ensureModel()
                if (!listening.get()) return@Thread
                updateNotification("ULTRON", "Starting microphone...")
                startVoskLoop()
                if (!listening.get()) return@Thread
                setState(State.STANDBY, "Say \"Hey ULTRON\"")
            } catch (e: Exception) {
                Log.e(TAG, "Listen start failed", e)
                val msg = (e.message ?: e.javaClass.simpleName).take(60)
                setState(State.ERROR, "Start failed: $msg")
                listening.set(false)
                try {
                    audioRecord?.release()
                } catch (_: Exception) {}
                audioRecord = null
            }
        }, "UltronStart").start()
    }

    private fun stopListeningInternal() {
        listening.set(false)
        running.set(false)
        micPaused.set(false)
        cancelCommandTimeout()
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        releaseAudioRecord()
        try { voskRecognizer?.close() } catch (_: Exception) {}
        voskRecognizer = null
        listenThread = null
    }

    /** Fully stop and release AudioRecord so SpeechRecognizer can take the mic. */
    private fun releaseAudioRecord() {
        synchronized(audioFocusLock) {
            try {
                audioRecord?.let { ar ->
                    try {
                        if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) ar.stop()
                    } catch (_: Exception) {}
                    try { ar.release() } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            audioRecord = null
        }
    }

    /**
     * Pause wake-word capture without destroying the whole service.
     * Must be called BEFORE SpeechRecognizer.startListening().
     */
    private fun pauseWakeMic() {
        micPaused.set(true)
        synchronized(audioFocusLock) {
            try {
                audioRecord?.let { ar ->
                    if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        ar.stop()
                        Log.i(TAG, "AudioRecord stopped for command STT")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "pauseWakeMic stop failed", e)
            }
        }
        // Brief settle so the audio HAL releases the input
        try { Thread.sleep(120) } catch (_: InterruptedException) {}
    }

    /** Resume AudioRecord after command cycle ends. */
    private fun resumeWakeMic() {
        if (!listening.get() || !running.get()) return
        synchronized(audioFocusLock) {
            try {
                val ar = audioRecord
                if (ar != null && ar.state == AudioRecord.STATE_INITIALIZED) {
                    if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        ar.startRecording()
                        Log.i(TAG, "AudioRecord resumed for wake-word")
                    }
                } else {
                    // Recreate if lost
                    recreateAudioRecordLocked()
                }
            } catch (e: Exception) {
                Log.e(TAG, "resumeWakeMic failed", e)
                try { recreateAudioRecordLocked() } catch (e2: Exception) {
                    Log.e(TAG, "recreate AudioRecord failed", e2)
                }
            }
        }
        micPaused.set(false)
        try { voskRecognizer?.reset() } catch (_: Exception) {}
    }

    private fun recreateAudioRecordLocked() {
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = minBuf.coerceAtLeast(SAMPLE_RATE / 2)
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            setState(State.ERROR, "Microphone permission missing")
            return
        }
        val ar = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize * 2
        )
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            throw IllegalStateException("AudioRecord init failed")
        }
        ar.startRecording()
        audioRecord = ar
        Log.i(TAG, "AudioRecord recreated")
    }

    private fun ensureModel() {
        val modelDir = File(filesDir, MODEL_DIR_NAME)
        if (modelDir.exists() && File(modelDir, "am/final.mdl").exists()) {
            updateNotification("ULTRON", "Loading model...")
            model = Model(modelDir.absolutePath)
            return
        }
        updateNotification("ULTRON", "Downloading offline model (one-time)...")
        val zipFile = File(cacheDir, "vosk-model.zip")
        if (zipFile.exists() && zipFile.length() < 1000) zipFile.delete()
        try {
            downloadFile(MODEL_URL, zipFile)
        } catch (e: Exception) {
            zipFile.delete()
            throw IllegalStateException("Model download failed: ${e.message}")
        }
        updateNotification("ULTRON", "Extracting model...")
        try {
            unzip(zipFile, filesDir)
        } catch (e: Exception) {
            zipFile.delete()
            throw IllegalStateException("Model unzip failed: ${e.message}")
        }
        zipFile.delete()
        if (!modelDir.exists()) {
            val candidates = filesDir.listFiles()?.filter { it.isDirectory && it.name.contains("vosk") }
            if (!candidates.isNullOrEmpty()) {
                val extracted = candidates.first()
                if (extracted.absolutePath != modelDir.absolutePath) extracted.renameTo(modelDir)
            }
        }
        if (!File(modelDir, "am/final.mdl").exists()) {
            throw IllegalStateException("Model extract failed – am/final.mdl missing")
        }
        updateNotification("ULTRON", "Loading model...")
        model = Model(modelDir.absolutePath)
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 20000
        conn.readTimeout = 120000
        conn.connect()
        val code = conn.responseCode
        if (code !in 200..299) {
            throw IllegalStateException("Download HTTP $code")
        }
        val total = conn.contentLengthLong
        var readTotal = 0L
        var lastPct = -1
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    output.write(buf, 0, n)
                    readTotal += n
                    if (total > 0) {
                        val pct = ((readTotal * 100) / total).toInt()
                        if (pct != lastPct && pct % 10 == 0) {
                            lastPct = pct
                            updateNotification("ULTRON", "Downloading model $pct%")
                        }
                    }
                }
            }
        }
        if (dest.length() < 1000) {
            dest.delete()
            throw IllegalStateException("Download too small (${dest.length()} bytes)")
        }
    }

    private fun unzip(zipFile: File, targetDir: File) {
        ZipInputStream(zipFile.inputStream()).use { zis ->
            var entry = zis.nextEntry
            val buffer = ByteArray(8192)
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                if (entry.isDirectory) outFile.mkdirs()
                else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        var len: Int
                        while (zis.read(buffer).also { len = it } > 0) fos.write(buffer, 0, len)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun startVoskLoop() {
        val m = model ?: throw IllegalStateException("No model")
        voskRecognizer = Recognizer(m, SAMPLE_RATE.toFloat())
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = minBuf.coerceAtLeast(SAMPLE_RATE / 2)

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            setState(State.ERROR, "Microphone permission missing")
            listening.set(false)
            return
        }

        synchronized(audioFocusLock) {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize * 2
            )
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord init failed")
            }
            audioRecord?.startRecording()
        }
        running.set(true)
        micPaused.set(false)

        val buffer = ShortArray(bufferSize)
        listenThread = Thread {
            while (running.get() && listening.get()) {
                // Skip capture while mic is paused for SpeechRecognizer / TTS
                if (micPaused.get() || state.get() != State.STANDBY) {
                    try { Thread.sleep(80) } catch (_: InterruptedException) {}
                    continue
                }
                val read = synchronized(audioFocusLock) {
                    val ar = audioRecord
                    if (ar == null || ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        -2
                    } else {
                        ar.read(buffer, 0, buffer.size)
                    }
                }
                if (read > 0) {
                    val bytes = shortArrayToByteArray(buffer, read)
                    try {
                        if (voskRecognizer?.acceptWaveForm(bytes, bytes.size) == true) {
                            handleWakeResult(voskRecognizer?.result)
                        } else {
                            handleWakeResult(voskRecognizer?.partialResult)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Vosk acceptWaveForm error", e)
                    }
                } else if (read == -2) {
                    try { Thread.sleep(80) } catch (_: InterruptedException) {}
                } else if (read < 0) {
                    Log.w(TAG, "AudioRecord read error: $read – attempting recover")
                    try { Thread.sleep(200) } catch (_: InterruptedException) {}
                    if (listening.get() && running.get() && !micPaused.get()) {
                        synchronized(audioFocusLock) {
                            try { recreateAudioRecordLocked() } catch (e: Exception) {
                                Log.e(TAG, "recover failed", e)
                            }
                        }
                    }
                }
            }
            synchronized(audioFocusLock) {
                try { audioRecord?.stop() } catch (_: Exception) {}
            }
        }.also {
            it.name = "UltronVoskLoop"
            it.isDaemon = true
            it.start()
        }
    }

    private fun shortArrayToByteArray(shorts: ShortArray, count: Int): ByteArray {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = shorts[i].toInt()
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = (s shr 8 and 0xFF).toByte()
        }
        return bytes
    }

    private fun handleWakeResult(jsonStr: String?) {
        if (jsonStr.isNullOrBlank() || state.get() != State.STANDBY) return
        try {
            val obj = JSONObject(jsonStr)
            val text = (obj.optString("text").ifBlank { obj.optString("partial") }).lowercase().trim()
            if (text.isEmpty()) return

            val matched = WAKE_PHRASES.any { text.contains(it) }
            if (matched) {
                val now = System.currentTimeMillis()
                if (now - lastWakeMs < 2500) return
                lastWakeMs = now
                onWakeWordDetected()
            }
        } catch (_: Exception) {}
    }

    private fun onWakeWordDetected() {
        // 1) Leave STANDBY so the Vosk loop stops reading
        setState(State.ACKNOWLEDGING, "Ji, boliye...")
        // 2) Release mic BEFORE TTS/SpeechRecognizer
        pauseWakeMic()
        try { voskRecognizer?.reset() } catch (_: Exception) {}
        mainHandler.post {
            val ok = tts?.speak("Ji, boliye", TextToSpeech.QUEUE_FLUSH, null, "ack")
            if (ok == null || ok == TextToSpeech.ERROR) {
                // TTS not ready – go straight to command listen
                startCommandListening()
            }
        }
    }

    private fun startCommandListening() {
        if (state.get() != State.ACKNOWLEDGING && state.get() != State.LISTENING_CMD) return
        // Ensure mic is free
        if (!micPaused.get()) pauseWakeMic()
        setState(State.LISTENING_CMD, "Command sun raha hoon...")

        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        Log.i(TAG, "Command STT ready")
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onError(error: Int) {
                        Log.w(TAG, "Command STT error: $error")
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                                "Kuch sunai nahi diya. Dobara Hey ULTRON bolo."
                            SpeechRecognizer.ERROR_AUDIO,
                            SpeechRecognizer.ERROR_CLIENT ->
                                "Mic busy tha. Dobara Hey ULTRON bolo."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                                "Microphone permission nahi mili."
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                                "Network issue. Dobara try karo."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                                "Recognizer busy. Thoda wait karke bolo."
                            else -> "Sun nahi paya (err $error). Dobara try karo."
                        }
                        speakAndReturn(msg)
                    }

                    override fun onResults(results: Bundle?) {
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim()
                        if (spoken.isNullOrEmpty()) {
                            speakAndReturn("Kuch samajh nahi aaya.")
                        } else {
                            processCommand(spoken)
                        }
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                }
                speechRecognizer?.startListening(intent)

                cancelCommandTimeout()
                commandTimeoutRunnable = Runnable {
                    if (state.get() == State.LISTENING_CMD) {
                        try { speechRecognizer?.cancel() } catch (_: Exception) {}
                        speakAndReturn("Time out. Dobara Hey ULTRON bolo.")
                    }
                }
                mainHandler.postDelayed(commandTimeoutRunnable!!, 10000)

            } catch (e: Exception) {
                Log.e(TAG, "Command listening failed", e)
                speakAndReturn("Listening start nahi ho paya.")
            }
        }
    }

    private fun cancelCommandTimeout() {
        commandTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        commandTimeoutRunnable = null
    }

    private fun processCommand(command: String) {
        cancelCommandTimeout()
        setState(State.PROCESSING, command.take(40))
        Log.i(TAG, "Command: $command")

        val low = command.lowercase()

        when {
            listOf("flashlight on", "torch on", "flash on", "light on",
                "flashlight on karo", "torch on karo", "फ्लैशलाइट ऑन", "टॉर्च ऑन").any { low.contains(it) } -> {
                speakAndReturn(setFlashlight(true))
            }
            listOf("flashlight off", "torch off", "flash off", "light off",
                "flashlight off karo", "torch off karo", "flashlight band", "torch band",
                "फ्लैशलाइट ऑफ", "टॉर्च ऑफ").any { low.contains(it) } -> {
                speakAndReturn(setFlashlight(false))
            }
            listOf("battery", "battery status", "battery level", "battery kitni",
                "battery check", "phone battery", "बैटरी").any { low.contains(it) } -> {
                speakAndReturn(batteryText())
            }
            listOf("vibrate", "phone vibrate", "vibrate phone").any { low.contains(it) } -> {
                vibratePhone()
                speakAndReturn("Phone vibrate kar diya.")
            }
            listOf("volume up", "volume badhao", "awaz badhao", "sound badhao").any { low.contains(it) } -> {
                speakAndReturn(changeVolume(true, 2))
            }
            listOf("volume down", "volume kam", "awaz kam", "sound kam").any { low.contains(it) } -> {
                speakAndReturn(changeVolume(false, 2))
            }
            listOf("open whatsapp", "whatsapp kholo", "whatsapp open").any { low.contains(it) } -> {
                speakAndReturn(openPackage("com.whatsapp", "WhatsApp"))
            }
            listOf("open youtube", "youtube kholo", "youtube open").any { low.contains(it) } -> {
                speakAndReturn(openPackage("com.google.android.youtube", "YouTube"))
            }
            listOf("open instagram", "instagram kholo", "instagram open").any { low.contains(it) } -> {
                speakAndReturn(openPackage("com.instagram.android", "Instagram"))
            }
            listOf("time", "current time", "kitne baje", "time kya hai", "samay").any { low.contains(it) } -> {
                val t = java.text.SimpleDateFormat("h:mm a", Locale("hi", "IN")).format(java.util.Date())
                speakAndReturn("Abhi $t hai.")
            }
            listOf("date", "aaj ki date", "today date", "tarikh").any { low.contains(it) } -> {
                val d = java.text.SimpleDateFormat("d MMMM yyyy", Locale("hi", "IN")).format(java.util.Date())
                speakAndReturn("Aaj $d hai.")
            }
            listOf("stop listening", "band karo", "ultron stop", "stop ultron").any { low.contains(it) } -> {
                speakAndReturn("Theek hai, band kar raha hoon.")
                mainHandler.postDelayed({
                    stopListeningInternal()
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }, 1500)
            }
            else -> {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra("voice_command", command)
                }
                startActivity(i)
                setState(State.PROCESSING, "Complex command → app")
                mainHandler.postDelayed({ returnToStandby() }, 4000)
            }
        }
    }

    private fun speakAndReturn(text: String) {
        setState(State.SPEAKING, text.take(40))
        mainHandler.post {
            val ok = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "result")
            if (ok == null || ok == TextToSpeech.ERROR) {
                returnToStandby()
            }
        }
    }

    private fun returnToStandby() {
        cancelCommandTimeout()
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
        // Give SpeechRecognizer time to fully release the mic HAL
        mainHandler.postDelayed({
            if (!listening.get()) return@postDelayed
            resumeWakeMic()
            setState(State.STANDBY, "Say \"Hey ULTRON\"")
        }, 250)
    }

    // ---------- Device actions ----------

    private fun setFlashlight(on: Boolean): String {
        return try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull { camId ->
                cm.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Flashlight nahi mili."
            cm.setTorchMode(id, on)
            if (on) "Flashlight on kar di." else "Flashlight off kar di."
        } catch (e: Exception) {
            "Flashlight change nahi ho paya."
        }
    }

    private fun batteryText(): String {
        val i = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        return if (pct >= 0) "Battery $pct percent hai." else "Battery status nahi mil paya."
    }

    private fun vibratePhone() {
        try {
            val v = getSystemService(VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(300)
            }
        } catch (_: Exception) {}
    }

    private fun changeVolume(up: Boolean, steps: Int): String {
        return try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            repeat(steps) {
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
            }
            if (up) "Volume badha diya." else "Volume kam kar diya."
        } catch (e: Exception) {
            "Volume change nahi ho paya."
        }
    }

    private fun openPackage(pkg: String, name: String): String {
        return try {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                "$name khol diya."
            } else {
                "$name install nahi hai."
            }
        } catch (e: Exception) {
            "$name nahi khul paya."
        }
    }

    // ---------- Notification / lifecycle ----------

    private fun updateNotification(title: String, text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, buildNotification(title, text))
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld != true) wakeLock?.acquire(60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "ULTRON Service", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ULTRON background wake-word"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openPending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this, 1,
            Intent(this, UltronService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        stopListeningInternal()
        releaseWakeLock()
        try { model?.close() } catch (_: Exception) {}
        model = null
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
