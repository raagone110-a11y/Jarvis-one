package com.jarvis.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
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
import java.util.zip.ZipInputStream

/**
 * Foreground service with on-device Vosk wake-word detection for "Hey JARVIS".
 *
 * Flow (user-initiated only):
 * 1. User taps "Start BG Listen" in the app.
 * 2. Service starts as microphone FGS with persistent notification.
 * 3. On first run, downloads a small Vosk English model (offline after download).
 * 4. Continuously listens with AudioRecord + Vosk Recognizer (no cloud audio).
 * 5. When "hey jarvis" variants are detected → status update + TTS ack,
 *    then captures following speech as command and sends to MainActivity/Gemini.
 *
 * Battery: 16 kHz mono, short buffers, clean stop on user action.
 * Android 14/15: mic FGS started only by explicit user action + visible notification.
 */
class JarvisService : Service() {

    companion object {
        const val CHANNEL_ID = "jarvis_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.jarvis.companion.STOP"
        const val ACTION_START_LISTEN = "com.jarvis.companion.START_LISTEN"
        const val ACTION_STOP_LISTEN = "com.jarvis.companion.STOP_LISTEN"
        private const val TAG = "JarvisService"

        // Small English model (~40 MB). Sufficient for "Hey JARVIS" phrase spotting.
        private const val MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        private const val MODEL_DIR_NAME = "vosk-model-small-en-us-0.15"

        private val WAKE_PHRASES = listOf(
            "hey jarvis", "hey jarvis.", "hey jarvis,",
            "hi jarvis", "okay jarvis", "ok jarvis",
            "jarvis", "hey jarviss"
        )
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private val listening = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var recognizer: Recognizer? = null
    private var model: Model? = null
    private var listenThread: Thread? = null
    private var tts: TextToSpeech? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastWakeMs = 0L

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JARVIS::BgWakeLock").apply {
            setReferenceCounted(false)
        }
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setSpeechRate(1.0f)
            }
        }
        Log.i(TAG, "JarvisService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_LISTEN -> {
                Log.i(TAG, "Stop / StopListen received")
                stopListeningInternal()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_LISTEN -> {
                acquireWakeLock()
                val notification = buildNotification(
                    "JARVIS Listening",
                    "On-device wake-word active • Say \"Hey JARVIS\""
                )
                startForeground(NOTIF_ID, notification)
                startListeningInternal()
                return START_STICKY
            }
            else -> {
                acquireWakeLock()
                val notification = buildNotification(
                    "JARVIS active",
                    "Background ready • Open app or Start BG Listen"
                )
                startForeground(NOTIF_ID, notification)
                return START_STICKY
            }
        }
    }

    private fun startListeningInternal() {
        if (listening.getAndSet(true)) return
        Thread {
            try {
                ensureModel()
                startVoskLoop()
            } catch (e: Exception) {
                Log.e(TAG, "Listen start failed", e)
                updateNotification("JARVIS Error", "Model/listen failed: ${e.message?.take(40)}")
                listening.set(false)
            }
        }.start()
    }

    private fun stopListeningInternal() {
        listening.set(false)
        running.set(false)
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        try {
            recognizer?.close()
        } catch (_: Exception) {}
        recognizer = null
        listenThread = null
        Log.i(TAG, "Listening stopped")
    }

    private fun ensureModel() {
        val modelDir = File(filesDir, MODEL_DIR_NAME)
        if (modelDir.exists() && File(modelDir, "am/final.mdl").exists()) {
            Log.i(TAG, "Model already present")
            model = Model(modelDir.absolutePath)
            return
        }
        updateNotification("JARVIS", "Downloading offline model (one-time)...")
        val zipFile = File(cacheDir, "vosk-model.zip")
        downloadFile(MODEL_URL, zipFile)
        unzip(zipFile, filesDir)
        zipFile.delete()
        if (!modelDir.exists()) {
            val candidates = filesDir.listFiles()?.filter { it.isDirectory && it.name.contains("vosk") }
            if (!candidates.isNullOrEmpty()) {
                val extracted = candidates.first()
                if (extracted.absolutePath != modelDir.absolutePath) {
                    extracted.renameTo(modelDir)
                }
            }
        }
        if (!File(modelDir, "am/final.mdl").exists()) {
            throw IllegalStateException("Model extract failed")
        }
        model = Model(modelDir.absolutePath)
        updateNotification("JARVIS Listening", "Model ready • Say \"Hey JARVIS\"")
        Log.i(TAG, "Model ready")
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val url = URL(urlStr)
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 120000
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    output.write(buf, 0, n)
                }
            }
        }
    }

    private fun unzip(zipFile: File, targetDir: File) {
        ZipInputStream(zipFile.inputStream()).use { zis ->
            var entry = zis.nextEntry
            val buffer = ByteArray(8192)
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        var len: Int
                        while (zis.read(buffer).also { len = it } > 0) {
                            fos.write(buffer, 0, len)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun startVoskLoop() {
        val sampleRate = 16000
        val m = model ?: throw IllegalStateException("No model")
        recognizer = Recognizer(m, sampleRate.toFloat())
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = minBuf.coerceAtLeast(sampleRate / 2)

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            updateNotification("JARVIS Error", "Microphone permission missing")
            listening.set(false)
            return
        }

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize * 2
        )
        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            throw IllegalStateException("AudioRecord init failed")
        }

        audioRecord?.startRecording()
        running.set(true)
        updateNotification("JARVIS Listening", "Say \"Hey JARVIS\"")

        val buffer = ShortArray(bufferSize)
        listenThread = Thread {
            Log.i(TAG, "Vosk loop started")
            while (running.get() && listening.get()) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                if (read > 0) {
                    val bytes = shortArrayToByteArray(buffer, read)
                    if (recognizer?.acceptWaveForm(bytes, bytes.size) == true) {
                        val result = recognizer?.result
                        handleResult(result, final = true)
                    } else {
                        val partial = recognizer?.partialResult
                        handleResult(partial, final = false)
                    }
                } else if (read < 0) {
                    Log.w(TAG, "AudioRecord read error: $read")
                    break
                }
            }
            try {
                audioRecord?.stop()
            } catch (_: Exception) {}
            Log.i(TAG, "Vosk loop ended")
        }.also { it.start() }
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

    private fun handleResult(jsonStr: String?, final: Boolean) {
        if (jsonStr.isNullOrBlank()) return
        try {
            val obj = JSONObject(jsonStr)
            val text = (obj.optString("text").ifBlank { obj.optString("partial") }).lowercase().trim()
            if (text.isEmpty()) return

            val matched = WAKE_PHRASES.any { text.contains(it) }
            if (matched) {
                val now = System.currentTimeMillis()
                if (now - lastWakeMs < 2500) return
                lastWakeMs = now
                Log.i(TAG, "Wake word detected: $text")
                onWakeWordDetected(text)
            } else if (final && text.length > 3 && listening.get()) {
                if (System.currentTimeMillis() - lastWakeMs < 12000) {
                    Log.i(TAG, "Command candidate: $text")
                    processCommand(text)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Result parse: ${e.message}")
        }
    }

    private fun onWakeWordDetected(raw: String) {
        updateNotification("JARVIS", "Wake word heard — listening for command...")
        mainHandler.post {
            tts?.speak("Ji, boliye", TextToSpeech.QUEUE_FLUSH, null, "wake")
        }
        try {
            recognizer?.reset()
        } catch (_: Exception) {}
    }

    private fun processCommand(command: String) {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("voice_command", command)
        }
        startActivity(i)
        updateNotification("JARVIS Listening", "Processing: ${command.take(30)}...")
        mainHandler.postDelayed({
            if (listening.get()) {
                updateNotification("JARVIS Listening", "Say \"Hey JARVIS\"")
            }
        }, 8000)
    }

    private fun updateNotification(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(title, text))
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(30 * 60 * 1000L)
                Log.i(TAG, "WakeLock acquired")
            }
        } catch (e: Exception) {
            Log.e(TAG, "WakeLock acquire failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.i(TAG, "WakeLock released")
            }
        } catch (e: Exception) {
            Log.e(TAG, "WakeLock release failed", e)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "JARVIS Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps JARVIS running in background with on-device wake-word"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, JarvisService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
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
        Log.i(TAG, "JarvisService destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
