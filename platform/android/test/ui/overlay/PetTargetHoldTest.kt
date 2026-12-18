package com.mindtravel.reduction.platform.android.ui.overlay

import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.model.tidyDictation
import android.view.HapticFeedbackConstants
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PetTargetHoldTest {
    @Test fun petVoiceMatchesDocumentedTransitions() {
        val screen = PetScreen()
        val observed = JSONArray()
        val tidyCallbacks = ArrayDeque<(Result<String>) -> Unit>()
        val copied = mutableListOf<String>()
        val shown = mutableListOf<String>()
        val dictation = PetDictation(
            tidy = { _, done -> tidyCallbacks.addLast(done) },
            copy = { copied.add(it) },
            show = { shown.add(it) }
        )
        var talk = PetTalk("early")
        fun state() = when {
            screen.pending -> "capture"
            dictation.phase == PetDictation.Phase.TIDYING -> "tidying"
            else -> talk.phase.name.lowercase()
        }
        fun record(event: String) {
            observed.put(JSONObject().put("event", event).put("state", state()))
        }
        record("PV01")
        assertFalse("PV02 early release cannot transcribe", talk.stop(HoldIntent.SEND))
        assertFalse(talk.started("early"))
        record("PV02")
        fun speaking(id: String) {
            talk = PetTalk(id)
            record("PV01")
            assertTrue(talk.started(id))
            record("PV03")
        }
        speaking("cancel")
        assertFalse(talk.failed("old"))
        record("PV11")
        assertFalse(talk.stop(HoldIntent.CANCEL))
        record("PV04")
        speaking("interrupted")
        assertTrue(talk.failed("interrupted"))
        record("PV14")
        speaking("plain")
        assertTrue(talk.stop(HoldIntent.SEND))
        record("PV05")
        assertFalse(talk.started("plain"))
        assertNull(talk.destinationFor("old"))
        record("PV12")
        assertEquals(HoldIntent.SEND, talk.destinationFor("plain"))
        assertNull(talk.destinationFor("plain"))
        record("PV06")
        speaking("voice")
        assertTrue(talk.stop(HoldIntent.SCREEN))
        record("PV05")
        val voice = NativeEvent.AsrResult("voice", true, "附图")
        assertEquals(HoldIntent.SCREEN, talk.destinationFor(voice.id))
        val denied = screen.begin(voice)
        record("PV07")
        assertTrue(screen.finish(denied))
        assertFalse(screen.deliver(denied) { error("PV10 rejected capture cannot send") })
        record("PV10")
        fun capture(id: String): String {
            val next = PetTalk(id)
            talk = next
            record("PV01")
            assertTrue(next.started(id))
            record("PV03")
            assertTrue(next.stop(HoldIntent.SCREEN))
            record("PV05")
            val result = NativeEvent.AsrResult(id, true, "截屏")
            assertEquals(HoldIntent.SCREEN, next.destinationFor(result.id))
            return screen.begin(result).also { record("PV07") }
        }
        val first = capture("capture-one")
        assertTrue(screen.deliver(first) { it.text == "截屏" })
        record("PV09")
        val current = capture("capture-two")
        assertFalse(screen.finish(denied))
        assertFalse(screen.deliver(denied) { error("PV13 old frame cannot send") })
        record("PV13")
        assertTrue(screen.deliver(current) { it.text == "截屏" })
        record("PV09")

        // 附图时没识别到文字：仍请求截屏，只发图片。
        for ((id, unheard) in listOf("silent" to NativeEvent.AsrResult("silent", false, "没有识别到内容，请重说"),
                                     "blank" to NativeEvent.AsrResult("blank", true, " "))) {
            talk = PetTalk(id)
            record("PV01")
            assertTrue(talk.started(id))
            record("PV03")
            assertTrue(talk.stop(HoldIntent.SCREEN))
            record("PV05")
            var token: String? = null
            deliverPetResult(unheard, talk.destinationFor(id)!!,
                send = { error("a screenshot turn must not send voice alone") },
                capture = { token = screen.begin(it) },
                tidy = { error("a screenshot turn must not tidy") },
                fail = { error("no text must still request the screenshot: $it") })
            record("PV07")
            assertTrue(screen.deliver(token) { it.id == id && it.text.isEmpty() })
            record("PV09")
        }

        fun finishWithTidy(id: String, text: String): (Result<String>) -> Unit {
            talk = PetTalk(id)
            record("PV01")
            assertTrue(talk.started(id))
            record("PV03")
            assertTrue(talk.stop(HoldIntent.TIDY))
            record("PV05")
            val result = NativeEvent.AsrResult(id, true, text)
            val destination = talk.destinationFor(result.id)
            assertEquals(HoldIntent.TIDY, destination)
            deliverPetResult(result, destination!!,
                send = { error("tidy must not send to the conversation") },
                capture = { error("tidy must not request a screenshot") },
                tidy = { dictation.start(it) },
                fail = { error("recognized text must reach tidy") })
            record("PV15")
            return tidyCallbacks.removeFirst()
        }
        val written = finishWithTidy("tidy-written", "原话")
        assertEquals("整理中…", shown.last())
        written(Result.success("整理稿"))
        assertEquals("整理稿", dictation.copied)
        assertEquals("整理稿 · 已复制", shown.last())
        record("PV16")

        val blank = finishWithTidy("tidy-blank", "还是原话")
        blank(Result.success(" "))
        assertEquals("还是原话", dictation.copied)
        assertTrue(shown.last().contains("原文"))
        record("PV17")

        val late = finishWithTidy("tidy-stale", "上一轮")
        val copiedBefore = copied.toList()
        val shownBefore = shown.toList()
        dictation.cancel()
        talk = PetTalk("fresh")
        record("PV18")
        late(Result.success("迟到的整理"))
        record("PV19")
        assertEquals(copiedBefore, copied)
        assertEquals(shownBefore, shown)

        val verifier = ProcessBuilder("node", System.getProperty("reduction.petVoiceCheck"), observed.toString())
            .redirectErrorStream(true).start()
        val output = verifier.inputStream.bufferedReader().use { it.readText() }
        assertEquals("docs/platform/android/pet-voice.md $output", 0, verifier.waitFor())
    }

    @Test fun onlyReleaseCanAuthorizeTheMatchingTranscript() {
        val talk = PetTalk("one")
        assertTrue(talk.holding)
        assertNull(talk.destinationFor("one"))
        assertTrue(talk.started("one"))
        assertTrue(talk.stop(HoldIntent.SCREEN))
        assertFalse(talk.holding)
        assertFalse(talk.stop(HoldIntent.SEND))
        assertNull(talk.destinationFor("old"))
        assertTrue(talk.destinationFor("one") == HoldIntent.SCREEN)
    }

    @Test fun cancellationCannotBeReversedByALateRelease() {
        val talk = PetTalk("one")
        assertFalse(talk.stop(HoldIntent.CANCEL))
        assertFalse(talk.stop(HoldIntent.SEND))
        assertNull(talk.destinationFor("one"))
    }

    @Test fun releaseIntentUsesTheLastPointerPosition() {
        assertEquals(HoldIntent.SEND, holdIntent(0f, 0f, 60))
        assertEquals(HoldIntent.CANCEL, holdIntent(0f, -60f, 60))
        assertEquals(HoldIntent.TIDY, holdIntent(0f, 60f, 60))
        assertEquals(HoldIntent.SCREEN, holdIntent(-60f, 0f, 60))
        assertEquals(HoldIntent.SCREEN, holdIntent(60f, 0f, 60))
        assertEquals(HoldIntent.CANCEL, holdIntent(-59f, -60f, 60))
        assertEquals(HoldIntent.SEND, holdIntent(-59f, -59f, 60))
        assertEquals(HoldIntent.SCREEN, holdIntent(-80f, -60f, 60))
        assertEquals(HoldIntent.CANCEL, holdIntent(-60f, -80f, 60))
        assertEquals(HoldIntent.TIDY, holdIntent(80f, 120f, 60))
        assertEquals(HoldIntent.CANCEL, holdIntent(60f, -60f, 60))
        assertEquals(setOf("发送", "取消", "附图", "整理"), HoldIntent.entries.map { it.word }.toSet())
        assertEquals(4, HoldIntent.entries.map { it.mark }.toSet().size)
    }

    @Test fun pullingOutThenReleasingTriggersNothing() {
        val touch = PetTouch(10f)
        assertTrue(touch.down(100f, 100f, parked = true, armLongPress = true))
        assertEquals(PetTouchPhase.PRESS, touch.phase)
        assertTrue(touch.move(70f, 100f, armLongPress = true))
        assertEquals(PetTouchPhase.DRAG, touch.phase)
        assertTrue(touch.pulledOut)
        assertEquals(PetTouchPhase.DRAG, touch.up())
        assertEquals(PetTouchPhase.IDLE, touch.phase)
        assertFalse(touch.longPress())
        assertEquals(PetTouchPhase.IDLE, touch.phase)
        assertTrue(touch.dx == 0f && touch.dy == 0f)
    }

    @Test fun pullingPetOutTriggersLightHapticFeedbackOnce() {
        val feedback = mutableListOf<PetHaptic>()
        val touch = PetTouch(10f) { feedback.add(it) }
        assertTrue(touch.down(100f, 100f, parked = true, armLongPress = true))
        assertFalse(touch.move(95f, 100f, armLongPress = true))
        assertTrue(feedback.isEmpty())
        assertTrue(touch.move(70f, 100f, armLongPress = true))
        assertEquals(listOf(PetHaptic.PULL_OUT), feedback)
        assertEquals(HapticFeedbackConstants.CLOCK_TICK, feedback.single().feedback)
        touch.move(60f, 100f, armLongPress = true)
        assertTrue(touch.longPress())
        touch.up()
        assertEquals(1, feedback.size)
    }

    @Test fun recordingStartTriggersStrongerHapticFeedbackOnce() {
        val feedback = mutableListOf<PetHaptic>()
        val touch = PetTouch(10f) { error("Pressing the pet must not trigger $it") }
        assertTrue(touch.down(100f, 100f, parked = false, armLongPress = true))
        assertTrue(touch.longPress())
        assertTrue(feedback.isEmpty())
        val talk = PetTalk("voice") { feedback.add(it) }
        assertTrue(talk.started("voice"))
        assertEquals(listOf(PetHaptic.RECORDING_START), feedback)
        assertEquals(HapticFeedbackConstants.LONG_PRESS, feedback.single().feedback)
        assertNotEquals(PetHaptic.PULL_OUT.feedback, PetHaptic.RECORDING_START.feedback)
        assertFalse(talk.started("voice"))
        assertTrue(talk.stop(HoldIntent.SEND))
        assertEquals(1, feedback.size)
        val cancelled = PetTalk("cancel") { feedback.add(it) }
        assertFalse(cancelled.stop(HoldIntent.CANCEL))
        assertEquals(1, feedback.size)
    }

    @Test fun recordingStateNoLongerHasAGreenHalo() {
        val source = File(requireNotNull(System.getProperty("reduction.petOverlaySource"))).readText()
        listOf("halo", "RadialGradient", "recordingGlow", "140, 232, 190").forEach { removed ->
            assertFalse("Recording halo remnant must be removed: $removed", source.contains(removed))
        }
    }

    @Test fun pullingOutThenHoldingEntersRecording() {
        val touch = PetTouch(10f)
        assertTrue(touch.down(100f, 100f, parked = true, armLongPress = true))
        assertTrue(touch.move(70f, 100f, armLongPress = true))
        assertEquals(PetTouchPhase.DRAG, touch.phase)
        assertTrue(touch.longPress())
        assertEquals(PetTouchPhase.TALK, touch.phase)
        assertTrue(touch.holding)
        assertEquals(PetTouchPhase.TALK, touch.up())
        assertEquals(PetTouchPhase.IDLE, touch.phase)
    }

    @Test fun draggingAnExpandedPetCannotStartRecording() {
        val touch = PetTouch(10f)
        touch.down(100f, 100f, parked = false, armLongPress = true)
        assertFalse(touch.move(70f, 100f, armLongPress = true))
        assertEquals(PetTouchPhase.DRAG, touch.phase)
        assertFalse(touch.pulledOut)
        assertFalse(touch.longPress())
        assertEquals(PetTouchPhase.DRAG, touch.phase)
    }

    @Test fun tidySuccessFailureAndBlankCopyTheRightText() {
        fun run(result: Result<String>): Triple<PetDictation, List<String>, List<String>> {
            val copied = mutableListOf<String>()
            val shown = mutableListOf<String>()
            var callback: ((Result<String>) -> Unit)? = null
            val dictation = PetDictation(
                tidy = { _, done -> callback = done },
                copy = { copied.add(it) },
                show = { shown.add(it) }
            )
            dictation.start("原话")
            assertEquals(PetDictation.Phase.TIDYING, dictation.phase)
            assertEquals("整理中…", shown.last())
            callback!!(result)
            assertEquals(PetDictation.Phase.IDLE, dictation.phase)
            return Triple(dictation, copied, shown)
        }
        val (written, writtenCopy, writtenShow) = run(Result.success("整理稿"))
        assertEquals("整理稿", written.copied)
        assertEquals(listOf("整理稿"), writtenCopy)
        assertEquals("整理稿 · 已复制", writtenShow.last())

        val (failed, failedCopy, failedShow) = run(Result.failure(IllegalStateException("offline")))
        assertEquals("原话", failed.copied)
        assertEquals(listOf("原话"), failedCopy)
        assertTrue(failedShow.last().contains("原文"))

        val (blank, blankCopy, blankShow) = run(Result.success(" \n "))
        assertEquals("原话", blank.copied)
        assertEquals(listOf("原话"), blankCopy)
        assertTrue(blankShow.last().contains("原文"))
    }

    @Test fun recognitionFailureDoesNotTouchClipboard() {
        val copied = mutableListOf<String>()
        val shown = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val dictation = PetDictation(
            tidy = { _, _ -> error("recognition failure must not call tidy") },
            copy = { copied.add(it) },
            show = { shown.add(it) }
        )
        deliverPetResult(NativeEvent.AsrResult("bad", false, "识别失败：网络不通"), HoldIntent.TIDY,
            send = { error("no send") },
            capture = { error("no capture") },
            tidy = { dictation.start(it) },
            fail = { failures.add(it) })
        assertEquals(PetDictation.Phase.IDLE, dictation.phase)
        assertTrue(copied.isEmpty())
        assertTrue(shown.isEmpty())
        assertEquals(listOf("识别失败：网络不通"), failures)

        deliverPetResult(NativeEvent.AsrResult("empty", true, " "), HoldIntent.TIDY,
            send = { error("no send") },
            capture = { error("no capture") },
            tidy = { dictation.start(it) },
            fail = { failures.add(it) })
        assertTrue(copied.isEmpty())
        assertEquals("没有识别到内容", failures.last())
    }

    @Test fun sharedTidyUsesTheDictationPromptAndAssistantModel() {
        val roles = AppSettings().roleModels
        val api = ModelApi("https://api.deepseek.com/v1", "assistant-fixture", "fixture-key")
        val settings = AppSettings(roleModels = RoleModels(
            roles.assistant.copy(plugin = "deepseek", apis = roles.assistant.apis + ("deepseek" to api)),
            roles.orchestrator, roles.worker))
        var captured: ChatRequest? = null
        val gateway = TestChatGateway { request, emit ->
            captured = request
            emit(ChatStreamEvent.Content("  整理后\n\n文字  "))
        }
        assertEquals("整理后 文字", tidyDictation(gateway, settings, "整理提示词", "原话"))
        val request = captured!!
        assertEquals("assistant-fixture", request.model)
        assertEquals("fixture-key", request.apiKey)
        assertEquals("deepseek", request.modelPlugin)
        assertEquals(0.2, request.temperature, 0.0)
        assertTrue(request.tools.isEmpty())
        assertEquals(listOf(Role.SYSTEM, Role.USER), request.messages.map { it.role })
        assertEquals("整理提示词", request.messages[0].content)
        assertEquals("原话", request.messages[1].content)
        val failed = runCatching {
            tidyDictation(TestChatGateway { _, emit -> emit(ChatStreamEvent.Failure("离线")) }, settings, "整理提示词", "原话")
        }
        assertTrue(failed.isFailure)
    }

    @Test fun staleTidyResultCannotOverwriteANewRound() {
        val copied = mutableListOf<String>()
        val shown = mutableListOf<String>()
        var late: ((Result<String>) -> Unit)? = null
        val dictation = PetDictation(
            tidy = { _, done -> late = done },
            copy = { copied.add(it) },
            show = { shown.add(it) }
        )
        dictation.start("上一轮")
        dictation.cancel()
        late!!(Result.success("迟到的整理"))
        assertEquals(PetDictation.Phase.IDLE, dictation.phase)
        assertTrue(copied.isEmpty())
        assertEquals(listOf("整理中…"), shown)
    }
}
