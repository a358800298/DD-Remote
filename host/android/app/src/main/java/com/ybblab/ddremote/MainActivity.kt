// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ybblab.ddremote.ui.*
import com.ybblab.ddremote.update.HostRelease
import com.ybblab.ddremote.update.HostUpdates
import com.ybblab.ddremote.ui.theme.RemoteTheme
import com.ybblab.ddremote.adb.AirModePairingManager.PairingInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The phone's own pages. A new install walks through the guided setup a step at a page: what the app is,
 * the one-time permission, reaching it from anywhere, and ready. After that the app opens
 * on its home page; every choice made in setup can be changed again from Settings.
 */
class MainActivity : ComponentActivity() {
    private val app get() = application as RemoteApp
    private val updates by lazy { HostUpdates(applicationContext) }
    private val controller get() = app.accessController

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginPairing()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No scrim behind the three-button navigation bar: each page paints its own background there.
        enableEdgeToEdge(navigationBarStyle = androidx.activity.SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        window.isNavigationBarContrastEnforced = false
        // An install set up before the guided setup existed has nothing left to set up.
        if (!app.setupDone && controller.isPaired && app.trust.listDevices().isNotEmpty()) app.setupDone = true
        // 免密 fork: this phone never has an access password, so the local network path is opened before anything
        // else runs. Setting a password in Settings still works and takes over again.
        if (Fork.NO_PASSWORD && !app.lock.isSet.value) app.lock.setOpen(true)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) { app.sessions.poll(); delay(POLL_MS) }
            }
        }
        setContent {
            RemoteTheme { androidx.compose.foundation.layout.Box(
                androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background),
            ) {
                var setupDone by rememberSaveable { mutableStateOf(app.setupDone) }
                // 0 is the welcome page, followed by the setup steps.
                var setupPage by rememberSaveable { mutableIntStateOf(0) }
                val passwordSet by app.lock.isSet.collectAsStateWithLifecycle()
                // 免密 fork: with no access password the wizard has no password step, so "connection" leads straight
                // to the notification step.
                val afterConnection = if (Fork.NO_PASSWORD) 4 else 3
                var stack by rememberSaveable { mutableStateOf(listOf<String>()) }
                val push = { route: String -> stack = stack + route }
                val pop = {
                    if (stack.lastOrNull() == "pairing-code") controller.cancelInAppPairing()
                    stack = stack.dropLast(1)
                }
                val finishSetup = { app.setupDone = true; setupDone = true; stack = emptyList() }
                val top = stack.lastOrNull()
                val updateState by updates.state.collectAsStateWithLifecycle()
                val autoUpdate by updates.autoCheck.collectAsStateWithLifecycle()
                var startupUpdate by androidx.compose.runtime.remember { mutableStateOf<HostRelease?>(null) }
                LaunchedEffect(setupDone, autoUpdate) {
                    if (setupDone && autoUpdate) updates.check(automatic = true)
                }
                LaunchedEffect(top, setupDone, autoUpdate, updateState.release) {
                    val release = updateState.release
                    if (top == null && setupDone && autoUpdate && release != null && !updates.wasAnnounced(release.version)) {
                        updates.markAnnounced(release.version)
                        startupUpdate = release
                    }
                }
                startupUpdate?.let { UpdateDialog(updates, it) { startupUpdate = null } }
                if (top != null) BackHandler(onBack = pop)
                else if (!setupDone && setupPage > 0) BackHandler { setupPage-- }

                val openDevice = { id: String -> push("device:$id") }
                val openUse = { id: String -> push("use:$id") }
                val accessPage: @androidx.compose.runtime.Composable (() -> Unit, Boolean) -> Unit = { onBack, inSetup ->
                    AccessContent(
                        controller, onPair = ::pair, onOpenPairingOptions = { push("pairing-options") },
                        onOpenWirelessDebugging = ::openWirelessDebugging, onOpenNetwork = { push("network-adb") },
                        engineRunning = app.sessions.engineRunning, onBack = onBack,
                        title = if (inSetup) "" else stringResource(R.string.ui_group_access),
                        doneLabel = stringResource(if (inSetup) R.string.ui_next else R.string.ui_done),
                        onDone = if (inSetup) ({ setupPage = 2 }) else pop,
                        setupStep = if (inSetup) 1 else null,
                        header = {
                            if (inSetup) StepHeader(
                                title = stringResource(R.string.ui_access_step_title),
                                description = stringResource(R.string.ui_access_step_desc),
                            )
                        },
                    )
                }
                when {
                    top == "pairing-options" -> if (!setupDone && setupPage == 1) {
                        SetupWirelessScreen(
                            controller, onBack = pop, onPair = ::pair,
                            onOpenWirelessDebugging = ::openWirelessDebugging,
                            onEnterPairingCode = { push("pairing-code") },
                            onNext = { pop(); setupPage = 2 },
                        )
                    } else PairingOptionsScreen(onBack = pop, onEnterPairingCode = { push("pairing-code") })
                    top == "pairing-code" -> PairingCodeScreen(controller, onBack = pop, onOpenWirelessDebugging = ::openPairingSettingsForInAppCode)
                    top == "network-adb" -> NetworkAdbScreen(controller, onBack = pop)
                    top == "apps" -> AppsScreen(app, onBack = pop)
                    top == "access" -> accessPage(pop, false)
                    top == "settings" -> SettingsScreen(
                        app,
                        onBack = pop,
                        onOpenAccess = { push("access") },
                        onOpenNetwork = { push("network") },
                        onOpenApps = { push("apps") },
                        onOpenPassword = { push("password") },
                        onOpenLanguage = { push("language") },
                        onOpenAbout = { push("about") },
                        availableVersion = updateState.release?.version,
                    )
                    top == "language" -> LanguageScreen(onBack = pop)
                    top == "network" -> NetworkScreen(app, onBack = pop)
                    top == "about" -> AboutScreen(
                        app, updates,
                        onBack = pop,
                        onOpenHelp = { push("help") },
                        onOpenPrivacy = { push("privacy-policy") },
                        onOpenLicenses = { push("licenses") },
                    )
                    top == "privacy-policy" -> PrivacyPolicyScreen(onBack = pop)
                    top == "licenses" -> LicensesScreen(onBack = pop)
                    top == "password" -> PasswordScreen(app, onBack = pop)
                    top == "devices" -> DevicesScreen(app, onBack = pop, onOpenDevice = openDevice, onAddDevice = { push("add") })
                    top?.startsWith("device:") == true -> DeviceDetailScreen(app, top.removePrefix("device:"), onBack = pop, onOpenLog = { push("log") })
                    top == "log" -> ConnectionLogScreen(app, onBack = pop, onOpenUse = openUse)
                    top?.startsWith("use:") == true -> SessionDetailScreen(app, top.removePrefix("use:"), onBack = pop)
                    top == "help" -> HelpScreen(app, onBack = pop, onOpenAccess = { push("access") }, onOpenNetwork = { push("network") })
                    top == "add" -> if (passwordSet) AddDeviceScreen(app, onBack = pop) else PasswordScreen(app, onBack = pop)
                    !setupDone -> when (setupPage) {
                        0 -> WelcomeScreen(onStart = { setupPage = 1 })
                        1 -> accessPage({ setupPage = 0 }, true)
                        2 -> ConnectionSetupScreen(app, onBack = { setupPage = 1 }, onNext = { setupPage = afterConnection })
                        3 -> PasswordScreen(app, setup = true, onBack = { setupPage = 2 }, onNext = { setupPage = 4 })
                        4 -> NotificationSetupScreen(onBack = { setupPage = afterConnection }, onNext = { setupPage = 5 })
                        else -> ReadyScreen(onBack = { setupPage = 4 }, onOpenApps = { push("apps") },
                            onDone = {
                                if (passwordSet) {
                                    finishSetup()
                                    if (NotificationGate.ready(app)) {
                                        // Finishing setup is the owner turning remote on, so the pairing that follows works right away.
                                        app.sessions.setEnabled(true)
                                        push("add")
                                    }
                                } else setupPage = afterConnection
                            })
                    }
                    else -> HomeScreen(app, onOpenSettings = { push("settings") }, onOpenDevices = { push("devices") },
                        onAddDevice = { push("add") }, onOpenDevice = openDevice, onOpenLog = { push("log") },
                        onOpenAccess = { push("access") }, onOpenPassword = { push("password") })
                }
            } }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.refresh()
    }

    private fun pair() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            beginPairing()
        }
    }

    private fun beginPairing() {
        if (controller.startPairing(PairingInput.NOTIFICATION)) openWirelessDebugging()
    }

    private fun openWirelessDebugging() {
        controller.preparePairingSettings()
        openDeveloperOptions(this)
    }

    private fun openPairingSettingsForInAppCode() {
        if (controller.startPairing(PairingInput.APP)) {
            controller.preparePairingSettings()
            openDeveloperOptions(this, adjacent = isInMultiWindowMode)
        }
    }

    private companion object {
        const val POLL_MS = 1_000L
    }
}
