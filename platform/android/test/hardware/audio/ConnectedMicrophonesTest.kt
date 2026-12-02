package com.mindtravel.reduction.platform.android.hardware.audio

import com.mindtravel.reduction.platform.android.audio.ConnectedMicrophones
import com.mindtravel.reduction.platform.android.audio.WavRecorder
import android.media.AudioDeviceInfo
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectedMicrophonesTest {
    private val microphones = ConnectedMicrophones()
    private val phone = ConnectedMicrophones.Port(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, "")
    private val usb = ConnectedMicrophones.Port(2, AudioDeviceInfo.TYPE_USB_DEVICE, "card=1;device=0")
    private val wired = ConnectedMicrophones.Port(3, AudioDeviceInfo.TYPE_WIRED_HEADSET, "")
    private val bluetooth = ConnectedMicrophones.Port(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "AA:BB:CC:DD:EE:FF")

    private fun inputs(vararg ports: ConnectedMicrophones.Port) = microphones.enumerate(ports.toList()) { it }

    @Test
    fun wavRecorderReevaluatesThePluggedInputOnEveryPress() {
        var connected = inputs(phone, usb)
        var chosen: ConnectedMicrophones.Port? = null
        val input = object : PcmInput {
            override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
            override fun isRunning() = false
            override fun start(route: PcmInput.Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
                val key = microphones.pressToTalkDevice(route, connected) { it }
                chosen = connected[key]
                return true
            }
            override fun requestStop() {}
            override fun stop() {}
            override fun cancel() {}
        }
        val recorder = WavRecorder(input)
        assertTrue(recorder.startRecording())
        assertEquals("[M01] Holding to record requests the attached USB microphone", usb, chosen)
        recorder.cancelRecording()

        connected = inputs(phone)
        assertTrue(recorder.startRecording())
        assertNull("[M06] The next press without USB needs no external override", chosen)
        recorder.cancelRecording()
    }

    @Test
    fun pressToTalkSelectsAnUnambiguousPlugInInputWithoutChangingOtherRoutes() {
        for (external in listOf(usb, wired)) {
            val connected = inputs(phone, external, bluetooth)
            val key = microphones.pressToTalkDevice(PcmInput.Route.BUILT_IN, connected) { it }
            assertEquals("[M01] Requested the unique plugged microphone", external, connected[key])
            for (route in listOf(PcmInput.Route.DEFAULT, PcmInput.Route.RECOGNITION, PcmInput.Route.COMMUNICATION)) {
                assertNull(microphones.pressToTalkDevice(route, connected) { it })
            }
        }
        assertNull("[M02] No plugged microphone leaves the phone route in place",
            microphones.pressToTalkDevice(PcmInput.Route.BUILT_IN, inputs(phone, bluetooth)) { it })
    }

    @Test
    fun bothPluggedMicrophonesCanBeSelectedButNeitherIsGuessed() {
        val connected = inputs(phone, usb, wired, bluetooth)
        val explicit = connected.filterKeys { ConnectedMicrophones.isTemporary(it) }
        assertEquals("[M03] Both external connections are listed", setOf(usb, wired), explicit.values.toSet())
        assertNull("[M02] Multiple external devices do not silently choose one",
            microphones.pressToTalkDevice(PcmInput.Route.BUILT_IN, connected) { it })
        val laterRead = inputs(bluetooth, wired, usb, phone)
        explicit.forEach { (id, device) -> assertEquals(device, laterRead[id]) }
    }

    @Test
    fun reappearingPortCannotSatisfyAnEarlierExplicitSelection() {
        val key = inputs(usb).keys.single()
        microphones.forget(setOf(usb.id))
        val reconnected = inputs(usb)
        assertNull("[M04] The removed selection must not bind to a replacement", reconnected[key])
        assertNotEquals(key, reconnected.keys.single())
        val afterUnplug = inputs(phone)
        assertNull("[M06] Next press after unplug may use the phone",
            microphones.pressToTalkDevice(PcmInput.Route.BUILT_IN, afterUnplug) { it })
    }

    @Test
    fun aFixedWiredPortIsTemporaryAndBuiltInAndBluetoothKeysRemainPersistent() {
        val withWired = inputs(phone, wired.copy(address = "headset-jack"), bluetooth)
        assertTrue(ConnectedMicrophones.isTemporary(withWired.entries.single { it.value.id == wired.id }.key))
        assertFalse(ConnectedMicrophones.isTemporary(withWired.entries.single { it.value == phone }.key))
        val bluetoothKey = withWired.entries.single { it.value == bluetooth }.key
        val reconnected = bluetooth.copy(id = 23)
        assertEquals(reconnected, inputs(phone, reconnected)[bluetoothKey])
    }
}
