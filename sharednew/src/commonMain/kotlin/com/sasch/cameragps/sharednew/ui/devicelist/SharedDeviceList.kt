package com.sasch.cameragps.sharednew.ui.devicelist

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import cameragps.sharednew.generated.resources.Res
import cameragps.sharednew.generated.resources.android_12_requires_keep_alive
import cameragps.sharednew.generated.resources.ble_capture_failed
import cameragps.sharednew.generated.resources.ble_exposure_completed
import cameragps.sharednew.generated.resources.ble_exposure_uncertain
import cameragps.sharednew.generated.resources.bulb_title
import cameragps.sharednew.generated.resources.camera_24px
import cameragps.sharednew.generated.resources.cancel
import cameragps.sharednew.generated.resources.capture_focus_unconfirmed
import cameragps.sharednew.generated.resources.capture_focusing
import cameragps.sharednew.generated.resources.connected
import cameragps.sharednew.generated.resources.delete
import cameragps.sharednew.generated.resources.delete_24px
import cameragps.sharednew.generated.resources.delete_device
import cameragps.sharednew.generated.resources.delete_device_confirmation
import cameragps.sharednew.generated.resources.enable_pairing_mode_continue
import cameragps.sharednew.generated.resources.enable_pairing_mode_message
import cameragps.sharednew.generated.resources.enable_pairing_mode_title
import cameragps.sharednew.generated.resources.guide_open_button
import cameragps.sharednew.generated.resources.keyboard_arrow_right_24px
import cameragps.sharednew.generated.resources.location_linking_disabled_by_camera
import cameragps.sharednew.generated.resources.nearby_cameras
import cameragps.sharednew.generated.resources.not_paired_tap_to_pair_again
import cameragps.sharednew.generated.resources.remote_feature_inactive
import cameragps.sharednew.generated.resources.saved_devices
import cameragps.sharednew.generated.resources.show_details
import cameragps.sharednew.generated.resources.tap_to_connect
import cameragps.sharednew.generated.resources.timer_24px
import cameragps.sharednew.generated.resources.transmission_active
import cameragps.sharednew.generated.resources.transmission_inactive
import cameragps.sharednew.generated.resources.trigger_shutter
import cameragps.sharednew.generated.resources.wifi_remote_shooting
import cameragps.sharednew.generated.resources.wifi_remote_uncertain
import com.sasch.cameragps.sharednew.bluetooth.BluetoothDeviceInfo
import com.sasch.cameragps.sharednew.bluetooth.coordinator.BluetoothCaptureStatus
import com.sasch.cameragps.sharednew.remote.BulbPhase
import com.sasch.cameragps.sharednew.remote.BulbTimerControls
import com.sasch.cameragps.sharednew.ui.ShutterPulseIcon
import com.sasch.cameragps.sharednew.ui.TransmissionDot
import com.sasch.cameragps.sharednew.ui.components.AdaptiveAction
import com.sasch.cameragps.sharednew.ui.components.ScrollbarLazyColumn
import com.sasch.cameragps.sharednew.ui.remote.ActiveBulbTimer
import com.sasch.cameragps.sharednew.ui.remote.BulbTimerSheet
import com.sasch.cameragps.sharednew.ui.remote.BulbTimerStatus
import com.sasch.cameragps.sharednew.ui.remote.KeepBulbScreenAwake
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/**
 * The shared device list used by BOTH platform list screens: saved/nearby
 * sections of swipe-to-delete cards, with the delete-confirm and
 * tap-to-pair dialogs. Derived per-row state comes from [DeviceListItem]s
 * looked up by uppercased identifier; platform hosts own the surrounding
 * empty states, navigation and callbacks.
 */
@Composable
fun SharedDeviceList(
    devices: List<BluetoothDeviceInfo>,
    items: Map<String, DeviceListItem>,
    /** Android SDK < S needs always-on to survive; hosts compute this. */
    showKeepAliveHint: Boolean = false,
    /** User setting: shutter press/completion haptics (default on). */
    hapticsEnabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(top = 16.dp, bottom = 16.dp),
    onConnect: (BluetoothDeviceInfo) -> Unit,
    onTriggerRemoteShutter: (BluetoothDeviceInfo) -> Unit,
    onDelete: (BluetoothDeviceInfo) -> Unit,
    onOpenDetails: (BluetoothDeviceInfo) -> Unit,
    onOpenTroubleshooting: () -> Unit,
    bulbControls: BulbTimerControls? = null,
    lastBulbSeconds: (String) -> Int = { 60 },
    onBulbDurationUsed: (String, Int) -> Unit = { _, _ -> },
) {
    var deviceToDelete by remember { mutableStateOf<BluetoothDeviceInfo?>(null) }
    var deviceToPair by remember { mutableStateOf<BluetoothDeviceInfo?>(null) }

    var timerId by rememberSaveable { mutableStateOf<String?>(null) }
    if (bulbControls != null) {
        val pendingStarts = remember(bulbControls) { mutableSetOf<String>() }
        val active = items.values.filter { it.bulbTimer.active }.map { it.identifier }
        // Start is accepted before the list observes the new session state.
        SideEffect { pendingStarts.removeAll(active.toSet()) }
        val activeNow by rememberUpdatedState(active)
        fun stopOnExit() {
            (pendingStarts + activeNow).forEach(bulbControls::stopBulbTimer)
            pendingStarts.clear()
        }
        if (active.isNotEmpty()) KeepBulbScreenAwake()
        DisposableEffect(bulbControls) { onDispose { stopOnExit() } }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stopOnExit() }

        timerId?.let { id ->
            val device = devices.firstOrNull { it.isSaved && it.identifier.uppercase() == id }
            if (device == null || items[id]?.isRemoteFeatureActive != true) {
                LaunchedEffect(id) { timerId = null }
            } else key(id) {
                BulbTimerSheet(
                    cameraName = device.name,
                    initialSeconds = remember(id) { lastBulbSeconds(id) },
                    enabled = items[id]?.canStartBulbTimer == true,
                    onStart = { seconds ->
                        bulbControls.startBulbTimer(id, seconds).also { accepted ->
                            if (accepted) {
                                pendingStarts.add(id)
                                onBulbDurationUsed(id, seconds)
                            }
                        }
                    },
                    onDismiss = { timerId = null },
                )
            }
        }
    }

    // Pairing mode hint dialog for first-time connections
    deviceToPair?.let { device ->
        AlertDialog(
            onDismissRequest = { deviceToPair = null },
            title = { Text(stringResource(Res.string.enable_pairing_mode_title)) },
            text = {
                Text(stringResource(Res.string.enable_pairing_mode_message))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onConnect(device)
                        deviceToPair = null
                    }
                ) {
                    Text(stringResource(Res.string.enable_pairing_mode_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { deviceToPair = null }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }

    deviceToDelete?.let { device ->
        AlertDialog(
            onDismissRequest = { deviceToDelete = null },
            title = { Text(stringResource(Res.string.delete_device)) },
            text = {
                Text(
                    stringResource(Res.string.delete_device_confirmation, device.name)
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete(device)
                        deviceToDelete = null
                    }
                ) {
                    Text(
                        text = stringResource(Res.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deviceToDelete = null }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }

    val savedDevices = devices.filter { it.isSaved }
    val nearbyDevices = devices.filter { !it.isSaved }

    ScrollbarLazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = contentPadding,
    ) {
        if (savedDevices.isNotEmpty()) {
            item(key = "header_saved") {
                SectionHeader(title = stringResource(Res.string.saved_devices))
            }
            items(savedDevices, key = { it.identifier }) { device ->
                SwipeToDeleteDeviceCard(
                    device = device,
                    item = items[device.identifier.uppercase()],
                    showKeepAliveHint = showKeepAliveHint,
                    hapticsEnabled = hapticsEnabled,
                    onConnect = { onConnect(device) },
                    onTriggerRemoteShutter = { onTriggerRemoteShutter(device) },
                    onDeleteRequest = { deviceToDelete = device },
                    onOpenTimer = bulbControls?.let { { timerId = device.identifier.uppercase() } },
                    onStopTimer = { bulbControls?.stopBulbTimer(device.identifier) },
                    onOpenDetails = { onOpenDetails(device) },
                    onOpenTroubleshooting = onOpenTroubleshooting,
                )
            }
        }

        if (savedDevices.isNotEmpty() && nearbyDevices.isNotEmpty()) {
            item(key = "divider") {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
        }

        if (nearbyDevices.isNotEmpty()) {
            item(key = "header_nearby") {
                SectionHeader(title = stringResource(Res.string.nearby_cameras))
            }
            items(nearbyDevices, key = { it.identifier }) { device ->
                DeviceCard(
                    device = device,
                    item = items[device.identifier.uppercase()],
                    showKeepAliveHint = showKeepAliveHint,
                    hapticsEnabled = hapticsEnabled,
                    onConnect = { deviceToPair = device },
                    onTriggerRemoteShutter = { onTriggerRemoteShutter(device) },
                    onOpenDetails = { onOpenDetails(device) },
                    onOpenTroubleshooting = onOpenTroubleshooting,
                )
            }
        }
    }
}

@Composable
fun EmptyStateCard(
    title: String,
    message: String,
    /** Null hides the action button, for a card that only explains something. */
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (actionLabel != null) {
                    TextButton(onClick = onAction) {
                        Text(actionLabel)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

@Composable
private fun SwipeToDeleteDeviceCard(
    device: BluetoothDeviceInfo,
    item: DeviceListItem?,
    showKeepAliveHint: Boolean,
    hapticsEnabled: Boolean,
    onConnect: () -> Unit,
    onTriggerRemoteShutter: () -> Unit,
    onDeleteRequest: () -> Unit,
    onOpenTimer: (() -> Unit)?,
    onStopTimer: () -> Unit,
    onOpenDetails: () -> Unit,
    onOpenTroubleshooting: () -> Unit,
) {

    val dismissState = rememberSwipeToDismissBoxState()

    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
            onDeleteRequest()

            dismissState.snapTo(SwipeToDismissBoxValue.Settled)
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            val isActive = dismissState.dismissDirection == SwipeToDismissBoxValue.EndToStart
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        color = if (isActive) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                    ),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Row(
                    modifier = Modifier.padding(end = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.delete_24px),
                        contentDescription = stringResource(Res.string.delete_device),
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        },
    ) {
        DeviceCard(
            device = device,
            item = item,
            showKeepAliveHint = showKeepAliveHint,
            hapticsEnabled = hapticsEnabled,
            onConnect = onConnect,
            onTriggerRemoteShutter = onTriggerRemoteShutter,
            onOpenTimer = onOpenTimer,
            onStopTimer = onStopTimer,
            onOpenDetails = onOpenDetails,
            onOpenTroubleshooting = onOpenTroubleshooting,
        )
    }
}


@Composable
private fun DeviceCard(
    device: BluetoothDeviceInfo,
    item: DeviceListItem?,
    showKeepAliveHint: Boolean,
    hapticsEnabled: Boolean,
    onOpenTimer: (() -> Unit)? = null,
    onStopTimer: () -> Unit = {},
    onConnect: () -> Unit,
    onTriggerRemoteShutter: () -> Unit,
    onOpenDetails: () -> Unit,
    onOpenTroubleshooting: () -> Unit,
) {
    val isTransmissionActive = item?.isTransmissionActive == true
    val isRemoteFeatureActive = item?.isRemoteFeatureActive == true
    val isShutterActive = item?.isShutterActive == true
    val haptics = LocalHapticFeedback.current
    val capture = item?.bluetoothCapture ?: BluetoothCaptureStatus.Idle
    var wasShutterActive by remember { mutableStateOf(false) }
    LaunchedEffect(isShutterActive) {
        val sequenceFinished = wasShutterActive && !isShutterActive
        wasShutterActive = isShutterActive
        if (sequenceFinished && capture == BluetoothCaptureStatus.Completed && hapticsEnabled) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            delay(160)
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        onClick = {
            // Saved devices connect automatically; a tap opens their settings.
            // Unsaved devices keep tap-to-pair.
            if (device.isSaved) {
                onOpenDetails()
            } else {
                onConnect()
            }
        },
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = device.name,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val transmissionStatusDescription = when {
                        item?.locationDisabledByCamera == true ->
                            stringResource(Res.string.location_linking_disabled_by_camera)

                        isTransmissionActive -> stringResource(Res.string.transmission_active)
                        else -> stringResource(Res.string.transmission_inactive)
                    }
                    TransmissionDot(
                        isTransmissionActive,
                        modifier = Modifier.semantics {
                            contentDescription = transmissionStatusDescription
                        }
                    )
                    IconButton(
                        onClick = onOpenDetails,
                    ) {
                        Icon(
                            painterResource(Res.drawable.keyboard_arrow_right_24px),
                            contentDescription = stringResource(Res.string.show_details)
                        )
                    }
                }
            }
            if (!device.isPaired) {
                Text(
                    text = stringResource(Res.string.not_paired_tap_to_pair_again),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (item?.locationDisabledByCamera == true) {
                Text(
                    text = stringResource(Res.string.location_linking_disabled_by_camera),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(
                    onClick = onOpenTroubleshooting,
                    contentPadding = PaddingValues(horizontal = 0.dp),
                ) {
                    Text(stringResource(Res.string.guide_open_button))
                }
            }
            if (showKeepAliveHint && item?.isAlwaysOnEnabled == false) {
                Text(
                    text = stringResource(Res.string.android_12_requires_keep_alive),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            val statusText = when {
                // Remote-active needs no extra text: the shutter button says it all.
                device.isConnected && isRemoteFeatureActive ->
                    stringResource(Res.string.connected)

                device.isConnected -> stringResource(Res.string.remote_feature_inactive)

                !device.isSaved -> stringResource(Res.string.tap_to_connect)

                else -> null
            }
            if (statusText != null) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (device.isConnected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            val bulb = item?.bulbTimer
            if (device.isSaved && bulb?.active == true && onOpenTimer != null) {
                ActiveBulbTimer(bulb, onStopTimer, modifier = Modifier.padding(top = 12.dp))
            } else if (device.isSaved && isRemoteFeatureActive) {
                AdaptiveAction(modifier = Modifier.padding(top = 12.dp)) { actionModifier ->
                    Row(actionModifier, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(
                            onClick = {
                                if (hapticsEnabled) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                onTriggerRemoteShutter()
                            },
                            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
                            modifier = Modifier.weight(1f)
                                .heightIn(min = 52.dp),
                        ) {
                            ShutterPulseIcon(
                                isActive = isShutterActive,
                                painter = painterResource(Res.drawable.camera_24px),
                                contentDescription = null,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(Res.string.trigger_shutter),
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        if (onOpenTimer != null) IconButton(
                            onClick = onOpenTimer,
                            enabled = item?.canStartBulbTimer == true,
                        ) {
                            Icon(painterResource(Res.drawable.timer_24px),
                                contentDescription = stringResource(Res.string.bulb_title))
                        }
                    }
                }
            }
            if (device.isSaved && device.isConnected && capture != BluetoothCaptureStatus.Idle) {
                val feedback = when (capture) {
                    BluetoothCaptureStatus.Idle -> null
                    BluetoothCaptureStatus.Focusing -> Res.string.capture_focusing
                    BluetoothCaptureStatus.Shooting -> Res.string.wifi_remote_shooting
                    BluetoothCaptureStatus.Completed -> Res.string.ble_exposure_completed
                    BluetoothCaptureStatus.FocusUnconfirmed -> Res.string.capture_focus_unconfirmed
                    BluetoothCaptureStatus.Unconfirmed -> Res.string.wifi_remote_uncertain
                    BluetoothCaptureStatus.Uncertain -> Res.string.ble_exposure_uncertain
                    BluetoothCaptureStatus.Failed -> Res.string.ble_capture_failed
                }
                if (feedback != null) Text(
                    stringResource(feedback),
                    modifier = Modifier.padding(top = 6.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (capture.active || capture == BluetoothCaptureStatus.Completed)
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            if (bulb?.phase == BulbPhase.Uncertain || bulb?.phase == BulbPhase.Failed) {
                BulbTimerStatus(bulb)
            }
        }
    }
}
