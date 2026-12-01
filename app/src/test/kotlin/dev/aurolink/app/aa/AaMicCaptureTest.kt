package dev.aurolink.app.aa

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.preference.PreferenceManager
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AaMicCaptureTest {
    private lateinit var context: Context
    private lateinit var audioManager: AudioManager
    private lateinit var bluetooth: AudioDeviceInfo
    private lateinit var speaker: AudioDeviceInfo

    @Before
    fun setUp() {
        context = mock(Context::class.java)
        audioManager = mock(AudioManager::class.java)
        bluetooth = mock(AudioDeviceInfo::class.java)
        speaker = mock(AudioDeviceInfo::class.java)
        val preferences = PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())
        preferences.edit().clear().commit()
        `when`(context.getSharedPreferences(anyString(), anyInt())).thenReturn(preferences)
        `when`(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
        `when`(context.checkSelfPermission(anyString())).thenReturn(PackageManager.PERMISSION_GRANTED)
        `when`(bluetooth.type).thenReturn(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        `when`(speaker.type).thenReturn(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            `when`(audioManager.availableCommunicationDevices).thenReturn(listOf(bluetooth, speaker))
        }
    }

    @After
    fun resetSettings() {
        PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())
            .edit().clear().commit()
    }

    @Test
    fun `Bluetooth preference selects SCO and restores communication route on stop`() {
        val capture = AaMicCapture(context) {}
        try {
            capture.start()
            verify(audioManager).setCommunicationDevice(bluetooth)
            verify(audioManager).mode = AudioManager.MODE_IN_COMMUNICATION
        } finally {
            capture.stop()
        }
        verify(audioManager).clearCommunicationDevice()
        verify(audioManager).mode = AudioManager.MODE_NORMAL
    }

    @Test
    fun `phone preference selects the built-in speaker even when Bluetooth is available`() {
        PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())
            .edit().putString("aa_audio_route", "device_only").commit()
        val capture = AaMicCapture(context) {}
        try {
            capture.start()
            verify(audioManager).setCommunicationDevice(speaker)
            verify(audioManager, never()).setCommunicationDevice(bluetooth)
        } finally {
            capture.stop()
        }
    }

    @Test
    fun `missing Bluetooth permission falls back to the phone microphone`() {
        `when`(context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT))
            .thenReturn(PackageManager.PERMISSION_DENIED)
        val capture = AaMicCapture(context) {}
        try {
            capture.start()
            verify(audioManager).setCommunicationDevice(speaker)
            verify(audioManager, never()).setCommunicationDevice(bluetooth)
        } finally {
            capture.stop()
        }
    }

    @Test
    fun `old capture cleanup does not clear the replacement route`() {
        val oldCapture = AaMicCapture(context) {}
        val newCapture = AaMicCapture(context) {}
        val configure = AaMicCapture::class.java.getDeclaredMethod("configureAudioRoute", AudioManager::class.java)
            .apply { isAccessible = true }
        val release = AaMicCapture::class.java.getDeclaredMethod("releaseAudioRoute")
            .apply { isAccessible = true }
        configure.invoke(oldCapture, audioManager)
        configure.invoke(newCapture, audioManager)
        try {
            release.invoke(oldCapture)

            verify(audioManager, never()).clearCommunicationDevice()
        } finally {
            release.invoke(newCapture)
            release.invoke(oldCapture)
        }
    }

    @Test
    @Config(sdk = [30])
    @Suppress("DEPRECATION")
    fun `legacy Bluetooth preference starts and stops SCO`() {
        val capture = AaMicCapture(context) {}
        try {
            capture.start()
            verify(audioManager).startBluetoothSco()
            verify(audioManager).isBluetoothScoOn = true
        } finally {
            capture.stop()
        }
        verify(audioManager).stopBluetoothSco()
        verify(audioManager).mode = AudioManager.MODE_NORMAL
    }
}
