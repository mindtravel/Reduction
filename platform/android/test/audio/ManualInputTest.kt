package com.mindtravel.reduction.platform.android.audio

import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import kotlinx.coroutines.runBlocking

class ManualInputTest {
    @Test fun wakeAndManualRecordingHandOffOnlyAfterRelease() {
        val audio = AndroidAudioSessionCoordinator()
        fun take(id:String, gen:Long, owner: Owner = Owner.PUSH_TO_TALK) = Intent(owner,id,gen)
        val wake = take("wake",1,Owner.WAKE)
        assertTrue(audio.grantInput(wake))
        assertTrue(audio.inputStarted("wake",1,"phone"))
        val seen = mutableListOf<String>()
        fun observed() { seen += audio.snapshot()[Resource.INPUT].state.name }
        audio.onManualInput = { active ->
            if (active) {
                audio.cancelInput("wake")
                audio.finishInput("wake",1)
            }
        }
        val release = checkNotNull(audio.beginManualInput())
        assertNull(audio.beginManualInput())
        assertTrue("MI01", audio.grantInput(take("manual",2)))
        assertFalse(audio.grantInput(take("second",3)))
        assertTrue(audio.inputStarted("manual",2,"builtin"))
        observed()
        audio.inputReadFailed(1)
        audio.finishInput("wake",1)
        assertTrue("MI02", audio.allowsFrames(2))
        observed()
        audio.cancelInput("manual")
        observed()
        assertFalse("MI04", audio.grantInput(take("early",3)))
        observed()
        audio.finishInput("manual",2)
        release.close()
        observed()
        assertTrue(audio.grantInput(take("failed",4)))
        audio.inputRejected("failed",4,Blocker.READ_FAILURE)
        audio.finishInput("failed",4)
        assertTrue("MI06",audio.grantInput(take("retry",5)))
        assertTrue(audio.inputStarted("retry",5,"fresh"))
        audio.finishInput("retry",5)
        observed()
        assertEquals(listOf("ACTIVE","ACTIVE","RELEASING","RELEASING","ENDED","ENDED"),seen)
        File("build/reports/manual-input.txt").apply { checkNotNull(parentFile).mkdirs(); writeText(seen.joinToString(",")) }
    }

    @Test fun manualCaptureCannotRestartWakeUntilTheRecorderReallyCloses() {
        val audio = AndroidAudioSessionCoordinator()
        val changes = mutableListOf<Boolean>()
        audio.onManualInput = { changes.add(it) }
        var accept = false
        var released: (() -> Unit)? = null
        val input = object : PcmInput {
            override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
            override fun isRunning() = false
            override fun start(route: PcmInput.Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
                assertTrue(audio.manualActive)
                assertEquals(PcmInput.Route.BUILT_IN, route)
                return accept
            }
            override fun onResourceReleased(observer: () -> Unit): AutoCloseable {
                released = observer
                return AutoCloseable {}
            }
            override fun requestStop() {}
            override fun stop() {}
            override fun cancel() {}
        }
        val recorder = WavRecorder(input, sessions = audio)
        assertFalse(recorder.startRecording())
        assertFalse(audio.manualActive)
        accept = true
        assertTrue(recorder.startRecording())
        recorder.cancelRecording()
        assertTrue(audio.manualActive)
        assertFalse(recorder.startRecording())
        val late = checkNotNull(released)
        late()
        assertTrue(recorder.startRecording())
        late()
        assertTrue(audio.manualActive)
        recorder.stopRecording()
        checkNotNull(released)()
        assertEquals(listOf(true,false,true,false,true,false), changes)
    }

    @Test fun musicStopsAndRestartsTheBluetoothRouteWithoutOpeningItTwice() = runBlocking {
        var music = false
        var selected = false
        val route = object : HeadsetRoute {
            override fun availableDevice() = 9
            override fun select(id: Int): Boolean { assertFalse(selected); selected = true; return true }
            override fun selected(id: Int) = selected
            override fun clear() { selected = false }
        }
        val headset = HeadsetMicController(route, policy = { music })
        val events = mutableListOf<WakeMicrophone.Input>()
        val wake = WakeMicrophone(headset,this) { events.add(it) }
        wake.refresh(true)
        music = true
        wake.refresh(true)
        wake.refresh(true)
        assertFalse(selected)
        music = false
        wake.refresh(true)
        wake.close()
        assertEquals(listOf(WakeMicrophone.Input.HEADSET,WakeMicrophone.Input.PHONE,WakeMicrophone.Input.HEADSET), events)
    }
}
