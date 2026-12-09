// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.ybblab.ddremote.access.AccessMethod
import com.ybblab.ddremote.adb.NetworkAdb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates the remote session behind an explicit owner-controlled master switch.
 * When off, no HTTP server, virtual display, or Tailscale tunnel runs on this phone.
 * When on, the loopback-only server and Tailscale tunnel stay up and recover automatically.
 */
class Sessions(private val app: RemoteApp) {
    data class Snapshot(
        val state: RemoteService.State = RemoteService.State.IDLE,
        val startedAtMs: Long = 0L,
        val viewers: List<RemoteHttpServer.Viewer> = emptyList(),
        val engineReady: Boolean = false,
    )

    /** Why a start did not go ahead. NOTIFICATIONS: remote needs its notifications (see [NotificationGate]). */
    enum class StartProblem { NEEDS_ACCESS, ENGINE, NOTIFICATIONS }

    private val prefs = app.getSharedPreferences(RemoteService.PREFS, Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_USER_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()
    private val _engineRunning = MutableStateFlow(false)
    val engineRunning: StateFlow<Boolean> = _engineRunning.asStateFlow()
    private val _starting = MutableStateFlow(false)
    val starting: StateFlow<Boolean> = _starting.asStateFlow()
    private val _problem = MutableStateFlow<StartProblem?>(null)
    /** Why remote is not on right now, until a try goes through. */
    val problem: StateFlow<StartProblem?> = _problem.asStateFlow()
    private var lastReofferAt = 0L
    private var nextTryAt = 0L
    private var failures = 0

    /** Explicit owner toggle from the Home switch: turning off tears down server, virtual display, and Tailscale. */
    fun setEnabled(on: Boolean) {
        if (_enabled.value == on && (!on || RemoteService.state == RemoteService.State.RUNNING)) return
        prefs.edit().putBoolean(KEY_USER_ENABLED, on).apply()
        _enabled.value = on
        _problem.value = null
        if (on) {
            if (app.tailnet.enabled || app.accountless.enabled) askToRunUnrestricted()
            if (app.lock.isSet.value && app.tailnet.enabled) app.tailnet.start()
            nextTryAt = 0L
            failures = 0
            keepOn()
        } else {
            nextTryAt = 0L
            failures = 0
            _starting.value = false
            if (RemoteService.state != RemoteService.State.IDLE) {
                app.startService(Intent(app, RemoteService::class.java).setAction(RemoteService.ACTION_STOP))
            }
            app.lan.setEnabled(false)
            app.tailnet.stop()
            RemoteService.startedAtMs = 0L
            RemoteService.state = RemoteService.State.IDLE
            poll()
        }
    }

    /** Called by RemoteService when the owner taps "Stop remote" directly from the notification shade. */
    internal fun markDisabledFromNotification() {
        app.lan.setEnabled(false)
        prefs.edit().putBoolean(KEY_USER_ENABLED, false).apply()
        _enabled.value = false
        _problem.value = null
        _starting.value = false
        nextTryAt = 0L
        failures = 0
    }

    /** Reads the session's state again; the pages call this about once a second while shown. */
    fun poll() {
        _snapshot.value = Snapshot(
            state = RemoteService.state,
            startedAtMs = RemoteService.startedAtMs,
            viewers = RemoteService.viewers(),
            engineReady = app.bridge.ready(),
        )
        _engineRunning.value = app.bridge.ready()
        if (!_enabled.value) return
        // An engine that runs but lost touch with the app offers itself again.
        val now = android.os.SystemClock.elapsedRealtime()
        if (!app.bridge.ready() && now - lastReofferAt > REOFFER_MS && app.accessController.state.value.ready) {
            lastReofferAt = now
            app.scope.launch(Dispatchers.IO) { runAsShell(EngineLaunch.reofferCommand()) }
        }
        keepOn()
    }

    /**
     * Keeps remote running while the owner switch is on. Called when the app starts, when the way to the shell
     * becomes ready, and every few seconds; a try that failed waits longer each time before the next.
     */
    fun keepOn() {
        if (!app.setupDone || !app.lock.isSet.value || !_enabled.value || _starting.value) return
        if (!NotificationGate.ready(app)) {
            // Remote never runs where the phone could not show it; RemoteService stops a running one.
            _problem.value = StartProblem.NOTIFICATIONS
            return
        }
        if (_problem.value == StartProblem.NOTIFICATIONS) {
            _problem.value = null
            nextTryAt = 0L
        }
        val state = RemoteService.state
        if (state == RemoteService.State.RUNNING || state == RemoteService.State.STARTING) {
            if (state == RemoteService.State.RUNNING) failures = 0
            // A session waiting for its engine keeps saying why; the service retries the engine itself.
            if (state == RemoteService.State.RUNNING || app.bridge.ready()) _problem.value = null
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (state == RemoteService.State.FAILED && _problem.value == null) {
            // The engine ran but the virtual screen did not come up.
            _problem.value = StartProblem.ENGINE
            failures++
            nextTryAt = now + backoff()
            return
        }
        if (now < nextTryAt) return
        app.scope.launch { start() }
    }

    /** Tries again now, without waiting for the next round. */
    fun retry() {
        if (!_enabled.value) return
        nextTryAt = 0L
        if (RemoteService.state == RemoteService.State.STARTING && !app.bridge.ready()) {
            // The session is up and waiting for its engine: the owner asked to try the engine again now.
            if (app.setupDone && app.lock.isSet.value) app.scope.launch { start() }
            return
        }
        keepOn()
    }

    /** Starts the engine when it is not running, then the session. Null when it went ahead. */
    suspend fun start(): StartProblem? {
        if (!app.lock.isSet.value || !_enabled.value || _starting.value || RemoteService.state == RemoteService.State.RUNNING) return null
        if (!NotificationGate.ready(app)) {
            _problem.value = StartProblem.NOTIFICATIONS
            return StartProblem.NOTIFICATIONS
        }
        _starting.value = true
        val problem = tryStart()
        _problem.value = problem
        if (problem == null) failures = 0 else {
            failures++
            nextTryAt = android.os.SystemClock.elapsedRealtime() + backoff()
        }
        return problem
    }

    /**
     * Doze cuts an optimized app off the network while the phone lies still, so a remote device can no longer
     * reach it. Ask once, when the owner turns remote on with cross-network access; the Settings row stays.
     */
    @SuppressLint("BatteryLife") // Remote access must stay reachable while the phone is idle.
    private fun askToRunUnrestricted() {
        val power = app.getSystemService(PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(app.packageName) || prefs.getBoolean(KEY_ASKED_UNRESTRICTED, false)) return
        prefs.edit().putBoolean(KEY_ASKED_UNRESTRICTED, true).apply()
        runCatching {
            app.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${app.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** 10 s after the first failure, doubling up to 80 s. */
    private fun backoff() = RETRY_MS shl (failures - 1).coerceIn(0, 3)

    private suspend fun tryStart(): StartProblem? {
        try {
            if (app.tailnet.enabled) app.tailnet.start()
            val problem = withContext(Dispatchers.IO) {
                if (!launchEngine()) return@withContext StartProblem.NEEDS_ACCESS
                repeat(40) {
                    if (app.bridge.ready()) return@withContext null
                    Thread.sleep(150)
                }
                if (app.bridge.ready()) null else StartProblem.ENGINE
            }
            if (!_enabled.value) return problem
            // Start the session even without the engine: the server and tunnels let paired controllers find this
            // phone and tell why there is no picture, and the service keeps trying to start the engine.
            ContextCompat.startForegroundService(
                app,
                Intent(app, RemoteService::class.java).setAction(RemoteService.ACTION_START),
            )
            // Starting from here on, so a failure the service reports later is told apart from an old one.
            RemoteService.state = RemoteService.State.STARTING
            return problem
        } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
            // Android lets the app start it only while it is in use; the next open of the app does.
            nextTryAt = android.os.SystemClock.elapsedRealtime() + RETRY_MS
            return null
        } catch (_: Exception) {
            return StartProblem.ENGINE
        } finally {
            _starting.value = false
        }
    }

    /** Ends one controller's connection without removing it. */
    fun disconnect(sessionId: String) {
        app.scope.launch(Dispatchers.IO) { RemoteService.disconnect(sessionId); poll() }
    }

    internal suspend fun launchEngine(): Boolean = app.bridge.ready() ||
        runAsShell(
            EngineLaunch.startCommand(
                app.applicationInfo.sourceDir,
                app.applicationInfo.uid,
                requireDevSettings = app.access.method.value != AccessMethod.ROOT && app.access.method.value != AccessMethod.SHIZUKU,
            )
        )

    /** Runs [command] as the shell through the chosen way; false when that way is not ready. */
    private suspend fun runAsShell(command: String): Boolean = withContext(Dispatchers.IO) {
        app.access.runPrivileged(command, 15_000L)?.let { return@withContext it }
        when (app.access.method.value) {
            AccessMethod.WIRELESS -> {
                if (!app.pairingManager.isShellReady && app.pairingManager.isPreviouslyPaired) {
                    app.pairingManager.reconnect(false)
                    val deadline = System.currentTimeMillis() + 6_000L
                    while (!app.pairingManager.isShellReady && System.currentTimeMillis() < deadline) {
                        kotlinx.coroutines.delay(150L)
                    }
                }
                app.pairingManager.isShellReady && !app.pairingManager.shell(command, 15_000L).contains("[ADB_")
            }
            else -> app.networkAdb.use(onShell = { client -> client.shell(command) }) is NetworkAdb.Result.Ready
        }
    }

    /** A single-use pairing code for a DD-Remote client, paired with this phone's short public-key check code. */
    data class Invitation(val code: String, val keyCode: String, val expiresAtMs: Long, val fingerprint: String)

    suspend fun invite(): Invitation? {
        val pin = withContext(Dispatchers.IO) {
            runCatching { TlsIdentity.publicKeySha256(app) }.getOrDefault("")
        }
        if (!Fork.NO_OWNER_CHECK && app.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) {
            app.trust.cancelPairingCode()
            return null
        }
        val code = app.trust.createPairingCode()
        val keyCode = if (pin.isEmpty()) "" else TlsIdentity.shortKeyCode(pin)
        return Invitation(code, keyCode, System.currentTimeMillis() + PairingRegistry.CODE_LIFETIME_MS, pin)
    }

    /** Formatted SHA-256 of this phone's TLS public key (SPKI), matching what desktop controllers pin. */
    suspend fun fingerprint(): String = withContext(Dispatchers.IO) {
        runCatching {
            TlsIdentity.publicKeySha256(app).uppercase().chunked(2).joinToString(":")
        }.getOrDefault("")
    }

    /** Short 12-hex verification code derived from this phone's TLS public key. */
    suspend fun keyCode(): String = withContext(Dispatchers.IO) {
        runCatching { TlsIdentity.shortKeyCode(TlsIdentity.publicKeySha256(app)) }.getOrDefault("")
    }

    private companion object {
        const val KEY_USER_ENABLED = "user_enabled"
        private const val KEY_ASKED_UNRESTRICTED = "asked_unrestricted_battery"
        const val REOFFER_MS = 5_000L
        const val RETRY_MS = 10_000L
    }
}
