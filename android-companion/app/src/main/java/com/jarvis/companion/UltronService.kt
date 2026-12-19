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
 * Foreground service with on-device Vosk wake-word for "Hey ULTRON".
 * User must start it from the app (Start BG Listen).
 */
class UltronService : Service() {

    companion object {
        const val CHANNEL_ID = "ultron_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.jarvis.companion.STOP"
        const val ACTION_START_LISTEN = "com.jarvis.companion.START_LISTEN"
        const val ACTION_STOP_LISTEN = "com.jarvis.companion.STOP_LISTEN"
        private const val TAG = "UltronService"

        private const val MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        private const val MODEL_DIR_NAME = "vosk-model-small-en-us-0.15"

        private val WAKE_PHRASES = listOf(
            "hey ultron", "hey ultron.", "hey ultron,",
            "hi ultron", "okay ultron", "ok ultron",
            "ultron", "hey ultra", "hey altrun"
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
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ULTRON::BgWakeLock").apply {
            setReferenceCounted(false)
        }
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setSpeechRate(1.0f)
            }
        }
        Log.i(TAG, "UltronService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_LISTEN -> {
                stopListeningInternal()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_LISTEN -> {
                acquireWakeLock()
                startForeground(NOTIF_ID, buildNotification(
                    "ULTRON Listening",
                    "Say \"Hey ULTRON\""
                ))
                startListeningInternal()
                return START_STICKY
            }
            else -> {
                acquireWakeLock()
                startForeground(NOTIF_ID, buildNotification(
                    "ULTRON active",
                    "Background ready"
                ))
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
                updateNotification("ULTRON Error", "Model/listen failed: ${e.message?.take(40)}")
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
        try { recognizer?.close() } catch (_: Exception) {}
        recognizer = null
        listenThread = null
    }

    private fun ensureModel() {
        val modelDir = File(filesDir, MODEL_DIR_NAME)
        if (modelDir.exists() && File(modelDir, "am/final.mdl").exists()) {
            model = Model(modelDir.absolutePath)
            return
        }
        updateNotification("ULTRON", "Downloading offline model (one-time)...")
        val zipFile = File(cacheDir, "vosk-model.zip")
        downloadFile(MODEL_URL, zipFile)
        unzip(zipFile, filesDir)
        zipFile.delete()
        if (!modelDir.exists()) {
            val candidates = filesDir.listFiles()?.filter { it.isDirectory && it.name.contains("vosk") }
            if (!candidates.isNullOrEmpty()) {
                val extracted = candidates.first()
                if (extracted.absolutePath != modelDir.absolutePath) extracted.renameTo(modelDir)
            }
        }
        if (!File(modelDir, "am/final.mdl").exists()) {
            throw IllegalStateException("Model extract failed")
        }
        model = Model(modelDir.absolutePath)
        updateNotification("ULTRON Listening", "Model ready • Say \"Hey ULTRON\"")
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 120000
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } != -1) output.write(buf, 0, n)
            }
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
        val sampleRate = 16000
        val m = model ?: throw IllegalStateException("No model")
        recognizer = Recognizer(m, sampleRate.toFloat())
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = minBuf.coerceAtLeast(sampleRate / 2)

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            updateNotification("ULTRON Error", "Microphone permission missing")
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
        updateNotification("ULTRON Listening", "Say \"Hey ULTRON\"")

        val buffer = ShortArray(bufferSize)
        listenThread = Thread {
            while (running.get() && listening.get()) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                if (read > 0) {
                    val bytes = shortArrayToByteArray(buffer, read)
                    if (recognizer?.acceptWaveForm(bytes, bytes.size) == true) {
                        handleResult(recognizer?.result, final = true)
                    } else {
                        handleResult(recognizer?.partialResult, final = false)
                    }
                } else if (read < 0) break
            }
            try { audioRecord?.stop() } catch (_: Exception) {}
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
                onWakeWordDetected()
            } else if (final && text.length > 3 && listening.get()) {
                if (System.currentTimeMillis() - lastWakeMs < 12000) {
                    processCommand(text)
                }
            }
        } catch (_: Exception) {}
    }

    private fun onWakeWordDetected() {
        updateNotification("ULTRON", "Sun raha hoon...")
        mainHandler.post {
            tts?.speak("Ji, boliye", TextToSpeech.QUEUE_FLUSH, null, "wake")
        }
        try { recognizer?.reset() } catch (_: Exception) {}
    }

    private fun processCommand(command: String) {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("voice_command", command)
        }
        startActivity(i)
        updateNotification("ULTRON Listening", "Processing: ${command.take(30)}...")
        mainHandler.postDelayed({
            if (listening.get()) updateNotification("ULTRON Listening", "Say \"Hey ULTRON\"")
        }, 8000)
    }

    private fun updateNotification(title: String, text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(title, text))
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld != true) wakeLock?.acquire(30 * 60 * 1000L)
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
