package com.sasch.cameragps.sharednew

import platform.Foundation.NSBundle
import platform.Foundation.NSURL

internal object IosNotificationSound {
    const val FILE_NAME = "notification_beep.wav"
    val url: NSURL? = NSBundle.mainBundle.URLForResource("notification_beep", "wav")
}
