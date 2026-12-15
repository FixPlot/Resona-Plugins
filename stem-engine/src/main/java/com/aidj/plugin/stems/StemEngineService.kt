package com.aidj.plugin.stems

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

class StemEngineService : Service() {
    companion object {
        private const val MSG_PING = 1
        private const val MSG_PROGRESS = 11
        private const val MSG_RESULT = 12
        private const val MSG_SEPARATE_STEMS = 20
        private const val MSG_CLEAR_CACHE = 21
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val workMutex = Mutex()
    private val activeJobs = Collections.synchronizedSet(HashSet<Job>())

    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val replyTo = msg.replyTo ?: return
            when (msg.what) {
                MSG_PING -> {
                    val specs = StemSeparationEngine.loadManifest(applicationContext)
                    val ok = specs.isNotEmpty()
                    sendReply(replyTo, MSG_RESULT, Bundle().apply {
                        putBoolean("ok", ok)
                        putString("info", if (ok) "MDX-Net (${specs.keys.joinToString("+")}) ready (API v1)" else "Models missing")
                        putString("modelsJson", StemSeparationEngine.modelsJson(applicationContext))
                    })
                }
                MSG_CLEAR_CACHE -> {
                    scope.launch(Dispatchers.IO) {
                        val n = StemSeparationEngine.clearCache(applicationContext)
                        sendReply(replyTo, MSG_RESULT, Bundle().apply {
                            putBoolean("ok", true)
                            putInt("removed", n)
                        })
                    }
                }
                MSG_SEPARATE_STEMS -> {
                    val data = Bundle(msg.data)
                    val job = scope.launch {
                        try {
                            workMutex.withLock {
                                coroutineContext.ensureActive()
                                val uriStr = data.getString("audioUri").orEmpty()
                                if (uriStr.isBlank()) error("Missing audioUri")
                                val modelId = data.getString("model", "fast")
                                val startMs = data.getLong("startMs", -1L)
                                val endMs = data.getLong("endMs", -1L)
                                val wantVocals = data.getBoolean("wantVocals", true)
                                val wantInst = data.getBoolean("wantInst", true)
                                val vocalsOnly16k = data.getBoolean("vocalsOnly16k", false)
                                val cacheKey = data.getString("cacheKey", "")
                                val callerPkg = data.getString("callerPackage", "com.aidj.app").ifBlank { "com.aidj.app" }

                                var lastSent = -1f
                                val res = StemSeparationEngine.separate(
                                    ctx = applicationContext,
                                    audioUri = Uri.parse(uriStr),
                                    modelId = modelId,
                                    startMs = startMs,
                                    endMs = endMs,
                                    wantVocals = wantVocals,
                                    wantInst = wantInst,
                                    vocalsOnly16k = vocalsOnly16k,
                                    cacheKey = cacheKey,
                                    checkCancel = { coroutineContext.ensureActive() }
                                ) { p ->
                                    if (p - lastSent >= 0.04f || p >= 0.99f) {
                                        lastSent = p
                                        sendReply(replyTo, MSG_PROGRESS, Bundle().apply { putFloat("progress", p) })
                                    }
                                }

                                val vocUri = res.vocalsFile?.let { StemFileProvider.uriForFile(it) }
                                val instUri = res.instFile?.let { StemFileProvider.uriForFile(it) }
                                val grants = setOf(callerPkg, "com.aidj.app", "com.aidj.plugin.neurallyrics")
                                for (gPkg in grants) {
                                    vocUri?.let { runCatching { grantUriPermission(gPkg, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
                                    instUri?.let { runCatching { grantUriPermission(gPkg, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
                                }

                                sendReply(replyTo, MSG_RESULT, Bundle().apply {
                                    putBoolean("ok", true)
                                    vocUri?.let { putString("vocalsUri", it.toString()) }
                                    instUri?.let { putString("instUri", it.toString()) }
                                    putString("model", res.modelId)
                                    putInt("sampleRate", res.sampleRate)
                                    putInt("channels", res.channels)
                                    putBoolean("cached", res.cached)
                                    putLong("elapsedMs", res.elapsedMs)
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
        if (level >= TRIM_MEMORY_RUNNING_LOW) StemSeparationEngine.releaseSession()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        StemSeparationEngine.releaseSession()
    }

    override fun onDestroy() {
        cancelActiveJobs()
        scope.cancel()
        StemSeparationEngine.releaseSession()
        super.onDestroy()
    }
}
