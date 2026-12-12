/* Port of pinned SuperAgent errors.ts/reasons.ts; MIT, see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.core

private val userErrors = mapOf(
    "unknownTicket" to ("missing" to "Unknown ticket"),
    "unknownProblem" to ("missing" to "Unavailable Eval not found"),
    "unknownTrigger" to ("missing" to "Unknown trigger"),
    "unknownAssignment" to ("missing" to "Unknown assignment"),
    "unknownBlock" to ("missing" to "Unknown settings block: {block}"),
    "unknownPromptRevision" to ("missing" to "Unknown prompt revision {revision}"),
    "unknownPromptPart" to ("refused" to "Unknown built-in prompt part {part}"),
    "ticketEnded" to ("refused" to "Ticket has ended"),
    "assignmentEnded" to ("refused" to "Assignment has ended; a newer assignment owns this ticket"),
    "evalFinished" to ("refused" to "Eval {eval} has finished or a later eval replaced it; decide the trigger's current eval"),
    "notAdmissible" to ("refused" to "Trigger is not admissible: {reason}"),
    "notExplicit" to ("refused" to "An accept through orchestrator_route is for explicit requests from allowed senders; assess proactive candidates with orchestrator_eval and orchestrator_eval_decide"),
    "ticketStopped" to ("refused" to "A person stopped this ticket; new work needs an accept through orchestrator_route"),
    "mandateRevoked" to ("refused" to "The current policy no longer holds this ticket's mandate; new work needs an accept through orchestrator_route"),
    "notRetryable" to ("refused" to "Only an open ticket can be retried, and only when its worker last reported failed or blocked and no person has sent a message since, or when delivering an Input to its worker failed"),
    "sourceThread" to ("refused" to "This is the thread the ticket started on; it stays subscribed"),
    "followedThread" to ("refused" to "This thread is the ticket's own, such as its pull request's; it stays subscribed"),
    "notFollowing" to ("refused" to "This ticket does not follow that thread"),
    "questionWithResult" to ("refused" to "A question for a person cannot also be a ready result or an answer; report it separately"),
    "askerWithoutQuestion" to ("refused" to "The message that raised a question needs the question it raised"),
    "notAsker" to ("refused" to "A question must name the person's message that raised it, which reached this ticket"),
    "notAnswerable" to ("refused" to "An answer must name the person's question it answers, which reached this ticket"),
    "ackEnded" to ("refused" to "Ticket ended; do not acknowledge historical requests"),
    "notReached" to ("refused" to "Trigger does not belong to this worker"),
    "handedBack" to ("refused" to "This ticket handed that trigger back already"),
    "handedBackHere" to ("refused" to "The worker of this ticket handed that trigger back as beyond it: accept it as new work, attach it to another ticket, or ignore it"),
    "workerDecides" to ("refused" to "This message reached ticket {tickets} on its thread: its worker decides whether it belongs there and hands back what does not, which then arrives as a candidate. Only a stop goes through orchestrator_route, with kind stop"),
    "ackNoChannel" to ("refused" to "Acknowledgement requires an assigned human source message"),
    "ackNotPerson" to ("refused" to "Use the original human trigger, not a bot, CI or worker report"),
    "notReady" to ("refused" to "Ticket is not ready for delivery. Keep progress internal and wait for a verified ready report; do not relabel progress as an answer or send it through another channel."),
    "notAttention" to ("refused" to "Attention requires the ticket's current attention question in human_action. Routine unfinished work stays internal."),
    "notQuestion" to ("refused" to "An answer must target the original human question, not a worker report or automated trigger"),
    "noAnswer" to ("refused" to "No worker answer is ready for this human trigger. Wait for the worker's report, or request one with orchestrator_ticket_request_status, which acts only on a worker that reported waiting; ordinary progress cannot be relabelled as an answer."),
    "noChannel" to ("refused" to "No reply channel for this ticket or trigger"),
    "panelOnlyEnvironment" to ("refused" to "The execution environment (ticket directory, prepare command, blocked commands) can only be changed in the management panel"),
    "panelOnlyAccounts" to ("refused" to "Source fields that setup reads, such as account CLIs, can only be changed in the management panel"),
    "setupComplete" to ("refused" to "Setup is complete"),
    "modelUnavailable" to ("refused" to "The {block} model is not available: {error}"),
    "promptTooLong" to ("refused" to "Prompt configuration exceeds {limit} characters"),
    "promptPlaceholders" to ("refused" to "The “{part}” template must keep {placeholders}, which the system fills in"),
    "promptPartEmpty" to ("refused" to "The “{part}” part cannot be empty; reset it to follow its built-in text"),
    "sourceNotInstalled" to ("refused" to "The {source} Source kind is not installed"),
    "noLabels" to ("refused" to "This Source has no names to refresh"),
    "nothingToSync" to ("refused" to "The {source} Source's part of the Policy has nothing to sync from, or the Source is off or waiting for setup")
)

private val reasonTemplates = mapOf(
    "said" to "{text}",
    "timeout" to "Assessment timed out",
    "policyChanged" to "Policy changed during assessment",
    "noAdmissible" to "No admissible trigger",
    "startedTicket" to "Already started ticket {ticket}",
    "acceptedBefore" to "Trigger {trigger} was accepted before",
    "routed" to "Routed to ticket {ticket}",
    "explicitRouted" to "Explicit request from an allowed sender routed by the orchestrator",
    "humanStop" to "Human asked to stop",
    "legacyImport" to "Imported from the pre-domain-model task record",
    "forwarded" to "Forwarded to the worker of the Ticket already on this Thread",
    "senderNotMember" to "The sender is not on the Source's list",
    "retried" to "Retried by a person",
    "hostRestarted" to "dsh-superagent restarted",
    "stopUnknown" to "Stop target is unknown or already ended",
    "stopNotExplicit" to "A stop needs an explicit request from a sender on the list",
    "directionUnsettled" to "Implementation intent or target direction is not established, or a product/design decision is still required",
    "noRuleMatched" to "No enabled admission rule matched",
    "ignoredFromCard" to "Ignored from its card, without a rule assessment",
    "observed" to "Observe mode: would accept ({text})"
)

private val placeholder = Regex("\\{(\\w+)\\}")
private fun format(template: String, values: Map<String, String>): String =
    placeholder.replace(template) { values[it.groupValues[1]] ?: it.value }

class UserError(val code: String, val values: Map<String, String> = emptyMap()) :
    RuntimeException(format(requireNotNull(userErrors[code]) { "Unknown core error: $code" }.second, values)) {
    val missing = userErrors.getValue(code).first == "missing"
}
fun said(text: String) = Reason("said", mapOf("text" to text))
fun reasonText(reason: Reason): String {
    val text = format(reasonTemplates[reason.code] ?: reason.code, reason.values.orEmpty())
    return reason.triggerId?.takeIf { it.isNotEmpty() }?.let { "$it: $text" } ?: text
}
fun reasonText(reasons: List<Reason>): String = reasons.joinToString("; ", transform = ::reasonText)
