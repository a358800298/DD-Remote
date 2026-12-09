// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.access

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Uses the root manager once per command. The engine is started only after switching to the shell identity.
 *
 * Three routes are tried, because root managers differ in what they allow: the shipped launcher under /data/app,
 * a copy of it in /data/local/tmp (some setups refuse to exec a file from app storage), and a root manager that
 * takes the target uid itself (`su 2000 -c`). When all of them fail the reason the root shell printed is kept in
 * [detail] so the access page can show it.
 */
class RootShell(context: Context) {
    enum class State { UNCHECKED, CHECKING, UNAVAILABLE, SHELL_FAILED, READY }

    private enum class Route { LAUNCHER, STAGED, NUMERIC, ROOT }

    private data class Exec(val ready: Boolean, val lines: List<String>, val outcome: State, val code: Int)

    private val prefs = context.getSharedPreferences("remote_settings", Context.MODE_PRIVATE)
    private val launcher = File(context.applicationInfo.nativeLibraryDir, "libremote_shell.so")
    private val readers = Executors.newCachedThreadPool { Thread(it, "root-shell").apply { isDaemon = true } }
    private val _state = MutableStateFlow(State.UNCHECKED)
    val state: StateFlow<State> = _state.asStateFlow()

    /** What the root shell last printed, so a failed switch to the shell identity is readable on the phone. */
    private val _detail = MutableStateFlow("")
    val detail: StateFlow<String> = _detail.asStateFlow()

    /** Which route worked last time, so a resumed session does not have to rediscover it. */
    @Volatile private var route: Route =
        runCatching { Route.valueOf(prefs.getString(KEY_ROUTE, "") ?: "") }.getOrDefault(Route.LAUNCHER)

    /** The `su` that answered last time, so the search happens once. */
    @Volatile private var su: String = SU

    val ready: Boolean get() = state.value == State.READY
    /** A prior successful check allows an interrupted session to try to resume after an update. */
    val wasReady: Boolean get() = prefs.getBoolean(KEY_GRANTED, false)

    @Synchronized fun authorize() {
        _state.value = State.CHECKING
        _detail.value = ""
        if (attempt(Route.LAUNCHER, ":", record = true)) return
        // Only a launcher the root shell could not exec is worth copying; a denied root request is not.
        if (_state.value == State.SHELL_FAILED) {
            if (stageLauncher() != null && attempt(Route.STAGED, ":", record = true)) return
        }
        if (attempt(Route.NUMERIC, ":", record = true)) return
        // Last resort: let the engine itself run as root, for root managers that cannot switch the uid at all.
        if (attempt(Route.ROOT, ":", record = true)) return
        probe()
    }

    @Synchronized fun shell(command: String, timeoutMs: Long): Boolean {
        val order = listOf(route, Route.LAUNCHER, Route.NUMERIC, Route.STAGED, Route.ROOT).distinct()
        return order.any { attempt(it, command, timeoutMs, record = false) }
    }

    /**
     * Runs [command] through the root shell and returns everything it printed. Used by the diagnostics page on
     * the phone, where the engine log and the root shell's own view of the system are the only evidence available.
     */
    @Synchronized
    fun capture(command: String, timeoutMs: Long = CAPTURE_TIMEOUT_MS): String {
        val direct = execute(listOf("su", "-c", command), timeoutMs)
        if (direct.code == 0 || direct.lines.isNotEmpty()) return direct.lines.joinToString("\n").ifBlank { "(no output)" }
        val viaLauncher = execute(listOf("su", "-c", launcherScript(command, launcher.absolutePath)), timeoutMs)
        return viaLauncher.lines.joinToString("\n").ifBlank { "su exited ${direct.code} without output" }
    }

    /** Copies the launcher to a directory root can exec from; null when even that is not allowed. */
    private fun stageLauncher(): String? {
        val script = "cat ${quote(launcher.absolutePath)} > $STAGED_PATH && chmod 755 $STAGED_PATH"
        val result = execute(listOf("su", "-c", script), STAGE_TIMEOUT_MS)
        return if (result.code == 0) STAGED_PATH else {
            Log.w(TAG, "Could not stage the launcher: ${result.lines.joinToString(" | ")}")
            null
        }
    }

    private fun attempt(route: Route, command: String, timeoutMs: Long = AUTH_TIMEOUT_MS, record: Boolean): Boolean {
        val result = when (route) {
            Route.LAUNCHER -> execute(listOf("su", "-c", launcherScript(command, launcher.absolutePath)), timeoutMs)
            Route.STAGED -> execute(listOf("su", "-c", launcherScript(command, STAGED_PATH)), timeoutMs)
            Route.NUMERIC -> numericSu(command, timeoutMs)
            Route.ROOT -> execute(listOf("su", "-c", rootScript(command)), timeoutMs)
        }
        if (record) publish(if (result.ready) State.READY else result.outcome, result.lines)
        if (result.ready && this.route != route) {
            this.route = route
            prefs.edit().putString(KEY_ROUTE, route.name).apply()
        }
        return result.ready
    }

    /** Runs the launcher, which drops to the shell identity before starting the shell. */
    private fun launcherScript(command: String, binary: String): String {
        val shellScript = "printf '%s\\n' $SHELL_READY\n$command"
        return "case \"\$(/system/bin/id -u)\" in 0|2000) printf '%s\\n' $ROOT_GRANTED ;; *) exit 1 ;; esac\n" +
            "exec ${quote(binary)} ${quote(shellScript)}"
    }

    /** For root managers that switch identity themselves: `su <uid> -c <script>`. */
    private fun numericSu(command: String, timeoutMs: Long): Exec {
        val script = "[ \"\$(/system/bin/id -u)\" = \"2000\" ] && printf '%s\\n' $SHELL_READY\n$command"
        return execute(listOf("su", NUMERIC_UID, "-c", script), timeoutMs)
    }

    /** Runs the command as root itself; used when no route can reach the shell identity. */
    private fun rootScript(command: String): String =
        "[ \"\$(/system/bin/id -u)\" = \"0\" ] || exit 1\n" +
            "printf '%s\\n' $SHELL_READY\n$command"

    /** Collects what the root shell says about itself when no route reached the shell identity. */
    private fun probe() {
        val script = buildString {
            append("printf 'D1 uid=%s\\n' \"\$(/system/bin/id -u)\"\n")
            append("printf 'D2 context=%s\\n' \"\$(cat /proc/self/attr/current 2>&1)\"\n")
            append("printf 'D3 selinux=%s\\n' \"\$(/system/bin/getenforce 2>&1)\"\n")
            append("printf 'D4 groups=%s\\n' \"\$(/system/bin/id -G 2>&1)\"\n")
            append("printf 'D5 launcher=%s\\n' \"\$(/system/bin/ls -lZ ${quote(launcher.absolutePath)} 2>&1)\"\n")
            append("${quote(launcher.absolutePath)} '/system/bin/id -u' 2>&1\n")
        }
        val result = execute(listOf("su", "-c", script), PROBE_TIMEOUT_MS)
        _detail.value = result.lines.joinToString("\n")
        Log.w(TAG, "Root diagnostics:\n${result.lines.joinToString("\n")}")
    }

    private fun execute(args: List<String>, timeoutMs: Long): Exec {
        val process = try {
            start(args)
        } catch (error: IOException) {
            Log.w(TAG, "Could not run ${args.firstOrNull()}", error)
            return Exec(false, listOf("su: ${error.message ?: "cannot start"}"), State.UNAVAILABLE, -1)
        }

        // Manager warnings and command output may share the stream. Only our stage markers count.
        val observed = AtomicReference(State.UNAVAILABLE)
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val output = readers.submit {
            process.inputStream.bufferedReader().useLines { stream ->
                stream.forEach { line ->
                    val text = line.trim()
                    when (text) {
                        ROOT_GRANTED -> observed.compareAndSet(State.UNAVAILABLE, State.SHELL_FAILED)
                        SHELL_READY -> observed.set(State.READY)
                        else -> if (text.isNotEmpty() && text.length <= MAX_DETAIL_CHARS) {
                            lines.add(text)
                            if (lines.size > MAX_DETAIL_LINES) lines.removeAt(0)
                        }
                    }
                }
            }
        }

        var exited = false
        var code = -1
        try {
            process.outputStream.close()
            exited = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (exited) code = runCatching { process.exitValue() }.getOrDefault(-1)
            else lines.add("timeout after ${timeoutMs / 1000}s")
            output.get(2, TimeUnit.SECONDS)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "Root command failed at ${observed.get()}", error)
        } finally {
            process.destroyForcibly()
            output.cancel(true)
        }

        val outcome = observed.get()
        return Exec(exited && code == 0 && outcome == State.READY, lines.toList(), outcome, code)
    }

    /**
     * Starts the process. Root managers install `su` in different places, and an app process does not always have
     * it on PATH, so every known location is tried before giving up.
     */
    private fun start(args: List<String>): Process {
        if (args.firstOrNull() != SU) return ProcessBuilder(args).redirectErrorStream(true).start()
        var failure: IOException? = null
        for (binary in listOf(su) + SU_PATHS) {
            try {
                val process = ProcessBuilder(listOf(binary) + args.drop(1)).redirectErrorStream(true).start()
                su = binary
                return process
            } catch (error: IOException) {
                failure = error
            }
        }
        throw failure ?: IOException("su not found")
    }

    private fun publish(next: State, lines: List<String>) {
        if (next != State.READY) Log.w(TAG, "Root access check: $next ${lines.joinToString(" | ")}")
        _detail.value = if (next == State.READY) "" else lines.joinToString("\n")
        if (wasReady != (next == State.READY)) prefs.edit().putBoolean(KEY_GRANTED, next == State.READY).apply()
        _state.value = next
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val TAG = "RemoteRoot"
        const val KEY_GRANTED = "root_granted"
        const val KEY_ROUTE = "root_route"
        const val ROOT_GRANTED = "__REMOTE_ROOT_GRANTED__"
        const val SHELL_READY = "__REMOTE_SHELL_READY__"
        const val STAGED_PATH = "/data/local/tmp/ddremote-shell"
        const val SU = "su"
        val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su")
        const val NUMERIC_UID = "2000"
        const val AUTH_TIMEOUT_MS = 30_000L
        const val STAGE_TIMEOUT_MS = 15_000L
        const val PROBE_TIMEOUT_MS = 15_000L
        const val CAPTURE_TIMEOUT_MS = 10_000L
        const val MAX_DETAIL_LINES = 8
        const val MAX_DETAIL_CHARS = 200
    }
}
