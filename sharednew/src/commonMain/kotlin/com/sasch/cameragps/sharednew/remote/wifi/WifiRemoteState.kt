package com.sasch.cameragps.sharednew.remote.wifi

/** Connection and shooting state, independent of BLE location and BLE shutter availability. */
enum class WifiRemotePhase {
    Idle,
    PreparingCamera,
    AwaitingNetworkApproval,
    AwaitingManualNetwork,
    JoiningNetwork,
    OpeningSession,
    Ready,
    Closing,
    Failed,
}

enum class WifiRemoteFailure {
    CameraUnavailable,
    CameraRefused,
    NetworkPermissionDenied,
    NetworkConnectionFailed,
    NetworkLost,
    AnotherController,
    ProtocolError,
    InvalidAddress,
    JoinCameraWifi,
    BluetoothRequired,
    CameraSetupFailed,
    CameraCredentialsUnavailable,
    NetworkJoinFailed,
    CameraAddressUnavailable,
    WifiDisabled,
    LocationServicesRequired,
}

enum class WifiCaptureStatus {
    Idle, Focusing, Shooting, Draining, Captured, FocusUnconfirmed, Uncertain, Rejected;

    val active: Boolean get() = this == Focusing || this == Shooting || this == Draining
}
enum class WifiPreviewStatus { Waiting, Streaming, Paused, Failed }
enum class WifiShutdownStatus { NotRequested, Requested, Unavailable, Unconfirmed }

enum class WifiImageTransferStatus { Idle, Downloading, Converting, Saved, Cancelled, Failed, ConversionFailed, PermissionDenied }

enum class WifiPhotoDownloadFormat { Original, Jpeg }

data class WifiPhotoDownload(val handle: Long, val format: WifiPhotoDownloadFormat = WifiPhotoDownloadFormat.Original)

data class WifiImageTransferState(
    val status: WifiImageTransferStatus = WifiImageTransferStatus.Idle,
    val filename: String = "",
    val bytesReceived: Long = 0,
    val totalBytes: Long = 0,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
) {
    val busy: Boolean get() = status == WifiImageTransferStatus.Downloading || status == WifiImageTransferStatus.Converting
}

data class WifiCameraPhoto(
    val handle: Long,
    val filename: String,
    val size: Long,
    val mimeType: String,
    val capturedAt: String,
    val downloadable: Boolean = true,
    val captureId: String? = null,
)

/** What the camera can delay by itself, as read from its drive-mode property. */
data class WifiSelfTimerCapability(
    val cameraSeconds: List<Int> = emptyList(),
    val selectedSeconds: Int = 0,
)

/**
 * Delay between the shutter request and the exposure. Either the camera runs it, or the phone
 * counts it down and only then asks the camera for the photo.
 */
data class WifiSelfTimerState(
    /** Delays this camera offers through its own drive mode, ascending. */
    val cameraSeconds: List<Int> = emptyList(),
    /** Selected delay, 0 when the timer is off. */
    val seconds: Int = 0,
    /** The camera counts the selected delay down itself. */
    val usesCamera: Boolean = false,
    /** Seconds left while the phone is counting down, 0 when nothing is pending. */
    val countingDown: Int = 0,
) {
    val active: Boolean get() = seconds > 0
    val pending: Boolean get() = countingDown > 0

    init {
        require(seconds >= 0 && countingDown >= 0)
        require(countingDown == 0 || !usesCamera) { "Only an app countdown is pending" }
    }
}

data class WifiPhotoBrowserState(
    val open: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val photos: List<WifiCameraPhoto> = emptyList(),
    val loadedCaptures: Int = 0,
    val totalObjects: Int? = null,
    val hasMore: Boolean = false,
    val savedDownloads: Set<WifiPhotoDownload> = emptySet(),
    val dateRange: PhotoDateRange? = null,
)

data class WifiRemoteState(
    val phase: WifiRemotePhase = WifiRemotePhase.Idle,
    val failure: WifiRemoteFailure? = null,
    val canCaptureStill: Boolean = false,
    val canCaptureBulb: Boolean = false,
    val hasLiveView: Boolean = false,
    val cameraName: String = "",
    val capture: WifiCaptureStatus = WifiCaptureStatus.Idle,
    val preview: WifiPreviewStatus = WifiPreviewStatus.Waiting,
    val canTransferImages: Boolean = false,
    val canConvertHeif: Boolean = false,
    val photoBrowser: WifiPhotoBrowserState = WifiPhotoBrowserState(),
    val imageTransfer: WifiImageTransferState = WifiImageTransferState(),
    val wifiShutdown: WifiShutdownStatus = WifiShutdownStatus.NotRequested,
    val manualNetwork: CameraWifiCredentials? = null,
    val selfTimer: WifiSelfTimerState = WifiSelfTimerState(),
) {
    init {
        require((phase == WifiRemotePhase.Failed) == (failure != null))
        require(phase == WifiRemotePhase.Ready || (!canCaptureStill && !hasLiveView))
    }
}
