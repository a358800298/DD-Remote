// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ybblab.ddremote.Fork
import com.ybblab.ddremote.NotificationGate
import com.ybblab.ddremote.R
import com.ybblab.ddremote.RemoteApp
import com.ybblab.ddremote.RemoteService
import com.ybblab.ddremote.Sessions
import com.ybblab.ddremote.tailnet.TailnetState
import com.ybblab.ddremote.tailnet.TailcatInvitations
import com.ybblab.ddremote.ui.icons.RemoteIcons
import com.ybblab.ddremote.ui.theme.AppShapes
import com.ybblab.ddremote.ui.theme.Ink
import com.ybblab.ddremote.ui.theme.LiveBorder
import com.ybblab.ddremote.ui.theme.LiveEnd
import com.ybblab.ddremote.ui.theme.LiveGlow
import com.ybblab.ddremote.ui.theme.LiveGlowBlue
import com.ybblab.ddremote.ui.theme.LiveStart
import com.ybblab.ddremote.ui.theme.StatusWarning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Home screen after setup: an explicit owner-controlled master switch with live runtime duration,
 * instant viewer controls, quick access to pairing & timeline logs, and trusted devices.
 */
@Composable
fun HomeScreen(app: RemoteApp, onOpenSettings: () -> Unit, onAddDevice: () -> Unit, onOpenDevices: () -> Unit,
               onOpenDevice: (String) -> Unit, onOpenLog: () -> Unit, onOpenAccess: () -> Unit, onOpenPassword: () -> Unit) {
    val context = LocalContext.current
    val snapshot by app.sessions.snapshot.collectAsStateWithLifecycle()
    val remoteEnabled by app.sessions.enabled.collectAsStateWithLifecycle()
    val tailnet by app.tailnet.state.collectAsStateWithLifecycle()
    val starting by app.sessions.starting.collectAsStateWithLifecycle()
    val access by app.accessController.state.collectAsStateWithLifecycle()
    val engineRunning by app.sessions.engineRunning.collectAsStateWithLifecycle()
    val trustVersion by app.trust.version.collectAsStateWithLifecycle()
    val logVersion by app.connectionLog.version.collectAsStateWithLifecycle()
    val problem by app.sessions.problem.collectAsStateWithLifecycle()
    val running = remoteEnabled && snapshot.state == RemoteService.State.RUNNING
    val online = rememberOnline()
    val devices = remember(trustVersion, snapshot.viewers.size) { app.trust.listDevices() }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        app.sessions.retry()
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(running, snapshot.startedAtMs) {
        if (running && snapshot.startedAtMs > 0L) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    val elapsedMs = if (running && snapshot.startedAtMs > 0L) (nowMs - snapshot.startedAtMs).coerceAtLeast(0L) else 0L

    val toggleRemote: (Boolean) -> Unit = { on ->
        app.sessions.setEnabled(on)
        if (on && NotificationGate.needsPermission(context)) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val fixNotifications: () -> Unit = {
        if (NotificationGate.needsPermission(context)) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        else runCatching { context.startActivity(NotificationGate.settingsIntent(context)) }
    }

    val zone = java.time.ZoneId.systemDefault()
    val today = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
    val todayUses by produceState(0, today, logVersion) {
        value = withContext(Dispatchers.IO) { runCatching { app.connectionLog.useCountSince(today) }.getOrDefault(0) }
    }
    val name = phoneName(context, tailnet)
    val locked by app.lock.isSet.collectAsStateWithLifecycle()

    androidx.compose.material3.Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp, top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge,
                    color = Ink.primary, modifier = Modifier.weight(1f))
                Surface(
                    onClick = onOpenSettings,
                    shape = CircleShape,
                    color = Ink.fill,
                    modifier = Modifier.size(34.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(RemoteIcons.Sliders, stringResource(R.string.ui_settings), tint = Ink.primary, modifier = Modifier.size(16.dp))
                    }
                }
            }

            when {
                !locked -> Card {
                    SettingRow(RemoteIcons.Lock, stringResource(R.string.ui_password_new_title), onClick = onOpenPassword) { Chevron() }
                    Box(Modifier.padding(bottom = 12.dp)) { GroupFooter(stringResource(R.string.ui_password_required_home)) }
                }
                !remoteEnabled -> OffCard(
                    name = name,
                    onTurnOn = { toggleRemote(true) },
                    onCopyName = { copy(context, name, R.string.ui_copied) },
                )
                running -> LiveCard(
                    viewers = snapshot.viewers.map { viewer ->
                        val device = devices.firstOrNull { it.id == viewer.deviceId }
                        LiveViewer(device?.let { deviceLabel(it.name, it.model) } ?: viewer.name, deviceIcon(device?.platform.orEmpty()),
                            viewer.app, viewer.appPackage,
                            onOpen = { onOpenDevice(viewer.deviceId) }, onDisconnect = { app.sessions.disconnect(viewer.session) })
                    },
                    elapsedMs = elapsedMs,
                    online = online,
                    name = name,
                    model = Build.MODEL,
                    onTurnOff = { toggleRemote(false) },
                    onCopyName = { copy(context, name, R.string.ui_copied) },
                )
                else -> StatusCard(
                    pending = when {
                        problem == Sessions.StartProblem.NOTIFICATIONS -> Pending.NOTIFICATIONS
                        problem == Sessions.StartProblem.NEEDS_ACCESS || (!starting && !access.ready && !engineRunning) -> Pending.NEEDS_ACCESS
                        problem != null -> Pending.FAILED
                        else -> Pending.STARTING
                    },
                    name = name,
                    onTurnOff = { toggleRemote(false) },
                    onOpenAccess = onOpenAccess,
                    onRetry = app.sessions::retry,
                    onFixNotifications = fixNotifications,
                    onCopyName = { copy(context, name, R.string.ui_copied) },
                )
            }

            // Two everyday doors, side by side: matched height, compact icon tile, title and optional today's count.
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                QuickTile(RemoteIcons.Add, stringResource(R.string.ui_add_device), null, Modifier.weight(1f).fillMaxHeight(), onAddDevice)
                QuickTile(RemoteIcons.History, stringResource(R.string.ui_log_title),
                    if (todayUses > 0) stringResource(R.string.ui_log_today, todayUses) else null, Modifier.weight(1f).fillMaxHeight(), onOpenLog)
            }

            if (devices.isNotEmpty()) {
                GroupTitle(stringResource(R.string.ui_home_devices), Modifier.padding(top = 24.dp)) {
                    if (devices.size > HOME_DEVICES) ActionText(stringResource(R.string.ui_devices_all, devices.size), onClick = onOpenDevices)
                }
                Card {
                    devices.take(HOME_DEVICES).forEachIndexed { i, device ->
                        if (i > 0) InsetDivider()
                        val active = snapshot.viewers.any { it.deviceId == device.id }
                        ListRow(
                            title = deviceLabel(device.name, device.model),
                            subtitle = if (active) stringResource(R.string.ui_in_use_now) else lastSeen(device.lastSeenAtMs),
                            subtitleColor = if (active) Ink.live else Ink.secondary,
                            leading = { IconTile(deviceIcon(device.platform)) },
                            onClick = { onOpenDevice(device.id) },
                        ) {
                            Chevron()
                        }
                    }
                }
            }
            Spacer(Modifier.padding(bottom = 32.dp))
        }
    }
}

private const val HOME_DEVICES = 4

private class LiveViewer(val name: String, val icon: ImageVector, val app: String?, val appPackage: String?,
                         val onOpen: () -> Unit, val onDisconnect: () -> Unit)

private fun formatElapsedTimer(ms: Long): String {
    val total = (ms / 1_000L).coerceAtLeast(0L)
    val h = total / 3600L
    val m = (total % 3600L) / 60L
    val s = total % 60L
    return "%02d:%02d:%02d".format(h, m, s)
}

/** Remote is explicitly turned off: zero open ports, zero background tunnel, calm neutral state card. */
@Composable
private fun OffCard(name: String, onTurnOn: () -> Unit, onCopyName: () -> Unit) {
    Card(Modifier.padding(top = 10.dp), contentPadding = PaddingValues(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                StatusPill(stringResource(R.string.ui_remote_off_badge), Ink.secondary, showDot = false)
                Spacer(Modifier.weight(1f))
                RemoteSwitch(checked = false, onCheckedChange = { if (it) onTurnOn() })
            }
            Text(
                stringResource(R.string.ui_remote_off_title),
                style = MaterialTheme.typography.titleLarge,
                color = Ink.primary,
                modifier = Modifier.padding(top = 16.dp),
            )
            Text(
                stringResource(R.string.ui_remote_off_desc),
                style = MaterialTheme.typography.bodySmall,
                color = Ink.secondary,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(
                Modifier.padding(top = 12.dp).clip(AppShapes.Small).clickable(onClick = onCopyName).padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    name,
                    style = MaterialTheme.typography.labelMedium,
                    color = Ink.tertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(5.dp))
                Icon(RemoteIcons.Lock, stringResource(R.string.ui_password_on_home), tint = Ink.tertiary, modifier = Modifier.size(12.dp))
            }
    }
}

/**
 * Remote is on: a light, airy ambient card with emerald-sky luminance, live elapsed session duration,
 * explicit master switch, and active viewer controls.
 */
@Composable
private fun LiveCard(
    viewers: List<LiveViewer>,
    elapsedMs: Long,
    online: Boolean,
    name: String,
    model: String,
    onTurnOff: () -> Unit,
    onCopyName: () -> Unit,
) {
    val offline = !online && viewers.isEmpty()
    val brush = Brush.linearGradient(listOf(LiveStart, LiveEnd))
    val border = LiveBorder
    val glowPrimary = LiveGlow
    val glowSecondary = LiveGlowBlue
    val line = MaterialTheme.colorScheme.outlineVariant
    val pillTint = if (offline) StatusWarning else Ink.live
    val pillBg = if (offline) StatusWarning.copy(alpha = 0.12f) else Ink.liveSoft

    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .then(
                Modifier.shadow(
                    elevation = 2.dp,
                    shape = AppShapes.Card,
                    ambientColor = Color(0x14101828),
                    spotColor = Color(0x12101828),
                )
            )
            .clip(AppShapes.Card)
            .background(brush)
            .border(0.5.dp, border, AppShapes.Card)
            .drawBehind {
                drawCircle(
                    Brush.radialGradient(listOf(glowPrimary, Color.Transparent), center = Offset(size.width * 0.92f, 0f), radius = size.width * 0.72f),
                    radius = size.width * 0.72f,
                    center = Offset(size.width * 0.92f, 0f),
                )
                drawCircle(
                    Brush.radialGradient(listOf(glowSecondary, Color.Transparent), center = Offset(size.width * 0.2f, size.height), radius = size.width * 0.65f),
                    radius = size.width * 0.65f,
                    center = Offset(size.width * 0.2f, size.height),
                )
            }
    ) {
        Column {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        text = stringResource(if (offline) R.string.ui_live_offline else R.string.ui_live_badge),
                        color = pillTint,
                        background = pillBg,
                        pulsing = !offline,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(R.string.ui_running_for, formatElapsedTimer(elapsedMs)),
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        color = Ink.secondary,
                        maxLines = 1,
                    )
                    Spacer(Modifier.weight(1f))
                    RemoteSwitch(checked = true, onCheckedChange = { if (!it) onTurnOff() })
                }

                Text(
                    when {
                        offline -> stringResource(R.string.ui_live_offline)
                        viewers.isEmpty() -> stringResource(R.string.ui_live_waiting)
                        viewers.size == 1 -> stringResource(R.string.ui_live_one, viewers[0].name)
                        else -> stringResource(R.string.ui_live_many, viewers.size)
                    },
                    style = MaterialTheme.typography.titleLarge,
                    color = Ink.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 16.dp),
                )
                if (offline) Text(
                    stringResource(R.string.ui_live_offline_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = Ink.secondary,
                    modifier = Modifier.padding(top = 4.dp),
                ) else Row(
                    Modifier.padding(top = 6.dp).clip(AppShapes.Small).clickable(onClick = onCopyName).padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.ui_live_android_device, deviceLabel(name, model)),
                        style = MaterialTheme.typography.bodySmall,
                        color = Ink.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(5.dp))
                    Icon(RemoteIcons.Lock, stringResource(R.string.ui_password_on_home), tint = Ink.secondary, modifier = Modifier.size(13.dp))
                }
                viewers.singleOrNull()?.let { viewer ->
                    LiveViewerRow(viewer, showDevice = false)
                }
            }
            if (viewers.size > 1) viewers.forEach { viewer ->
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(0.5.dp).background(line))
                LiveViewerRow(viewer, showDevice = true, modifier = Modifier.padding(horizontal = 16.dp))
            }
        }
    }
}

@Composable
private fun LiveViewerRow(viewer: LiveViewer, showDevice: Boolean, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().clickable(onClick = viewer.onOpen).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (showDevice) {
            IconTile(viewer.icon)
            Spacer(Modifier.width(11.dp))
        }
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            if (showDevice) Text(viewer.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                color = Ink.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            viewer.app?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Ink.primary) }
            viewer.appPackage?.takeIf { it != viewer.app }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = Ink.secondary)
            }
        }
        DisconnectPill(Ink.fill, Ink.primary, viewer.onDisconnect)
    }
}

@Composable
private fun DisconnectPill(fill: Color, fg: Color, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = fill, contentColor = fg) {
        Text(
            stringResource(R.string.ui_disconnect),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

private enum class Pending { STARTING, NEEDS_ACCESS, FAILED, NOTIFICATIONS }

/**
 * Remote is enabled but not live yet: starting up, waiting for runtime access, or needs retry.
 * Keeps the master switch right in the top corner so the owner can turn it off at any moment.
 */
@Composable
private fun StatusCard(
    pending: Pending,
    name: String,
    onTurnOff: () -> Unit,
    onOpenAccess: () -> Unit,
    onRetry: () -> Unit,
    onFixNotifications: () -> Unit,
    onCopyName: () -> Unit,
) {
    Card(Modifier.padding(top = 10.dp), contentPadding = PaddingValues(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                    if (pending == Pending.STARTING) CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = Ink.secondary)
                    else Box(Modifier.size(6.dp).background(StatusWarning, CircleShape))
                }
                Text(
                    name,
                    style = MaterialTheme.typography.bodySmall,
                    color = Ink.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 8.dp).weight(1f).clickable(onClick = onCopyName),
                )
                Icon(RemoteIcons.Lock, stringResource(R.string.ui_password_on_home), tint = Ink.secondary,
                    modifier = Modifier.padding(end = 10.dp).size(13.dp))
                RemoteSwitch(checked = true, onCheckedChange = { if (!it) onTurnOff() })
            }
            val (title, desc) = when (pending) {
                Pending.STARTING -> R.string.ui_state_starting to null
                Pending.NEEDS_ACCESS -> R.string.ui_state_needs_access to R.string.ui_state_needs_access_desc
                Pending.FAILED -> R.string.ui_state_failed to R.string.ui_state_failed_desc
                Pending.NOTIFICATIONS -> R.string.ui_state_notifications to R.string.ui_state_notifications_desc
            }
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge, color = Ink.primary, modifier = Modifier.padding(top = 16.dp))
            if (desc != null) Text(stringResource(desc), style = MaterialTheme.typography.bodySmall, color = Ink.secondary,
                modifier = Modifier.padding(top = 4.dp))
            val action = when (pending) {
                Pending.STARTING -> null
                Pending.NEEDS_ACCESS -> R.string.ui_fix to onOpenAccess
                Pending.FAILED -> R.string.ui_retry to onRetry
                Pending.NOTIFICATIONS -> R.string.ui_state_notifications_fix to onFixNotifications
            }
            if (action != null) PrimaryActionButton(
                text = stringResource(action.first),
                modifier = Modifier.padding(top = 16.dp),
                onClick = action.second,
            )
    }
}

/** Whether the phone has a network at all; without one no device can reach it. */
@Composable
private fun rememberOnline(): Boolean {
    val context = LocalContext.current
    val connectivity = remember { context.getSystemService(android.net.ConnectivityManager::class.java) }
    var online by remember { mutableStateOf(connectivity.activeNetwork != null) }
    DisposableEffect(connectivity) {
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { online = true }
            override fun onLost(network: android.net.Network) { online = false }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        onDispose { connectivity.unregisterNetworkCallback(callback) }
    }
    return online
}

/** A compact door to an everyday page: icon tile, title, and optional quiet subtitle. */
@Composable
private fun QuickTile(icon: ImageVector, title: String, value: String?, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = AppShapes.Card,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, Ink.cardBorder),
        modifier = modifier.then(
            Modifier.shadow(
                elevation = 2.dp,
                shape = AppShapes.Card,
                ambientColor = Color(0x14101828),
                spotColor = Color(0x12101828),
            )
        ),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTile(icon)
            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = Ink.primary, maxLines = 1)
                if (value != null) Text(value, style = MaterialTheme.typography.labelMedium, color = Ink.secondary, maxLines = 1,
                    modifier = Modifier.padding(top = 1.dp))
            }
        }
    }
}

private enum class PairingView(val title: Int) {
    LAN(R.string.lan_title), TAILCAT(R.string.accountless_title), TAILSCALE(R.string.ui_setup_tailscale_title)
}

/** Select a connection method before verifying the owner and preparing its pairing invitation. */
@Composable
fun AddDeviceScreen(app: RemoteApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val lan by app.lan.state.collectAsStateWithLifecycle()
    val tailnet by app.tailnet.state.collectAsStateWithLifecycle()
    val snapshot by app.sessions.snapshot.collectAsStateWithLifecycle()
    val remoteEnabled by app.sessions.enabled.collectAsStateWithLifecycle()
    val trustVersion by app.trust.version.collectAsStateWithLifecycle()
    val problem by app.sessions.problem.collectAsStateWithLifecycle()
    val running = remoteEnabled && snapshot.state == RemoteService.State.RUNNING
    val checkTitle = stringResource(R.string.ui_owner_check_pair)

    var pairingView by remember { mutableStateOf<PairingView?>(null) }
    var renewal by remember { mutableIntStateOf(0) }
    var requestedLan by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf(false) }
    var needsScreenLock by remember { mutableStateOf(false) }
    var invitation by remember { mutableStateOf<Sessions.Invitation?>(null) }
    var knownDevices by remember { mutableStateOf(emptySet<String>()) }
    fun promptOwner(onConfirmed: () -> Unit) {
        if (!Fork.NO_OWNER_CHECK && context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) {
            app.trust.cancelPairingCode()
            verified = false
            invitation = null
            needsScreenLock = true
        } else confirmOwner(context, checkTitle, onConfirmed = onConfirmed)
    }
    suspend fun issueInvitation() {
        knownDevices = app.trust.listDevices().map { it.id }.toSet()
        invitation = app.sessions.invite()
        if (invitation == null) {
            verified = false
            needsScreenLock = true
        }
    }
    val view = pairingView
    val address = when (view) {
        PairingView.LAN -> lan.address
        PairingView.TAILSCALE -> tailnet.address.takeIf { tailnet.status == TailnetState.Status.RUNNING }
        else -> null
    }
    LaunchedEffect(view) {
        if (view != null && !verified) promptOwner { if (pairingView == view) verified = true }
    }
    DisposableEffect(Unit) {
        onDispose {
            app.trust.cancelPairingCode()
            app.accountless.cancelPairingInvitation(keepReceipt = true)
        }
    }
    LaunchedEffect(verified, running, view, address, renewal) {
        if (verified && running && address != null) issueInvitation()
        else if (invitation != null) {
            app.trust.cancelPairingCode()
            invitation = null
        }
    }
    fun backFromInvite() {
        app.trust.cancelPairingCode()
        app.accountless.cancelPairingInvitation(keepReceipt = true)
        invitation = null
        pairingView = null
    }
    if (needsScreenLock) {
        ConfirmDialog(
            stringResource(R.string.ui_password_screen_lock), stringResource(R.string.ui_pair_screen_lock_desc),
            stringResource(R.string.ui_open_settings),
            onConfirm = {
                needsScreenLock = false
                context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            },
            onDismiss = { needsScreenLock = false },
        )
    }
    val added = remember(trustVersion, knownDevices, invitation) {
        app.trust.listDevices().firstOrNull { invitation != null && it.id !in knownDevices }
    }
    BackHandler(pairingView != null && added == null) { backFromInvite() }
    val title = view?.title ?: R.string.ui_add_device
    SubScreen(stringResource(title), onBack = {
        if (pairingView != null && added == null) backFromInvite() else onBack()
    }, bottomBar = {
        if (added != null) BottomAction(stringResource(R.string.ui_done), onClick = onBack)
    }) { padding ->
        val scroll = key(view) { rememberScrollState() }
        Column(Modifier.padding(padding).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (view == null) {
                Card {
                    ListRow(stringResource(R.string.lan_title), stringResource(R.string.ui_pair_lan_desc),
                        leading = { IconTile(RemoteIcons.Wifi) }, minHeight = 64.dp,
                        onClick = { pairingView = PairingView.LAN }) { Chevron() }
                }
                GroupTitle(stringResource(R.string.ui_network_cross_group), Modifier.padding(top = 22.dp))
                Card {
                    ListRow(stringResource(R.string.accountless_title), stringResource(R.string.ui_pair_tailcat_desc),
                        leading = { IconTile(RemoteIcons.Link) }, minHeight = 64.dp,
                        onClick = { pairingView = PairingView.TAILCAT }) { Chevron() }
                }
                Spacer(Modifier.height(10.dp))
                Card {
                    ListRow(stringResource(R.string.ui_setup_tailscale_title), stringResource(R.string.ui_pair_account_desc),
                        leading = { IconTile(RemoteIcons.Globe) }, minHeight = 64.dp,
                        onClick = { pairingView = PairingView.TAILSCALE }) { Chevron() }
                }
                return@Column
            }
            if (!verified) {
                Card(Modifier.padding(top = 12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(44.dp).background(Ink.fill, CircleShape), contentAlignment = Alignment.Center) {
                            Icon(RemoteIcons.Lock, null, tint = Ink.primary, modifier = Modifier.size(20.dp))
                        }
                        Text(
                            stringResource(R.string.ui_pair_verify_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = Ink.primary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                        Text(
                            stringResource(R.string.ui_pair_verify_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = Ink.secondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        PrimaryActionButton(
                            text = stringResource(R.string.ui_pair_verify_action),
                            modifier = Modifier.padding(top = 16.dp),
                            onClick = { promptOwner { if (pairingView == view) verified = true } },
                        )
                    }
                }
                return@Column
            }
            if (added != null) {
                Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(RemoteIcons.CheckCircle, null, tint = Ink.live, modifier = Modifier.size(48.dp))
                    Text(stringResource(R.string.ui_added_title, added.name), style = MaterialTheme.typography.titleLarge,
                        color = Ink.primary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 16.dp))
                    Text(stringResource(R.string.ui_added_desc), style = MaterialTheme.typography.bodyMedium, color = Ink.secondary,
                        textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
                }
                return@Column
            }
            if (!remoteEnabled) {
                Card(Modifier.padding(top = 12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            stringResource(R.string.ui_add_remote_off),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Ink.secondary,
                            textAlign = TextAlign.Center,
                        )
                        PrimaryActionButton(
                            text = stringResource(R.string.ui_turn_on_now),
                            modifier = Modifier.padding(top = 16.dp),
                            onClick = { app.sessions.setEnabled(true) },
                        )
                    }
                }
                return@Column
            }
            if (!running) {
                Card(Modifier.padding(top = 12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (problem == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Ink.primary)
                        Text(stringResource(if (problem == null) R.string.ui_add_needs_on else R.string.ui_add_not_on), style = MaterialTheme.typography.bodyMedium,
                            color = Ink.secondary, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp))
                    }
                }
                return@Column
            }
            if (view == PairingView.TAILCAT) {
                TailcatInviteContent(app, onBack)
                return@Column
            }
            if (address == null) {
                if (view == PairingView.LAN) {
                    LocalPairingPrompt(lan.enabled || requestedLan, lan.enabled) {
                        requestedLan = true
                        app.lan.setEnabled(true)
                    }
                } else {
                    GroupFooter(stringResource(R.string.ui_pair_account_sign_in))
                }
                return@Column
            }
            val current = invitation ?: return@Column
            var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(current) {
                while (true) {
                    now = System.currentTimeMillis()
                    delay(1_000)
                }
            }
            val left = ((current.expiresAtMs - now) / 1000).coerceAtLeast(0)
            val newCode: () -> Unit = {
                promptOwner { if (pairingView == view) renewal++ }
            }
            val qrAvailable = view == PairingView.LAN && current.fingerprint.isNotEmpty()
            var showCode by remember(view) { mutableStateOf(false) }
            if (qrAvailable) PairingFormat(showCode, { showCode = it })
            if (showCode || !qrAvailable) {
                PairingCodeCard(current, left, newCode)
            } else {
                PairingQrCard(current, address, left, newCode)
            }
            if (left > 0) {
                Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 16.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = Ink.secondary)
                    Text(stringResource(R.string.ui_add_waiting), style = MaterialTheme.typography.bodySmall, color = Ink.secondary,
                        modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun PairingFormat(showCode: Boolean, onSelect: (Boolean) -> Unit, codeLabel: Int = R.string.ui_pair_show_code) {
    Segmented(
        options = listOf(stringResource(R.string.ui_pair_show_qr), stringResource(codeLabel)),
        selected = if (showCode) 1 else 0,
        onSelect = { onSelect(it == 1) },
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
    )
}

@Composable
private fun TailcatInviteContent(app: RemoteApp, onDone: () -> Unit) {
    val context = LocalContext.current
    val tailcat by app.accountless.state.collectAsStateWithLifecycle()
    val invite by app.accountless.invitations.view.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var showCode by remember { mutableStateOf(false) }
    fun createInvitation() {
        showCode = false
        scope.launch {
            val pin = withContext(Dispatchers.IO) {
                runCatching { com.ybblab.ddremote.TlsIdentity.publicKeySha256(context) }.getOrDefault("")
            }
            app.accountless.startPairingInvitation(pin)
        }
    }
    if (tailcat.status != TailnetState.Status.RUNNING && invite.phase != TailcatInvitations.Phase.COMPLETE) {
        TailcatConnectionSetting(app)
        GroupFooter(stringResource(R.string.ui_pair_tailcat_wait))
        return
    }
    if (invite.phase == TailcatInvitations.Phase.READY) {
        PairingFormat(showCode, { showCode = it }, codeLabel = R.string.ui_pair_tailcat_code)
    }
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (invite.phase) {
                TailcatInvitations.Phase.IDLE, TailcatInvitations.Phase.UNAVAILABLE -> {
                    val description = if (invite.phase == TailcatInvitations.Phase.UNAVAILABLE)
                        R.string.ui_pair_tailcat_failed else R.string.ui_pair_tailcat_invite_help
                    Text(stringResource(description), style = MaterialTheme.typography.bodySmall,
                        color = Ink.secondary, textAlign = TextAlign.Center)
                    PrimaryActionButton(stringResource(R.string.ui_pair_tailcat_create), onClick = ::createInvitation)
                }
                TailcatInvitations.Phase.STARTING -> {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.ui_pair_tailcat_preparing), style = MaterialTheme.typography.bodySmall,
                        color = Ink.secondary)
                }
                TailcatInvitations.Phase.READY -> {
                    val help = if (showCode) R.string.ui_pair_tailcat_code_help else R.string.ui_pair_tailcat_qr_help
                    Text(stringResource(help), style = MaterialTheme.typography.bodySmall, color = Ink.secondary,
                        textAlign = TextAlign.Center)
                    if (showCode) {
                        Text(invite.invitation, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = Ink.secondary)
                        PrimaryActionButton(stringResource(R.string.ui_pair_tailcat_copy), onClick = {
                            copy(context, invite.invitation, R.string.ui_copied, sensitive = true)
                        })
                    } else {
                        val qr = remember(invite.invitation) { generateQrBitmap(invite.invitation).asImageBitmap() }
                        Image(qr, contentDescription = stringResource(R.string.ui_pair_show_qr), modifier = Modifier.size(216.dp))
                    }
                    ActionText(stringResource(R.string.ui_pair_tailcat_cancel), onClick = { app.accountless.cancelPairingInvitation() })
                }
                TailcatInvitations.Phase.PENDING, TailcatInvitations.Phase.APPROVED -> {
                    Text(invite.controller.ifBlank { stringResource(R.string.ui_pair_tailcat_controller) },
                        style = MaterialTheme.typography.titleMedium, color = Ink.primary)
                    Text(invite.verification, style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                        color = Ink.primary)
                    if (invite.phase == TailcatInvitations.Phase.PENDING) {
                        Text(stringResource(R.string.ui_pair_tailcat_verify), style = MaterialTheme.typography.bodySmall,
                            color = Ink.secondary, textAlign = TextAlign.Center)
                        PrimaryActionButton(stringResource(R.string.ui_pair_tailcat_approve), onClick = {
                            app.accountless.invitations.approve(invite.requestId)
                        })
                    } else {
                        Text(stringResource(R.string.ui_pair_tailcat_approved), style = MaterialTheme.typography.bodySmall,
                            color = Ink.secondary)
                    }
                    SecondaryButton(stringResource(R.string.ui_pair_tailcat_cancel), onClick = { app.accountless.cancelPairingInvitation() })
                }
                TailcatInvitations.Phase.COMPLETE -> {
                    Text(stringResource(R.string.ui_pair_tailcat_complete), style = MaterialTheme.typography.titleMedium,
                        color = Ink.primary)
                    PrimaryActionButton(stringResource(R.string.ui_done), onClick = onDone)
                    SecondaryButton(stringResource(R.string.ui_pair_tailcat_create), onClick = ::createInvitation)
                }
            }
        }
    }
}

@Composable
private fun LocalPairingPrompt(checkNetwork: Boolean, enabled: Boolean, onEnable: () -> Unit) {
    Card {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(if (checkNetwork) R.string.ui_lan_pair_network else R.string.ui_lan_pair_hint),
                style = MaterialTheme.typography.bodySmall, color = Ink.secondary)
            if (!enabled) SecondaryButton(stringResource(R.string.ui_lan_pair_enable), onClick = onEnable)
        }
    }
}

@Composable
private fun PairingInviteTime(left: Long, onRefresh: () -> Unit) {
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (left > 0) stringResource(R.string.ui_code_left, left / 60, left % 60) else stringResource(R.string.ui_code_expired),
            style = MaterialTheme.typography.bodySmall, color = if (left > 0) Ink.secondary else StatusWarning)
        ActionText(stringResource(R.string.ui_new_code), onClick = onRefresh)
    }
}

@Composable
private fun PairingQrCard(invitation: Sessions.Invitation, address: String, left: Long, onRefresh: () -> Unit) {
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.ui_pair_qr_instruction), style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, color = Ink.secondary)
            if (left > 0) {
                val bitmap = remember(address, invitation) {
                    generateQrBitmap("ddremote://lan?v=1&ip=$address&key=${invitation.fingerprint}&code=${invitation.code}")
                        .asImageBitmap()
                }
                Image(bitmap, contentDescription = stringResource(R.string.ui_pair_show_qr),
                    modifier = Modifier.padding(top = 12.dp).size(216.dp))
            }
            PairingInviteTime(left, onRefresh)
        }
    }
}

@Composable
private fun PairingCodeCard(invitation: Sessions.Invitation, left: Long, onRefresh: () -> Unit) {
    val context = LocalContext.current
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.ui_code_label), style = MaterialTheme.typography.labelMedium, color = Ink.secondary)
            if (left > 0) {
                CodeDigits(invitation.code, modifier = Modifier.widthIn(max = 320.dp).fillMaxWidth().padding(top = 10.dp))
                ActionText(stringResource(R.string.ui_copy_code), onClick = {
                    copy(context, invitation.code, R.string.ui_code_copied, sensitive = true)
                })
            }
            PairingInviteTime(left, onRefresh)
            if (left > 0 && invitation.keyCode.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                SettingDivider()
                Text(stringResource(R.string.ui_key_verify_code), style = MaterialTheme.typography.labelMedium,
                    color = Ink.secondary, modifier = Modifier.padding(top = 14.dp))
                Text(invitation.keyCode, style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                    color = Ink.primary, modifier = Modifier.padding(top = 4.dp).clickable {
                        copy(context, invitation.keyCode, R.string.ui_copied, sensitive = true)
                    })
            }
        }
    }
    GroupFooter(stringResource(R.string.ui_pair_code_instruction))
}

/** The code as six crisp digits, evenly spaced, easy to read out and type. */
@Composable
private fun CodeDigits(code: String, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        code.forEach { digit ->
            Box(Modifier.weight(1f).height(50.dp).background(Ink.fill, AppShapes.Control),
                contentAlignment = Alignment.Center) {
                Text(digit.toString(), style = MaterialTheme.typography.headlineLarge.copy(fontSize = 23.sp),
                    color = Ink.primary)
            }
        }
    }
}
