package com.mindtravel.reduction.superagent.contract

import com.mindtravel.reduction.superagent.core.*
import com.mindtravel.reduction.superagent.core.Thread as AgentThread
import org.json.JSONArray
import org.json.JSONObject

/** Shared test-only driver. It maps initial configuration and inputs, never reads expected results. */
class KotlinReplaySession(initial: JSONObject, val repo: Repositories = MemoryRepositories()) : SuperAgentCoreReplayContract.ReplaySession {
    private var clock = initial.getString("clock")
    private val policyState = JSONObject(initial.getJSONObject("policy").toString())
    private val sourceScope = initial.getJSONObject("sourceScope")
    private val observedTriggerIds = sortedSetOf<String>()
    private val ports = JSONObject().also { out ->
        listOf("assessments", "released", "starts", "deliveries", "stops", "sent", "withdrawn", "gates", "revalidations")
            .forEach { out.put(it, JSONArray()) }
    }
    private class PreparationFailure(message: String) : RuntimeException(message)
    private val policy = object : Policy {
        override val version get() = policyState.getString("version")
        override val paused get() = policyState.getBoolean("paused")
        override val evalTimeoutMs get() = policyState.getLong("evalTimeoutMs")
        override fun gate(trigger: Trigger, thread: AgentThread, tickets: List<Ticket>): GateResult {
            ports.getJSONArray("gates").put(trigger.id)
            val value = policyState.getJSONObject("gateResult")
            return GateResult(value.getBoolean("admissible"), value.optionalText("strength"),
                value.optJSONObject("basis")?.let(::nativeData), value.optionalText("reason"))
        }
        override fun revalidate(mandate: Mandate): Boolean {
            ports.getJSONArray("revalidations").put(mandate.toJson())
            return policyState.getBoolean("revalidateResult")
        }
        override fun admitsInferred(rules: List<String>) = policyState.getBoolean("admitsInferredResult")
    }
    private val preparationFailure = initial.optionalText("prepareTicketFailure")
    val engine = Engine(EngineOptions(
        repo = repo, now = { clock }, policy = { policy },
        scope = SourceScope { _, _ -> ScopeResult(sourceScope.getBoolean("listened"), sourceScope.optBoolean("observed"),
            sourceScope.optionalText("row"), sourceScope.optionalText("reason")) },
        assessor = object : Assessor {
            override fun request(candidate: Candidate) {
                ports.getJSONArray("assessments").put(obj("evalId" to candidate.evalId, "threadKey" to candidate.thread.key,
                    "triggerIds" to candidate.triggers.map { it.id }, "strength" to candidate.strength, "policyVersion" to candidate.policyVersion))
            }
            override fun release(evalId: String) { ports.getJSONArray("released").put(evalId) }
        },
        executor = object : Executor {
            override fun start(ticket: Ticket, assignment: Assignment) {
                ports.getJSONArray("starts").put(obj("ticketId" to ticket.id, "assignmentId" to assignment.id))
            }
            override fun deliver(ticket: Ticket, assignment: Assignment) {
                ports.getJSONArray("deliveries").put(obj("ticketId" to ticket.id, "assignmentId" to assignment.id))
            }
            override fun stop(ticket: Ticket, assignment: Assignment, reason: String) {
                ports.getJSONArray("stops").put(obj("ticketId" to ticket.id, "assignmentId" to assignment.id, "reason" to reason))
            }
        },
        outbox = object : Outbox {
            override fun send(message: OutboundMessage) { ports.getJSONArray("sent").put(message.toJson()) }
            override fun status(id: String): String? {
                val sent = ports.getJSONArray("sent")
                return if ((0 until sent.length()).any { sent.getJSONObject(it).getString("id") == id }) "pending" else null
            }
            override fun withdraw(id: String) { ports.getJSONArray("withdrawn").put(id) }
        },
        prepareTicket = preparationFailure?.let { text -> { _, _ -> throw PreparationFailure(text) } }
    ))

    override fun setTime(isoTime: String) { clock = isoTime }
    override fun close() { (repo as? AutoCloseable)?.close() }
    override fun invoke(method: String, arguments: JSONArray): JSONObject {
        fun string(index: Int) = arguments.getString(index)
        fun strings(index: Int) = arguments.getJSONArray(index).let { a -> (0 until a.length()).map { a.getString(it) } }
        fun optional(index: Int): String? = if (arguments.length() > index && !arguments.isNull(index)) string(index) else null
        try {
            val value: Any? = when (method) {
                "setPolicy" -> arguments.getJSONObject(0).let { changes ->
                    for (key in changes.keys()) policyState.put(key, changes.get(key)); Unit
                }
                "ticketStage" -> ticketStage(Ticket.fromJson(arguments.getJSONObject(0)))
                "canRetry" -> canRetry(Ticket.fromJson(arguments.getJSONObject(0)))
                "receive" -> Trigger.fromJson(arguments.getJSONObject(0)).let {
                    observedTriggerIds.add(it.id); engine.receive(it)
                }
                "evaluateDue" -> engine.evaluateDue()
                "decide" -> engine.decide(string(0), outcome(arguments.getJSONObject(1)))
                "candidate" -> engine.candidate(string(0))
                "candidateDelivered" -> engine.candidateDelivered(string(0))
                "assignmentStarted" -> engine.assignmentStarted(string(0), string(1))
                "inputsDelivered" -> engine.inputsDelivered(string(0), string(1), strings(2))
                "inputsRead" -> engine.inputsRead(string(0), strings(1))
                "turnEnded" -> engine.turnEnded(string(0), string(1))
                "deliveryFailed" -> engine.deliveryFailed(string(0), string(1), string(2))
                "report" -> arguments.getJSONObject(1).let { report ->
                    engine.report(string(0), WorkerReport(report.getString("state"), report.getString("summary"),
                        report.optionalText("question"), report.has("question"), report.optionalText("askedBy"), report.optionalText("answers")))
                }
                "stopTicket" -> engine.stopTicket(string(0), optional(1))
                "retryTicket" -> engine.retryTicket(string(0))
                "reevaluate" -> engine.reevaluate(string(0))
                "bindThread" -> engine.bindThread(string(0), ThreadRef.fromJson(arguments.getJSONObject(1)), arguments.getBoolean(2))
                "threadClosed" -> engine.threadClosed(ThreadRef.fromJson(arguments.getJSONObject(0)), string(1), string(2))
                "followForContext" -> engine.followForContext(string(0), ThreadRef.fromJson(arguments.getJSONObject(1)))
                "handback" -> engine.handback(string(0), string(1), string(2))
                "attach" -> engine.attach(string(0), string(1), optional(2))
                "note" -> engine.note(string(0), string(1))
                "policyChanged" -> {
                    val raw = arguments.optJSONObject(2)
                    val effects = raw?.keys()?.asSequence()?.associateWith { nativeData(raw.getJSONObject(it)) } ?: emptyMap()
                    engine.policyChanged(string(0), string(1), effects)
                }
                "assignmentInterrupted" -> engine.assignmentInterrupted(string(0), string(1))
                "requestStatus" -> engine.requestStatus(string(0))
                "dismiss" -> engine.dismiss(string(0))
                "unsubscribe" -> engine.unsubscribe(string(0))
                "markUnrelated" -> engine.markUnrelated(string(0), string(1), string(2))
                "reply" -> arguments.getJSONObject(0).let { r ->
                    engine.reply(ReplyRequest(r.getString("purpose"), r.getString("text"), r.optionalText("ticketId"),
                        r.optionalText("triggerId"), r.optionalText("question")))
                }
                else -> error("Unimplemented replay mapping: $method")
            }
            return obj("result" to if (value == Unit) null else value)
        } catch (error: UserError) {
            return obj("error" to obj("name" to "Error", "code" to error.code, "message" to error.message))
        } catch (error: PreparationFailure) {
            return obj("error" to obj("name" to "Error", "message" to error.message))
        }
    }

    override fun snapshot(): JSONObject {
        val threads = repo.threads.list().sortedBy { it.key }
        return obj(
            "triggers" to observedTriggerIds.map { id -> obj("id" to id,
                "record" to repo.triggers.get(id), "disposition" to repo.triggers.disposition(id)) },
            "threads" to threads,
            "tickets" to repo.tickets.list().sortedBy { it.id }.map { record -> obj(
                "record" to record, "stage" to ticketStage(record), "canRetry" to canRetry(record), "waitsForPerson" to waitsForPerson(record)) },
            "decisions" to threads.flatMap { repo.decisions.byThread(it.key) }.sortedBy { it.id },
            "policy" to policyState, "ports" to ports
        )
    }
    private fun outcome(j: JSONObject): Outcome {
        val reason = when (val value = j.get("reason")) {
            is String -> AssessmentReason.Words(value)
            is JSONObject -> AssessmentReason.Structured(Reason.fromJson(value))
            else -> error("Invalid assessment reason")
        }
        val audit = j.optJSONObject("audit")?.let(::nativeData)
        val evalId = j.optionalText("evalId")
        return when (j.getString("kind")) {
            "accept" -> Outcome.Accept(j.getString("title"), j.getString("scope"), reason,
                j.optionalText("acknowledgement"), if (j.has("rules")) j.stringList("rules") else null,
                audit, j.optionalText("name"), j.optionalText("note"), evalId)
            "ignore" -> Outcome.Ignore(reason, audit, evalId)
            "unavailable" -> Outcome.Unavailable(reason, audit, evalId)
            "stop" -> Outcome.Stop(j.getString("ticketId"), reason, audit, evalId)
            else -> error("Invalid outcome kind")
        }
    }
    private fun obj(vararg values: Pair<String, Any?>): JSONObject = JSONObject().also { out ->
        values.forEach { (key, value) -> out.put(key, wireValue(value)) }
    }
}

private fun JSONObject.optionalText(key:String):String?=if(!has(key)||isNull(key))null else getString(key)
private fun JSONObject.stringList(key:String):MutableList<String> =
    optJSONArray(key)?.let{a->(0 until a.length()).map{a.getString(it)}.toMutableList()} ?: mutableListOf()
private fun nativeData(value:JSONObject):NativeData=value.keys().asSequence().associateWith { key->
    fun native(item:Any?):Any?=when(item){
        null,JSONObject.NULL->null
        is JSONObject->nativeData(item)
        is JSONArray->(0 until item.length()).map{native(item.get(it))}
        else->item
    }
    native(value.get(key))
}
private fun wireValue(value:Any?):Any=when(value){
    null->JSONObject.NULL
    is CoreRecord->value.toJson()
    is Map<*,*>->JSONObject().also{out->value.forEach{(key,item)->out.put(key.toString(),wireValue(item))}}
    is Iterable<*>->JSONArray().also{out->value.forEach{out.put(wireValue(it))}}
    else->value
}
