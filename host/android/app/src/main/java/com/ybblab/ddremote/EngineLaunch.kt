// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

/**
 * Shell commands to start and supervise the detached remote-display engine,
 * run under a small supervisor that restarts it if it ends unexpectedly.
 */
object EngineLaunch {
    const val DIRECTORY = "/data/local/tmp/com.ybblab.ddremote"
    const val PROCESS_NAME = "ddremote_engine"
    private const val MAIN_CLASS = "com.ybblab.ddremote.engine.EngineMain"
    private const val LOG_ROTATE_BYTES = 262_144
    private const val RESTART_DELAY_SECONDS = 5

    fun startCommand(ownApk: String, appUid: Int, requireDevSettings: Boolean = true): String {
        require(appUid >= 10_000) { "invalid app uid" }
        val log = "$DIRECTORY/engine.log"
        val devCheck = if (requireDevSettings) {
            "[ \"\$(settings get global development_settings_enabled 2>/dev/null)\" != 0 ] || break; "
        } else ""
        val supervisor = "while :; do " +
            "app_process /system/bin --nice-name=$PROCESS_NAME $MAIN_CLASS $appUid; " +
            "rc=\$?; echo \"\$(date +%s) supervisor: engine exited rc=\$rc\"; " +
            "[ \$rc -eq 0 ] && break; " +
            "sleep $RESTART_DELAY_SECONDS; " +
            "[ -f \"\$CLASSPATH\" ] || break; " +
            devCheck +
            "done"
        return buildString {
            append("export CLASSPATH=${quote(ownApk)}; ")
            append("umask 077; mkdir -p $DIRECTORY && chmod 700 $DIRECTORY || exit 1; ")
            // A reinstall changes the app uid and the APK path, so an engine left from the previous install can
            // never hand its binder to this app, yet it still holds the lease and every engine started after it
            // exits at once ("supervisor: engine exited rc=0"). This runs only when the app has no engine, so
            // clearing the stragglers here cannot interrupt a working one.
            append("for p in \$(/system/bin/pidof $PROCESS_NAME); do kill -9 \$p 2>/dev/null; done; sleep 1; ")
            append("rm -f $DIRECTORY/engine.lock; ")
            append("export TMPDIR=$DIRECTORY/tmp HOME=$DIRECTORY; mkdir -p \"\$TMPDIR\"; ")
            append(": > $DIRECTORY/reoffer; ")
            append("[ \"\$(wc -c <$log 2>/dev/null || echo 0)\" -gt $LOG_ROTATE_BYTES ] && mv -f $log $log.1; ")
            append("(setsid sh -c ${quote(supervisor)} </dev/null >>$log 2>&1 &); ")
            append("i=0; while [ \$i -lt 30 ] && ! pidof $PROCESS_NAME >/dev/null; do sleep 0.1; i=\$((i+1)); done")
        }
    }

    fun reofferCommand(): String =
        "if [ -d $DIRECTORY ]; then : > $DIRECTORY/reoffer; fi"

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
