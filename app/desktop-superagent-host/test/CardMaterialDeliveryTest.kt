package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.CardMaterialDelivery
import com.mindtravel.reduction.app.desktopsuperagent.superagent.CardMaterialHandover
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantReceiveResult
import com.mindtravel.reduction.plugin.harness.superagent.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.tool.workspace.FrozenMaterialReader
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A second handover from one piece of work must never disappear behind the engine's duplicate trigger. */
class CardMaterialDeliveryTest {
    @get:Rule val temporary = TemporaryFolder()

    private val reference = AssistantMessageRef("library", "conversation", "user-message")

    private fun receipt(result: AssistantReceiveResult) = AssistantIngressReceipt(
        AssistantWorkspaceRef("personal", "binding"), AssistantIngress.triggerId(reference),
        ThreadRef(AssistantIngress.SOURCE, "topic"), result
    )

    private fun delivery(root: File, submit: (AssistantMessageRef) -> AssistantIngressReceipt) =
        CardMaterialDelivery<String>(CardMaterialHandover(File(root, "card-handovers")), { it }) { _, reference -> submit(reference) }

    private fun readAll(materials: CardMaterialHandover, root: File, entry: CardMaterialHandover.Entry): List<JSONObject> {
        val objects = File(root, "personal/originals").apply { mkdirs() }
        materials.ensureObject(entry, objects)
        val selection = JSONObject().put("sources", JSONArray().put(JSONObject()
            .put("path", entry.title).put("sha256", entry.sha256).put("originalSize", entry.size)))
        val reader = FrozenMaterialReader(TaskOriginals(objects, File(root, "personal")), selection, {})
        return (0 until JSONArray(reader.read(JSONObject())).length()).map { index ->
            JSONObject(reader.read(JSONObject().put("index", index)))
        }
    }

    @Test fun aSecondHandoverIsRefusedAndTheFirstMaterialStaysReadable() {
        val root = temporary.newFolder("second")
        val text = "第一份材料\nbyte-identical"
        var submits = 0
        val materials = CardMaterialHandover(File(root, "card-handovers"))
        val target = CardMaterialDelivery<String>(materials, { it }) { _, _ -> submits++; receipt(AssistantReceiveResult.stored) }

        val delivered = target.deliver("research", reference, "实验室/整理", text)
        assertEquals("实验室/整理", delivered.getString("name"))
        submits = 0

        val refused = runCatching { target.deliver("research", reference, "实验室/更正", "second material") }
            .exceptionOrNull()
        assertTrue("second handover was not refused: $refused", refused is ToolProblem)
        assertTrue("refusal must tell the worker to send everything at once: ${refused?.message}",
            refused?.message.orEmpty().contains("一次"))
        assertEquals(0, submits)

        val entries = materials.find(reference.libraryId, reference.messageId)
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals(delivered.getString("sha256"), entry.sha256)
        assertEquals("实验室/整理", entry.name)
        assertEquals(text, File(root, "card-handovers/objects/" + entry.sha256).readText())

        val pages = readAll(materials, root, entry)
        assertEquals(1, pages.size)
        assertEquals(text, pages.single().getString("text"))
        assertEquals(entry.sha256, pages.single().getString("sha256"))
        assertTrue(entry.title, entry.title.startsWith("写卡材料-research-") && entry.title.contains("整理"))
    }

    /** TC06: the process stopped after the material was recorded and before personal was asked. */
    @Test fun sendingTheSameMaterialAgainFinishesADeliveryThatWasInterrupted() {
        val root = temporary.newFolder("interrupted")
        val materials = CardMaterialHandover(File(root, "card-handovers"))
        val crashed = CardMaterialDelivery<String>(materials, { it }) { _, _ -> error("process stopped before personal was asked") }
        assertTrue(runCatching { crashed.deliver("research", reference, "实验室/整理", "material") }.isFailure)
        assertEquals(1, materials.find(reference.libraryId, reference.messageId).size)

        var submits = 0
        val retried = CardMaterialDelivery<String>(materials, { it }) { _, _ -> submits++; receipt(AssistantReceiveResult.stored) }
            .deliver("research", reference, "实验室/整理", "material")
        assertEquals("material", retried.getString("status"))
        assertEquals(1, submits)
        assertEquals(1, materials.find(reference.libraryId, reference.messageId).size)

        // Personal had been asked before the stop: the same material is still a success, not a second work.
        val again = CardMaterialDelivery<String>(materials, { it }) { _, _ -> receipt(AssistantReceiveResult.duplicate) }
            .deliver("research", reference, "实验室/整理", "material")
        assertEquals(retried.getString("sha256"), again.getString("sha256"))
        assertEquals(1, materials.find(reference.libraryId, reference.messageId).size)

        // Different material for the same work is still refused and leaves the first intact.
        val other = runCatching { CardMaterialDelivery<String>(materials, { it }) { _, _ -> receipt(AssistantReceiveResult.stored) }
            .deliver("research", reference, "实验室/整理", "another text") }.exceptionOrNull()
        assertTrue("$other", other is ToolProblem)
        assertEquals("material", File(root, "card-handovers/objects/" + retried.getString("sha256")).readText())
    }

    @Test fun aDuplicateSubmitIsHandledExplicitlyAndLeavesNoOrphanMaterial() {
        val root = temporary.newFolder("duplicate")
        val materials = CardMaterialHandover(File(root, "card-handovers"))
        var submits = 0
        val target = CardMaterialDelivery<String>(materials, { it }) { _, _ -> submits++; receipt(AssistantReceiveResult.duplicate) }

        val refused = runCatching { target.deliver("research", reference, "实验室/整理", "material") }.exceptionOrNull()
        assertTrue("duplicate submit was not handled: $refused", refused is ToolProblem)
        assertTrue("duplicate submit must say personal already has this work: ${refused?.message}",
            refused?.message.orEmpty().contains("personal"))
        assertEquals(1, submits)
        assertTrue("a refused material must not be left behind as an orphan",
            materials.find(reference.libraryId, reference.messageId).isEmpty())
        assertFalse(File(root, "card-handovers/records").walkTopDown().any { it.isFile })
    }
}
