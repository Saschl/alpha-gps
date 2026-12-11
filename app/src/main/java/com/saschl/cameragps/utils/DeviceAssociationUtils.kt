package com.saschl.cameragps.utils

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.os.Parcelable
import com.sasch.cameragps.sharednew.bluetooth.SonyAdvertisement
import com.saschl.cameragps.service.AssociatedDeviceCompat
import com.saschl.cameragps.service.toAssociatedDevice
import kotlinx.coroutines.CompletableDeferred
import timber.log.Timber
import java.util.concurrent.Executor

object DeviceAssociationUtils {

    @SuppressLint("MissingPermission")
    fun getAssociationResult(intent: Intent, adapter: BluetoothAdapter?): AssociatedDeviceCompat? {
        var result: AssociatedDeviceCompat? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            result = intent.getParcelableExtra(
                CompanionDeviceManager.EXTRA_ASSOCIATION,
                AssociationInfo::class.java,
            )?.toAssociatedDevice(adapter)
        } else {
            @Suppress("DEPRECATION")
            result = when (val extra =
                intent.getParcelableExtra<Parcelable>(CompanionDeviceManager.EXTRA_DEVICE)
            ) {
                is BluetoothDevice -> AssociatedDeviceCompat(
                    id = -1,
                    address = extra.address ?: "N/A",
                    name = extra.name ?: "N/A",
                    device = extra,
                )
                is ScanResult -> AssociatedDeviceCompat(
                    id = extra.advertisingSid,
                    address = extra.device.address ?: "N/A",
                    name = extra.device.name ?: "N/A",
                    device = extra.device,
                    protocolVersion = extra.scanRecord
                        ?.getManufacturerSpecificData(SonyAdvertisement.COMPANY_ID)
                        ?.let { SonyAdvertisement.protocolVersion(it) },
                )
                else -> null
            }
        }
        return result
    }

    suspend fun requestDeviceAssociation(
        deviceManager: CompanionDeviceManager
    ): IntentSender {
        val deviceFilter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setManufacturerData(SonyAdvertisement.COMPANY_ID, byteArrayOf()).build())
            .build()

        val pairingRequest: AssociationRequest = AssociationRequest.Builder()
            .addDeviceFilter(deviceFilter)
            .build()

        val result = CompletableDeferred<IntentSender>()

        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) {
                Timber.i("Association pending")
                result.complete(intentSender)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Timber.i("Association created: ${associationInfo.displayName} (${associationInfo.id})")
                }
            }

            override fun onFailure(errorMessage: CharSequence?) {
                result.completeExceptionally(
                    IllegalStateException(
                        errorMessage?.toString().orEmpty()
                    )
                )
            }

            override fun onDeviceFound(intentSender: IntentSender) {
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                    Timber.i("Device found")
                    // On Android <= 12 we get the device found callback instead of association pending
                    result.complete(intentSender)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val executor = Executor { it.run() }
            deviceManager.associate(pairingRequest, executor, callback)
        } else {
            deviceManager.associate(pairingRequest, callback, null)
        }

        return result.await()
    }
}
