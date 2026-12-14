import fs from 'node:fs';
import path from 'node:path';

// Deliberately synthetic: this tree tests the layout checker, not Reduction behavior.
export function writeLayoutControl(root) {
  const put = (name, body) => {
    const target = path.join(root, name);
    fs.mkdirSync(path.dirname(target), {recursive: true});
    fs.writeFileSync(target, body + '\n');
  };
  const chat = 'plugin/standard/chat/src/';
  const sources = {
    'conversation/Conversation.kt': 'class Conversation { fun submit(text: String) = text.isNotBlank() }',
    'conversation/ChatController.kt': 'class ChatController { fun send(text: String) = text.trim() }',
    'conversation/WorkspaceNotification.kt': 'fun Conversation.acceptWorkspaceNotification(text: String) = submit(text)',
    'conversation/WorkspaceConfirmation.kt': 'fun confirmationInReply(text: String): String? = text.takeIf { it.isNotBlank() }',
    'context/ContextBudget.kt': 'class ContextBudget { fun remaining(used: Int) = 100 - used }',
    'context/ContextCheckpoint.kt': 'class ContextCheckpoint { fun valid(version: Int) = version > 0 }',
    'prompt/SystemPrompt.kt': 'object SystemPrompt { fun build(name: String) = name.trim() }',
    'diagnostics/ConversationDiagnostics.kt': 'class ConversationDiagnostics { fun inspect(id: String) = id.isNotBlank() }',
  };
  for (const [name, body] of Object.entries(sources)) put(chat + name, 'package fixture.chat\n' + body);
  put('plugin/harness/shared/src/TaskAnswerDelivery.kt',
    'package fixture.company\nclass TaskAnswerDelivery(private val orders: Orders) {\n' +
    ' fun pendingDeliveries() = orders.pendingDeliveries()\n' +
    ' fun deliverAll() { pendingDeliveries().forEach { deliver(it) } }\n' +
    ' fun deliver(answer: Answer) { if (answer.submit()) orders.finishDelivery(answer.version) }\n}');
  // The shared assembly creates the harness; the host only receives it and delegates to it.
  put('app/desktop-common/src/host/ConversationAssembly.kt',
    'package fixture.desktopcommon.host\nclass ConversationAssembly {\n' +
    ' fun open(): DesktopTaskHarness {\n' +
    '  val context = PluginContext()\n' +
    '  val plugin = pluginHost.create(PluginKind.HARNESS, "workspace", context) as DesktopHarnessPlugin\n' +
    '  return plugin.create(context)\n }\n}');
  put('app/desktop-host/src/host/Desktop.kt',
    'package fixture.desktopcommon.host\nclass Desktop {\n' +
    ' private val assembly = ConversationAssembly()\n' +
    ' fun resume() {\n' +
    '  val harness = assembly.open()\n' +
    '  harness.deliverQueuedAnswers()\n }\n}');
  // The concrete harness chain lives behind the plugin, not in the host or the assembly.
  put('app/desktop-superagent-host/src/host/SuperAgentHarnessPlugin.kt',
    'package fixture.desktopsuperagent.host\nclass SuperAgentHarnessPlugin : DesktopHarnessPlugin {\n' +
    ' fun provide(questionFile: File) = desktopSuperAgentHarness(questionFile, { null }, { a, b, c, d -> false }) { Runtime() }\n}');
  put('app/desktop-superagent-host/src/host/DesktopSuperAgentProvider.kt',
    'package fixture.desktopsuperagent.host\nfun desktopSuperAgentHarness(questionFile: File): DesktopTaskHarness {\n' +
    ' val harness = SuperAgentHarness(questionFile, { null }, { a, b, c, d -> false }) { Runtime() }\n' +
    ' return object : DesktopTaskHarness, TaskHarness by harness, FolderTaskFacts by harness.runtime {}\n}');
  put('app/desktop-superagent-host/src/host/WorkspaceDatabases.kt',
    'package fixture.desktopsuperagent.host\nfun <R> SuperAgentHarness(questionFile: File) =\n' +
    ' com.mindtravel.reduction.plugin.harness.superagent.runtime.host.SuperAgentHarness(com.mindtravel.reduction.plugin.harness.shared.QuestionStore(JdbcLedger(questionFile)))');
  put('plugin/harness/superagent/runtime/src/host/SuperAgentHarness.kt',
    'package fixture.superagent\nimport fixture.company.TaskAnswerDelivery\nimport fixture.company.QuestionStore\n' +
    'class SuperAgentHarness(private val assistantQuestions: QuestionStore) {\n' +
    ' private val answerDelivery = TaskAnswerDelivery(assistantQuestions, { true }, { a, b, c, d -> false })\n' +
    ' override fun deliverQueuedAnswers() = answerDelivery.deliverAll()\n}');
  put('plugin/standard/cards/src/model/PdfTranslation.kt',
    'package com.mindtravel.reduction.plugin.standard.cards.model\nclass PdfTranslation { fun translate(text: String) = text.trim() }');
  put('plugin/standard/cards/src/model/CardConflictReview.kt',
    'package com.mindtravel.reduction.plugin.standard.cards.model\nfun reviewCardConflict(text: String) = text.trim()');
  // Each declaration sits in the runtime module that owns it in the repository.
  const runtimeOwned = {
    'runtime/chat/src/ChatSession.kt': ['runtime.chat', 'class ChatSession { fun run() = Unit }'],
    'runtime/chat/src/ChatEngine.kt': ['runtime.chat', 'interface ChatEngine { fun run() }'],
    'runtime/chat/src/ChatCallbacks.kt': ['runtime.chat', 'interface ChatCallbacks { fun onToken(text: String) }'],
    'runtime/tool/src/registry/ToolRegistry.kt': ['runtime.tool.registry', 'class ToolRegistry { fun names() = emptyList<String>() }'],
    'runtime/tool/src/registry/LongResults.kt': ['runtime.tool.registry', 'object LongResults { fun keep(text: String) = text }'],
    'runtime/model/src/ChatGateway.kt': ['runtime.model', 'interface ChatGateway { fun stream(request: ChatRequest) }'],
    'runtime/model/src/ChatModel.kt': ['runtime.model', 'data class ChatRequest(val text: String)'],
  };
  for (const [file, [scope, body]] of Object.entries(runtimeOwned))
    put(file, 'package com.mindtravel.reduction.' + scope + '\n' + body);
  put('runtime/lifecycle/src/loop/ToolCallAccumulator.kt',
    'package com.mindtravel.reduction.runtime.lifecycle.loop\nclass ToolCallAccumulator { fun append(text: String) = text }');
  put('runtime/chat/build.gradle.kts', 'plugins { kotlin("jvm") }\ndependencies { api(project(":runtime:api")) }');
  put('plugin/harness/superagent/runtime/build.gradle.kts', 'plugins { kotlin("jvm") }\ndependencies { api(project(":runtime:api")) }');
  put('data/build.gradle.kts', 'plugins { kotlin("jvm") }\nkotlin {\n' +
    ' sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }\n}');
  for (const name of ['storage', 'files', 'sync']) put('data/src/' + name + '/Entry.kt',
    'package fixture.' + name + '\nclass Entry { fun value() = 1 }');
  put('plugin/standard/voice/src/Speech.kt', 'package com.mindtravel.reduction.plugin.standard.voice\nclass SpeechController { fun speak(text: String) = Unit }');
  put('plugin/standard/ui/src/View.kt', 'package fixture.ui\nclass View { fun show() = Unit }');
  return root;
}
