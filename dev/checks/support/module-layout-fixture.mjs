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
    'conversation/ChiefConfirmation.kt': 'fun confirmationInReply(text: String): String? = text.takeIf { it.isNotBlank() }',
    'reply/SpeechResponseSplitter.kt': 'class SpeechResponseSplitter { fun append(text: String) = text.trim() }',
    'reply/ReplyContent.kt': 'data class ReplyContent(val text: String)',
    'reply/ReplySpeechPolicy.kt': 'object ReplySpeechPolicy { fun shouldSpeak(enabled: Boolean) = enabled }',
    'context/ContextBudget.kt': 'class ContextBudget { fun remaining(used: Int) = 100 - used }',
    'context/ContextCheckpoint.kt': 'class ContextCheckpoint { fun valid(version: Int) = version > 0 }',
    'prompt/SystemPrompt.kt': 'object SystemPrompt { fun build(name: String) = name.trim() }',
    'diagnostics/ConversationDiagnostics.kt': 'class ConversationDiagnostics { fun inspect(id: String) = id.isNotBlank() }',
  };
  for (const [name, body] of Object.entries(sources)) put(chat + name, 'package fixture.chat\n' + body);
  put('plugin/harness/shared/src/TaskAnswerDelivery.kt',
    'package fixture.company\nclass TaskAnswerDelivery(private val orders: Orders) {\n' +
    ' fun resume() { orders.pendingDeliveries().forEach { deliver(it) } }\n' +
    ' fun deliver(answer: Answer) { if (answer.submit()) orders.finishDelivery(answer.version) }\n}');
  put('app/desktop-host/src/host/Desktop.kt',
    'package fixture.host\nimport fixture.company.TaskAnswerDelivery as Delivery\n' +
    'class Desktop(orders: Orders) { private val answers = Delivery(orders)\n fun resume() = answers.resume()\n}');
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
  put('app/assembly/build.gradle.kts', 'plugins { kotlin("jvm") }\ndependencies { api(project(":runtime:api")) }');
  put('data/build.gradle.kts', 'plugins { kotlin("jvm") }\nkotlin {\n' +
    ' sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }\n}');
  for (const name of ['storage', 'files', 'sync']) put('data/src/' + name + '/Entry.kt',
    'package fixture.' + name + '\nclass Entry { fun value() = 1 }');
  put('plugin/standard/voice/src/Speech.kt', 'package com.mindtravel.reduction.plugin.standard.voice\nclass SpeechController { fun speak(text: String) = Unit }');
  put('plugin/standard/ui/src/View.kt', 'package fixture.ui\nclass View { fun show() = Unit }');
  return root;
}
