package com.sasch.cameragps.sharednew

import platform.Foundation.NSUserDefaults
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosAppPreferencesTest {
    @Test
    fun selfTimerSoundDefaultsOnAndPersistsChanges() {
        val defaults = NSUserDefaults.standardUserDefaults
        val key = "ios.selfTimerSoundEnabled"
        val previous = defaults.objectForKey(key)
        try {
            defaults.removeObjectForKey(key)
            assertTrue(IosAppPreferences.isSelfTimerSoundEnabled())
            IosAppPreferences.setSelfTimerSoundEnabled(false)
            assertFalse(IosAppPreferences.isSelfTimerSoundEnabled())
            IosAppPreferences.setSelfTimerSoundEnabled(true)
            assertTrue(IosAppPreferences.isSelfTimerSoundEnabled())
        } finally {
            if (previous == null) defaults.removeObjectForKey(key)
            else defaults.setObject(previous, forKey = key)
        }
    }
}
