package com.saschl.cameragps.utils

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SelfTimerSoundPreferencesTest {
    @Test
    fun defaultsOnAndPersistsChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("camera_gps_prefs", Context.MODE_PRIVATE)
        val key = "self_timer_sound_enabled"
        val hadValue = preferences.contains(key)
        val previous = preferences.getBoolean(key, true)
        try {
            preferences.edit(commit = true) { remove(key) }
            assertTrue(PreferencesManager.isSelfTimerSoundEnabled(context))
            PreferencesManager.setSelfTimerSoundEnabled(context, false)
            assertFalse(PreferencesManager.isSelfTimerSoundEnabled(context))
            PreferencesManager.setSelfTimerSoundEnabled(context, true)
            assertTrue(PreferencesManager.isSelfTimerSoundEnabled(context))
        } finally {
            preferences.edit(commit = true) {
                if (hadValue) putBoolean(key, previous) else remove(key)
            }
        }
    }
}
