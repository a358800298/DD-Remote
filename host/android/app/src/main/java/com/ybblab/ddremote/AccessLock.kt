// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Paired controllers must prove knowledge of the access password before gaining access. The stored verifier
 * combines a salted PBKDF2 hash with [seal], a key held in Android Keystore. Failed attempts are serialized,
 * persisted per controller and throttled from the first failure. At [MAX_FAILURES] the caller revokes the pairing.
 *
 * A right password gives a grant: a random value the controller page keeps in memory only, so opening the page again
 * asks again. A grant ends when idle for [GRANT_IDLE_MS], when the password changes, when its device is removed,
 * or when the phone owner disconnects that device. A controller can only request [status] and [unlock].
 */
class AccessLock(
    private val read: () -> String,
    private val write: (String) -> Unit,
    private val seal: (ByteArray) -> ByteArray,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long,
    private val random: SecureRandom = SecureRandom(),
    private val iterations: Int = ITERATIONS,
) {
    data class Status(val numeric: Boolean, val triesLeft: Int, val retryAfterMs: Long)

    sealed interface Unlock {
        data class Granted(val grant: String) : Unlock
        data object Unavailable : Unlock
        data class Wrong(val triesLeft: Int, val retryAfterMs: Long) : Unlock
        data class Wait(val triesLeft: Int, val retryAfterMs: Long) : Unlock
        /** The last allowed try was wrong: the caller removes the device. */
        data object Removed : Unlock
    }

    private class Grant(val deviceId: String, @Volatile var lastUsedMs: Long)
    private class Failures(val count: Int, val untilMs: Long)

    private var state: JSONObject = runCatching { JSONObject(read()) }.getOrDefault(JSONObject())
    // Keep grant lookups lock-free so 600k PBKDF2 in unlock() never stalls hot media/input threads.
    private val grants = java.util.concurrent.ConcurrentHashMap<String, Grant>()
    private val unlockLock = Any()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val _isSet = MutableStateFlow(state.has(MAC) || state.optBoolean(OPEN))

    /**
     * Whether remote may run at all: a password is set, or the owner turned on LAN 免密. A session needs this to start,
     * so 免密 alone is enough to bring the phone's server up.
     */
    val isSet: StateFlow<Boolean> = _isSet.asStateFlow()

    /**
     * 免密: a controller that already proved it is paired may reach the virtual screen over the local network without
     * the access password. Every other route, and every unpaired controller, still needs the password.
     */
    private val _open = MutableStateFlow(state.optBoolean(OPEN))
    val open: StateFlow<Boolean> = _open.asStateFlow()

    /** Turns LAN 免密 on or off. Every live grant ends, so turning it on never extends an existing session. */
    fun setOpen(enabled: Boolean) {
        synchronized(this) {
            save(JSONObject(state.toString()).apply { if (enabled) put(OPEN, true) else remove(OPEN) })
            grants.clear()
        }
        listeners.forEach { it() }
    }

    fun addChangeListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeChangeListener(listener: () -> Unit) { listeners.remove(listener) }

    /** Sets or changes the password. Every grant ends and every count of wrong tries starts over. 免密 stays as it is. */
    fun set(password: String) {
        require(problem(password) == null) { "password is too short or too easy to guess" }
        val next = verifier(password, JSONObject(state.toString()).apply { remove(FAILS) })
        synchronized(this) {
            save(next)
            grants.clear()
        }
        listeners.forEach { it() }
    }

    private fun verifier(password: String, next: JSONObject): JSONObject {
        val salt = ByteArray(16).also(random::nextBytes)
        return next.put(SALT, encode(salt))
            .put(ITER, iterations)
            .put(MAC, encode(sealed(password, salt, iterations)))
            .put(NUMERIC, password.all { it in '0'..'9' })
    }

    @Synchronized
    fun status(deviceId: String): Status {
        val failures = failures(deviceId)
        return Status(state.optBoolean(NUMERIC), MAX_FAILURES - failures.count, waitMs(failures))
    }

    /** One try. Runs one at a time, so the slow hash also limits how fast anyone can guess. */
    fun unlock(deviceId: String, password: String): Unlock = synchronized(unlockLock) {
        val currentState = synchronized(this) { state }
        if (!currentState.has(MAC)) return Unlock.Unavailable
        val before = synchronized(this) { failures(deviceId) }
        if (before.count >= MAX_FAILURES) return Unlock.Removed
        waitMs(before).takeIf { it > 0 }?.let { return Unlock.Wait(MAX_FAILURES - before.count, it) }
        val ok = password.codePointCount(0, password.length) <= MAX_LENGTH && matches(currentState, password)
        synchronized(this) {
            if (!state.has(MAC)) return Unlock.Unavailable
            if (ok) {
                if (state.getInt(ITER) < iterations) {
                    val next = verifier(password, JSONObject(state.toString()))
                    next.optJSONObject(FAILS)?.remove(deviceId)
                    save(next)
                } else setFailures(deviceId, null)
                val now = elapsed()
                // Sweep expired grants and cap active grants per device so memory stays bounded.
                grants.entries.removeIf { now - it.value.lastUsedMs > GRANT_IDLE_MS }
                val forDevice = grants.entries.filter { it.value.deviceId == deviceId }.sortedBy { it.value.lastUsedMs }
                if (forDevice.size >= MAX_GRANTS_PER_DEVICE) {
                    forDevice.take(forDevice.size - MAX_GRANTS_PER_DEVICE + 1).forEach { grants.remove(it.key) }
                }
                val grant = encode(ByteArray(32).also(random::nextBytes))
                grants[hash(grant)] = Grant(deviceId, now)
                return Unlock.Granted(grant)
            }
            val count = before.count + 1
            if (count >= MAX_FAILURES) {
                setFailures(deviceId, Failures(count, 0))
                grants.values.removeIf { it.deviceId == deviceId }
                return Unlock.Removed
            }
            val after = Failures(count, wallClock() + delayAfter(count))
            setFailures(deviceId, after)
            return Unlock.Wrong(MAX_FAILURES - count, waitMs(after))
        }
    }

    /** Checks whether [grant] is active for [deviceId] and refreshes its idle timer. */
    fun allows(deviceId: String, grant: String?, lan: Boolean = false): Boolean = check(deviceId, grant, true, lan)

    /** Checks whether [grant] is still active for [deviceId] WITHOUT refreshing the idle timer (for background polls/pings). */
    fun isActive(deviceId: String, grant: String?, lan: Boolean = false): Boolean = check(deviceId, grant, false, lan)

    /** Keeps an active, non-expired grant fresh on real user activity; never revives an expired grant. */
    fun touch(deviceId: String, grant: String?, lan: Boolean = false): Boolean = check(deviceId, grant, true, lan)

    private fun check(deviceId: String, grant: String?, refresh: Boolean, lan: Boolean): Boolean {
        // 免密 skips the password for a paired controller that reached us on the local network.
        if (_open.value && lan) return true
        if (!_isSet.value) return false
        if (grant.isNullOrEmpty() || grant.length > 64) return false
        val key = hash(grant)
        val entry = grants[key] ?: return false
        val now = elapsed()
        if (entry.deviceId != deviceId || now - entry.lastUsedMs > GRANT_IDLE_MS) {
            if (now - entry.lastUsedMs > GRANT_IDLE_MS) grants.remove(key, entry)
            return false
        }
        if (refresh) entry.lastUsedMs = now
        return true
    }

    /** A device was removed: its grants and its count of wrong tries go with it. [deviceId] null means every device. */
    @Synchronized
    fun forget(deviceId: String?) {
        if (deviceId == null) {
            grants.clear()
            if (state.has(FAILS)) save(JSONObject(state.toString()).apply { remove(FAILS) })
        } else forgetLocked(deviceId)
    }

    private fun forgetLocked(deviceId: String) {
        endGrants(deviceId)
        setFailures(deviceId, null)
    }

    /** Ends live authorization while retaining pairing and the count of failed password attempts. */
    @Synchronized
    fun endGrants(deviceId: String) {
        grants.values.removeAll { it.deviceId == deviceId }
    }

    private fun matches(currentState: JSONObject, password: String): Boolean {
        val salt = runCatching { decode(currentState.getString(SALT)) }.getOrNull() ?: return false
        val expected = runCatching { decode(currentState.getString(MAC)) }.getOrNull() ?: return false
        val rounds = currentState.optInt(ITER).takeIf { it > 0 } ?: return false
        return MessageDigest.isEqual(expected, sealed(password, salt, rounds))
    }

    private fun sealed(password: String, salt: ByteArray, rounds: Int): ByteArray {
        val chars = Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(chars, salt, rounds, 256)
        try {
            val stretched = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                return seal(stretched)
            } finally {
                stretched.fill(0)
            }
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private fun failures(deviceId: String): Failures {
        val entry = state.optJSONObject(FAILS)?.optJSONObject(deviceId) ?: return Failures(0, 0)
        return Failures(entry.optInt("n").coerceIn(0, MAX_FAILURES), entry.optLong("until"))
    }

    private fun setFailures(deviceId: String, failures: Failures?) {
        if (failures == null && state.optJSONObject(FAILS)?.has(deviceId) != true) return
        val next = JSONObject(state.toString())
        val all = next.optJSONObject(FAILS) ?: JSONObject()
        if (failures == null) all.remove(deviceId)
        else all.put(deviceId, JSONObject().put("n", failures.count).put("until", failures.untilMs))
        save(next.put(FAILS, all))
    }

    // A clock moved back cannot stretch a wait past the longest one.
    private fun waitMs(failures: Failures): Long = (failures.untilMs - wallClock()).coerceIn(0, MAX_DELAY_MS)

    private fun save(next: JSONObject) {
        write(next.toString())
        state = next
        _isSet.value = next.has(MAC) || next.optBoolean(OPEN)
        _open.value = next.optBoolean(OPEN)
    }

    /** Why a new password can't be used. */
    enum class Problem { LENGTH, SIMPLE }

    companion object {
        const val MIN_LENGTH = 6
        const val MAX_LENGTH = 64
        /** Wrong tries in a row before a device is removed. */
        const val MAX_FAILURES = 5
        const val GRANT_IDLE_MS = 30 * 60_000L
        const val ITERATIONS = 600_000
        private const val MAX_GRANTS_PER_DEVICE = 8
        private const val MAX_DELAY_MS = 10 * 60_000L
        private const val SALT = "salt"
        private const val ITER = "iter"
        private const val MAC = "mac"
        private const val NUMERIC = "numeric"
        private const val FAILS = "fails"
        private const val OPEN = "open"

        /** What is wrong with [password] as a new access password, or null when it can be used. */
        fun problem(password: String): Problem? {
            if (password.codePointCount(0, password.length) > MAX_LENGTH) return Problem.LENGTH
            val normalized = Normalizer.normalize(password, Normalizer.Form.NFC)
            val length = normalized.codePointCount(0, normalized.length)
            if (length !in MIN_LENGTH..MAX_LENGTH || normalized.isBlank()) return Problem.LENGTH
            return if (isSimple(normalized.lowercase())) Problem.SIMPLE else null
        }

        /** Repeats, paired digits, runs like 123456 or fedcba, one keyboard row, or a password everyone tries first. */
        private fun isSimple(password: String): Boolean {
            val chars = password.codePoints().toArray()
            for (unit in 1..chars.size / 2) {
                if (chars.size % unit == 0 && chars.indices.all { chars[it] == chars[it % unit] }) return true
            }
            val steps = chars.toList().zipWithNext { a, b -> b - a }.toSet()
            if (steps == setOf(1) || steps == setOf(-1)) return true
            val digitsOnly = chars.all { it in '0'.code..'9'.code }
            if (digitsOnly) {
                // Reject two-digit-only codes like 111222 / 112211 and paired runs like 112233.
                if (chars.toSet().size <= 2) return true
                if (chars.size % 2 == 0 && (0 until chars.size step 2).all { chars[it] == chars[it + 1] }) return true
            }
            if (KEYBOARD_RUNS.any { it.contains(password) || it.reversed().contains(password) }) return true
            return password in COMMON
        }

        private val KEYBOARD_RUNS = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
        private val COMMON = setOf(
            "password", "password1", "password123", "passw0rd", "iloveyou", "welcome", "welcome1", "admin123",
            "qwerty123", "qwer1234", "1q2w3e4r", "1q2w3e4r5t", "1qaz2wsx", "zaq12wsx", "q1w2e3r4", "a1b2c3d4",
            "abc123", "abc12345", "a123456", "a1234567", "aa123456", "qq123456", "woaini", "woaini1314",
            "520131", "5201314", "52013140", "131452", "131420", "13145200", "147258", "258369", "147852",
            "159753", "147258369", "123321", "123654", "654123", "102030", "123450",
            "123456789a", "12345678a", "1234qwer", "123qwe", "123abc", "abcd1234", "11223344", "12341234",
            "12344321", "87654321", "123454321", "11111111a",
            "monkey", "dragon", "letmein", "sunshine", "princess", "football", "baseball", "superman",
            "trustno1", "shadow", "master", "michael", "jennifer", "starwars", "whatever", "changeme",
        )

        /** The wait after the [count]th wrong try in a row. */
        fun delayAfter(count: Int): Long = when {
            count == 1 -> 10_000L
            count == 2 -> 30_000L
            count == 3 -> 2 * 60_000L
            else -> MAX_DELAY_MS
        }

        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun decode(text: String) = Base64.getUrlDecoder().decode(text)
        private fun hash(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
