package com.aidj.plugin.neurallyrics

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections

class NeuralLyricsService : Service() {
    companion object {
        private const val MSG_PING = 1
        private const val MSG_ALIGN_LYRICS = 10
        private const val MSG_PROGRESS = 11
        private const val MSG_RESULT = 12
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workMutex = Mutex()
    private val activeJobs = Collections.synchronizedSet(HashSet<Job>())

    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val replyTo = msg.replyTo ?: return
            when (msg.what) {
                MSG_PING -> {
                    val hasCava = runCatching { assets.open("models/cavaalign.onnx").close(); true }.getOrDefault(false)
                    val hasCam = runCatching { assets.open("models/campplus.onnx").close(); true }.getOrDefault(false)
                    sendReply(replyTo, MSG_RESULT, Bundle().apply {
                        putBoolean("ok", hasCava)
                        putString("info", "CavaAlign CTC + ${if (hasCam) "CAM++ Duet" else "Mono"} ready (API v1)")
                        if (!hasCava) putString("error", "cavaalign.onnx missing in APK assets")
                    })
                }
                MSG_ALIGN_LYRICS -> {
                    val data = Bundle(msg.data)
                    val job = scope.launch {
                        try {
                            workMutex.withLock {
                                coroutineContext.ensureActive()
                                val uriStr = data.getString("audioUri").orEmpty()
                                val lyricsJson = data.getString("lyricsJson").orEmpty()
                                val durMs = data.getLong("durationMs", 0L)
                                val artist = data.getString("artist").orEmpty()
                                val isIsolatedVocal = data.getBoolean("isIsolatedVocal", false)
                                if (uriStr.isBlank() || lyricsJson.isBlank()) error("Missing audioUri or lyricsJson")

                                var lastSent = -1f
                                val alignedJson = NeuralLyricsEngine.align(
                                    ctx = applicationContext,
                                    audioUri = Uri.parse(uriStr),
                                    lyricsJsonRaw = lyricsJson,
                                    durationMs = durMs,
                                    artistTag = artist,
                                    isIsolatedVocal = isIsolatedVocal,
                                    checkCancel = { coroutineContext.ensureActive() }
                                ) { p ->
                                    if (p - lastSent >= 0.04f || p >= 0.98f) {
                                        lastSent = p
                                        sendReply(replyTo, MSG_PROGRESS, Bundle().apply { putFloat("progress", p) })
                                    }
                                }
                                sendReply(replyTo, MSG_RESULT, Bundle().apply {
                                    putBoolean("ok", true)
                                    putString("alignedJson", alignedJson)
                                })
                            }
                        } catch (_: CancellationException) {
                            // Client unbound or service stopped
                        } catch (e: Throwable) {
                            sendReply(replyTo, MSG_RESULT, Bundle().apply {
                                putBoolean("ok", false)
                                putString("error", e.message ?: e.javaClass.simpleName)
                            })
                        }
                    }
                    activeJobs.add(job)
                    job.invokeOnCompletion { activeJobs.remove(job) }
                }
            }
        }
    })

    private fun cancelActiveJobs() {
        val snap = synchronized(activeJobs) { activeJobs.toList() }
        snap.forEach { it.cancel() }
    }

    private fun sendReply(target: Messenger, what: Int, bundle: Bundle) {
        runCatching {
            val m = Message.obtain(null, what).apply { data = bundle }
            target.send(m)
        }
    }

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onUnbind(intent: Intent?): Boolean {
        cancelActiveJobs()
        return false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) NeuralLyricsEngine.releaseModels()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        NeuralLyricsEngine.releaseModels()
    }

    override fun onDestroy() {
        cancelActiveJobs()
        scope.cancel()
        NeuralLyricsEngine.releaseModels()
        super.onDestroy()
    }
}
