package com.sasch.cameragps.sharednew.ui.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cameragps.sharednew.generated.resources.Res
import cameragps.sharednew.generated.resources.bulb_setup
import cameragps.sharednew.generated.resources.bulb_start
import cameragps.sharednew.generated.resources.bulb_stop
import cameragps.sharednew.generated.resources.bulb_title
import cameragps.sharednew.generated.resources.cancel
import cameragps.sharednew.generated.resources.capture_focus_unconfirmed
import cameragps.sharednew.generated.resources.capture_focusing
import cameragps.sharednew.generated.resources.self_timer_app_note
import cameragps.sharednew.generated.resources.self_timer_camera_note
import cameragps.sharednew.generated.resources.self_timer_countdown
import cameragps.sharednew.generated.resources.self_timer_label
import cameragps.sharednew.generated.resources.self_timer_off_note
import cameragps.sharednew.generated.resources.self_timer_options
import cameragps.sharednew.generated.resources.self_timer_set
import cameragps.sharednew.generated.resources.self_timer_sound_description
import cameragps.sharednew.generated.resources.self_timer_sound_title
import cameragps.sharednew.generated.resources.self_timer_stop
import cameragps.sharednew.generated.resources.self_timer_title
import cameragps.sharednew.generated.resources.wifi_remote_capture
import cameragps.sharednew.generated.resources.wifi_remote_captured
import cameragps.sharednew.generated.resources.wifi_remote_draining
import cameragps.sharednew.generated.resources.wifi_remote_draining_short
import cameragps.sharednew.generated.resources.wifi_remote_photos
import cameragps.sharednew.generated.resources.wifi_remote_rejected
import cameragps.sharednew.generated.resources.wifi_remote_shooting
import cameragps.sharednew.generated.resources.wifi_remote_uncertain
import com.sasch.cameragps.sharednew.remote.BulbPhase
import com.sasch.cameragps.sharednew.remote.BulbTimerState
import com.sasch.cameragps.sharednew.remote.SelfTimerControls
import com.sasch.cameragps.sharednew.remote.ShutterControls
import com.sasch.cameragps.sharednew.remote.bulbDurationSeconds
import com.sasch.cameragps.sharednew.remote.selfTimerDurationSeconds
import com.sasch.cameragps.sharednew.remote.wifi.WifiCaptureStatus
import com.sasch.cameragps.sharednew.remote.wifi.WifiRemoteState
import com.sasch.cameragps.sharednew.ui.settings.SharedToggleRow
import org.jetbrains.compose.resources.stringResource

@Composable
fun WifiCaptureControls(
    identifier: String,
    state: WifiRemoteState,
    bulb: BulbTimerState,
    shutter: ShutterControls,
    onBrowsePhotos: () -> Unit,
    modifier: Modifier = Modifier,
    timer: SelfTimerControls? = null,
    selfTimerSoundEnabled: Boolean = true,
    onSelfTimerSoundEnabledChange: (Boolean) -> Unit = {},
) {
    var showTimer by rememberSaveable(identifier) { mutableStateOf(false) }
    var duration by rememberSaveable(identifier) { mutableStateOf("60") }
    var showSelfTimer by rememberSaveable(identifier) { mutableStateOf(false) }
    var delay by rememberSaveable(identifier) { mutableStateOf<String?>(null) }
    val seconds = duration.toIntOrNull()?.takeIf { it in bulbDurationSeconds }
    val requestedDelay = delay?.toIntOrNull() ?: state.selfTimer.seconds
    val delayIsValid = requestedDelay in 0..selfTimerDurationSeconds.last
    val onCamera = requestedDelay in state.selfTimer.cameraSeconds
    val available =
        !bulb.active && !state.capture.active && !state.imageTransfer.busy
    val countingDown = state.selfTimer.pending
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            if (bulb.active) BulbTimerStatus(bulb)
            else if (countingDown)
                Text(stringResource(Res.string.self_timer_countdown, state.selfTimer.countingDown))
            else when (state.capture) {
                WifiCaptureStatus.Captured -> Text(stringResource(Res.string.wifi_remote_captured))
                WifiCaptureStatus.Draining -> Text(stringResource(Res.string.wifi_remote_draining))
                WifiCaptureStatus.Uncertain -> Text(stringResource(Res.string.wifi_remote_uncertain))
                WifiCaptureStatus.Rejected -> Text(stringResource(Res.string.wifi_remote_rejected))
                WifiCaptureStatus.Idle -> if (bulb.phase != BulbPhase.Idle) BulbTimerStatus(bulb)
                WifiCaptureStatus.FocusUnconfirmed -> Text(stringResource(Res.string.capture_focus_unconfirmed))
                WifiCaptureStatus.Focusing, WifiCaptureStatus.Shooting -> Unit
            }
        }
        Button(
            onClick = {
                when {
                    bulb.active -> shutter.stopBulbTimer(identifier)
                    countingDown -> timer?.stopSelfTimer(identifier)
                    else -> shutter.capture(identifier)
                }
            },
            enabled = when {
                bulb.active -> bulb.canStop
                countingDown -> true
                else -> available && state.canCaptureStill
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                stringResource(
                    when {
                        bulb.active -> Res.string.bulb_stop
                        countingDown -> Res.string.self_timer_stop
                        state.capture == WifiCaptureStatus.Focusing -> Res.string.capture_focusing
                        state.capture == WifiCaptureStatus.Shooting -> Res.string.wifi_remote_shooting
                        state.capture == WifiCaptureStatus.Draining -> Res.string.wifi_remote_draining_short
                        else -> Res.string.wifi_remote_capture
                    }
                )
            )
        }
        if (countingDown) {
            SharedToggleRow(
                title = stringResource(Res.string.self_timer_sound_title),
                checked = selfTimerSoundEnabled,
                onCheckedChange = onSelfTimerSoundEnabledChange,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.canTransferImages) OutlinedButton(
                onClick = onBrowsePhotos, enabled = available, modifier = Modifier.weight(1f),
            ) { Text(stringResource(Res.string.wifi_remote_photos)) }
            if (state.canCaptureBulb) OutlinedButton(
                onClick = { showTimer = true }, enabled = available, modifier = Modifier.weight(1f),
            ) { Text(stringResource(Res.string.bulb_title)) }
            if (timer != null) OutlinedButton(
                onClick = { delay = state.selfTimer.seconds.toString(); showSelfTimer = true },
                enabled = available && !countingDown,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    if (state.selfTimer.active)
                        stringResource(Res.string.self_timer_label, state.selfTimer.seconds)
                    else stringResource(Res.string.self_timer_title)
                )
            }
        }
    }
    if (showTimer && !bulb.active) AlertDialog(
        onDismissRequest = { showTimer = false },
        title = { Text(stringResource(Res.string.bulb_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                BulbDurationField(duration) { duration = it }
                Text(
                    stringResource(Res.string.bulb_setup),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { seconds?.let { if (shutter.startBulbTimer(identifier, it)) showTimer = false } },
                enabled = available && state.canCaptureBulb && seconds != null,
            ) { Text(stringResource(Res.string.bulb_start)) }
        },
        dismissButton = {
            TextButton(onClick = { showTimer = false }) { Text(stringResource(Res.string.cancel)) }
        },
    )
    if (showSelfTimer && timer != null && !countingDown) AlertDialog(
        onDismissRequest = { showSelfTimer = false },
        title = { Text(stringResource(Res.string.self_timer_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                SelfTimerDurationField(delay.orEmpty()) { delay = it }
                if (requestedDelay == 0) Text(
                    stringResource(Res.string.self_timer_off_note),
                    style = MaterialTheme.typography.bodySmall
                )
                else Text(
                    stringResource(
                        if (onCamera) Res.string.self_timer_camera_note
                        else Res.string.self_timer_app_note,
                        requestedDelay
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                if (requestedDelay > 0) {
                    SharedToggleRow(
                        title = stringResource(Res.string.self_timer_sound_title),
                        description = stringResource(Res.string.self_timer_sound_description),
                        checked = selfTimerSoundEnabled,
                        onCheckedChange = onSelfTimerSoundEnabledChange,
                    )
                }
                if (state.selfTimer.cameraSeconds.isNotEmpty()) Text(
                    stringResource(
                        Res.string.self_timer_options, state.selfTimer.cameraSeconds.joinToString(", ")
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (delayIsValid) {
                        timer.selectSelfTimer(identifier, requestedDelay)
                        showSelfTimer = false
                    }
                },
                enabled = available && delayIsValid,
            ) { Text(stringResource(Res.string.self_timer_set)) }
        },
        dismissButton = {
            TextButton(onClick = { showSelfTimer = false }) { Text(stringResource(Res.string.cancel)) }
        },
    )
}
