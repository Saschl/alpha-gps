package com.sasch.cameragps.sharednew.bluetooth.coordinator

/** BLE reports exposure activity and readiness, never whether a file was saved. */
enum class BluetoothCaptureStatus {
    Idle, Focusing, Shooting, Completed, FocusUnconfirmed, Unconfirmed, Failed, Uncertain;

    val active: Boolean get() = this == Focusing || this == Shooting
}
