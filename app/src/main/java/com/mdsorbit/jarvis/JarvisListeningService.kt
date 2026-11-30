package com.mdsorbit.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class JarvisListeningService : Service(), RecognitionListener {

    companion object {
        const val ACTION_START = "com.mdsorbit.jarvis.START_LISTENING"
        const val ACTION_STOP = "com.mdsorbit.jarvis.STOP_LISTENING"
        private const val CHANNEL_ID = "jarvis_mic_channel"
        private const val NOTIFICATION_ID = 701
    }

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        tts = TextToSpeech(this) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.setLanguage(Locale("hi", "IN"))
                tts?.setOnUtteranceProgressListener(
                    object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) {
                            handler.post { if (listening) listenAgain(500) }
                        }
                        override fun onError(id: String?) {
                            handler.post { if (listening) listenAgain(900) }
                        }
                    }
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopListeningService()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            startRecognition()
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "JARVIS microphone",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when JARVIS voice listening is active"
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, JarvisListeningService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            702,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val openPendingIntent = openIntent?.let {
            PendingIntent.getActivity(
                this, 703, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("JARVIS is listening")
            .setContentText("Voice assistant active • Stop karne ke liye button dabayein")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopPendingIntent)

        if (openPendingIntent != null) builder.setContentIntent(openPendingIntent)
        return builder.build()
    }

    private fun startRecognition() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            speak("Android speech recognition service available nahi hai.")
            return
        }

        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
        }

        listening = true
        listenAgain(300)
    }

    private fun listenAgain(delay: Long) {
        if (!listening) return

        handler.postDelayed({
            if (!listening) return@postDelayed
            try {
                val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                }
                recognizer?.startListening(speechIntent)
            } catch (_: Exception) {
                handler.postDelayed({ if (listening) listenAgain(1500) }, 1500)
            }
        }, delay)
    }

    override fun onResults(results: Bundle?) {
        val phrase = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()

        if (!phrase.isNullOrBlank()) {
            askPythonBackend(phrase)
        } else if (listening) {
            listenAgain(500)
        }
    }

    private fun askPythonBackend(question: String) {
        scope.launch {
            try {
                val answer = withContext(Dispatchers.IO) {
                    val connection = URL("http://127.0.0.1:5000/chat")
                        .openConnection() as HttpURLConnection
                    try {
                        connection.requestMethod = "POST"
                        connection.connectTimeout = 15000
                        connection.readTimeout = 60000
                        connection.doOutput = true
                        connection.setRequestProperty(
                            "Content-Type",
                            "application/json; charset=utf-8"
                        )
                        val payload = JSONObject().put("message", question).toString()
                        connection.outputStream.use {
                            it.write(payload.toByteArray(Charsets.UTF_8))
                        }
                        val code = connection.responseCode
                        val stream = if (code in 200..299) {
                            connection.inputStream
                        } else {
                            connection.errorStream
                        }
                        val body = stream.bufferedReader().use { it.readText() }
                        if (code !in 200..299) throw Exception("HTTP $code")
                        JSONObject(body).optString("reply")
                            .takeIf { it.isNotBlank() }
                            ?: throw Exception("Empty reply")
                    } finally {
                        connection.disconnect()
                    }
                }
                speak(answer)
            } catch (_: Exception) {
                speak("Python JARVIS server se connection nahi ho raha.")
            }
        }
    }

    private fun speak(message: String) {
        if (ttsReady) {
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "jarvis_service_reply")
        } else {
            listenAgain(1200)
        }
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onError(error: Int) {
        if (listening) listenAgain(if (error == SpeechRecognizer.ERROR_TOO_MANY_REQUESTS) 2500 else 900)
    }
    override fun onPartialResults(results: Bundle?) {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    private fun stopListeningService() {
        listening = false
        handler.removeCallbacksAndMessages(null)
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
        tts?.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        listening = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
