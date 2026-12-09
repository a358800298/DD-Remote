// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.ybblab.ddremote.engine.IRemoteEngine
import com.ybblab.ddremote.engine.IRemoteEngineListener
import com.ybblab.ddremote.engine.IRemoteTextInput
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

/** The engine hands the app its Binder through a protected broadcast; only this app can receive it. */
class EngineBridge(private val context: Context) {
    data class Response(val json: JSONObject, val payload: ByteArray?)
    fun interface FrameListener {
        fun onFrame(frameAtMs: Long, jpeg: ByteArray)
    }
    fun interface H264Listener {
        fun onPacket(streamId: Int, ptsUs: Long, flags: Int, data: ByteArray)
    }
    fun interface AudioListener {
        fun onPacket(streamId: Int, ptsUs: Long, flags: Int, data: ByteArray)
    }
    fun interface StateListener {
        fun onState(json: String)
    }

    private val owner = Binder()
    private val frameListeners = CopyOnWriteArraySet<FrameListener>()
    private val h264Listeners = CopyOnWriteArraySet<H264Listener>()
    private val audioListeners = CopyOnWriteArraySet<AudioListener>()
    private val stateListeners = CopyOnWriteArraySet<StateListener>()
    private val service = AtomicReference<IRemoteEngine?>()

    /** 免密 fork: the engine runs as the shell user, or as root where the root manager refuses the uid switch. */
    private fun isEngineUid(uid: Int): Boolean = uid == 2000 || uid == 0

    private val textInput = object : IRemoteTextInput.Stub() {
        override fun commit(displayId: Int, uid: Int, packageName: String, text: String): Int {
            if (!isEngineUid(Binder.getCallingUid())) throw SecurityException("Caller is not the shell engine")
            return RemoteInputMethod.commit(displayId, uid, packageName, text)
        }
    }

    private val engineListener = object : IRemoteEngineListener.Stub() {
        override fun onFrame(frameAtMs: Long, jpeg: ByteArray?) {
            if (!isEngineUid(Binder.getCallingUid())) return
            if (jpeg == null || jpeg.isEmpty() || jpeg.size > MAX_FRAME) return
            frameListeners.forEach { listener ->
                runCatching { listener.onFrame(frameAtMs, jpeg) }
            }
        }

        override fun onH264(streamId: Int, ptsUs: Long, flags: Int, data: ByteArray?) {
            if (!isEngineUid(Binder.getCallingUid())) return
            if (data == null || data.isEmpty() || data.size > MAX_FRAME) return
            h264Listeners.forEach { listener ->
                runCatching { listener.onPacket(streamId, ptsUs, flags, data) }
            }
        }

        override fun onAudio(streamId: Int, ptsUs: Long, flags: Int, data: ByteArray?) {
            if (!isEngineUid(Binder.getCallingUid())) return
            if (data == null || data.isEmpty() || data.size > MAX_AUDIO_PACKET) return
            audioListeners.forEach { listener ->
                runCatching { listener.onPacket(streamId, ptsUs, flags, data) }
            }
        }

        override fun onState(json: String?) {
            if (!isEngineUid(Binder.getCallingUid())) return
            if (json.isNullOrEmpty()) return
            stateListeners.forEach { listener ->
                runCatching { listener.onState(json) }
            }
        }
    }

    private val offerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ddremote-engine-offer").apply { isDaemon = true }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION) return
            val extras = intent.extras ?: return
            val pending = goAsync()
            offerExecutor.execute {
                try {
                    val info = context.packageManager.getPackageInfo(context.packageName, 0)
                    if (!isEngineUid(extras.getInt("uid", -1)) || extras.getInt("protocol", -1) != PROTOCOL_VERSION ||
                        extras.getString("source") != context.applicationInfo.sourceDir ||
                        extras.getLong("updated", -1) != info.lastUpdateTime
                    ) {
                        // An engine from a previous install says so here: its uid and APK differ from this one.
                        Log.w("DDRemote", "Engine offer ignored: uid=${extras.getInt("uid", -1)} " +
                            "protocol=${extras.getInt("protocol", -1)} source=${extras.getString("source")} " +
                            "updated=${extras.getLong("updated", -1)} expected=${context.applicationInfo.sourceDir}")
                        return@execute
                    }
                    val binder = extras.getBinder("binder")?.takeIf { it.isBinderAlive } ?: return@execute
                    if (service.get()?.asBinder() == binder) return@execute
                    val remote = IRemoteEngine.Stub.asInterface(binder)
                    if (remote.protocolVersion != PROTOCOL_VERSION || !isEngineUid(remote.uid)) return@execute
                    remote.attach(owner, engineListener, textInput)
                    binder.linkToDeath({ service.compareAndSet(remote, null) }, 0)
                    service.set(remote)
                    if (!binder.isBinderAlive) service.compareAndSet(remote, null)
                } catch (error: Exception) {
                    Log.w("DDRemote", "Engine offer rejected: ${error.javaClass.simpleName}")
                } finally {
                    pending.finish()
                }
            }
        }
    }

    fun register() {
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION),
            "android.permission.DUMP",
            null,
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    fun addFrameListener(listener: FrameListener) { frameListeners.add(listener) }
    fun removeFrameListener(listener: FrameListener) { frameListeners.remove(listener) }
    fun addH264Listener(listener: H264Listener) { h264Listeners.add(listener) }
    fun removeH264Listener(listener: H264Listener) { h264Listeners.remove(listener) }
    fun addAudioListener(listener: AudioListener) { audioListeners.add(listener) }
    fun removeAudioListener(listener: AudioListener) { audioListeners.remove(listener) }
    fun addStateListener(listener: StateListener) { stateListeners.add(listener) }
    fun removeStateListener(listener: StateListener) { stateListeners.remove(listener) }

    fun call(command: JSONObject): Response {
        when (command.optString("op")) {
            "start", "display_health" -> command.put("remoteIme", RemoteInputMethod.selected(context))
        }
        val text = command.toString()
        require(text.toByteArray(Charsets.UTF_8).size in 2..16_384)
        val remote = connectedEngine() ?: throw IOException("Virtual screen engine unavailable")
        val result = try {
            remote.execute(text)
        } catch (error: android.os.DeadObjectException) {
            // Binder can reject a transaction while the engine process is still alive.
            if (!remote.asBinder().isBinderAlive) service.compareAndSet(remote, null)
            throw IOException("Virtual screen engine unavailable", error)
        }
        val header = result.getString("json") ?: throw IOException("Invalid engine response")
        val payload = result.getByteArray("payload")
        if (payload != null && payload.size > MAX_FRAME) throw IOException("Invalid frame size")
        return Response(JSONObject(header), payload)
    }

    fun call(op: String): Response = call(JSONObject().put("op", op))

    fun setStreamConfig(jpeg: Boolean, h264: Boolean, requestKeyFrame: Boolean = false): JSONObject? =
        runCatching {
            if (!ready()) return@runCatching null
            call(
                JSONObject()
                    .put("op", "stream")
                    .put("jpeg", jpeg)
                    .put("h264", h264)
                    .put("keyframe", requestKeyFrame),
            ).json
        }.getOrNull()

    internal fun connectedEngine(): IRemoteEngine? = service.get()?.takeIf { it.asBinder().isBinderAlive }

    fun ready(): Boolean = connectedEngine() != null

    companion object {
        const val PROTOCOL_VERSION = 18
        private const val MAX_FRAME = 512 * 1024
        private const val MAX_AUDIO_PACKET = 16 * 1024
        private const val ACTION = "com.ybblab.ddremote.action.ENGINE_READY"
    }
}
