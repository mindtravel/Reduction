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
    'conversation/ChiefNotification.kt': 'fun Conversation.acceptChiefNotification(text: String) = submit(text)',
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
  const runtimeChat = {
    'chat/ChatSession.kt': 'class ChatSession { fun run() = Unit }',
    'chat/ChatEngine.kt': 'interface ChatEngine { fun run() }',
    'chat/ChatCallbacks.kt': 'interface ChatCallbacks { fun onToken(text: String) }',
    'tools/ToolRegistry.kt': 'class ToolRegistry { fun names() = emptyList<String>() }',
    'tools/LongResults.kt': 'object LongResults { fun keep(text: String) = text }',
    'model/chat/ChatGateway.kt': 'interface ChatGateway { fun stream(request: ChatRequest) }',
    'model/chat/ChatModel.kt': 'data class ChatRequest(val text: String)',
  };
  for (const [name, body] of Object.entries(runtimeChat)) {
    const scope = name.startsWith('model/') ? '.model' : name.startsWith('tools/') ? '.tools' : '';
    put('runtime/chat/src/' + name, 'package com.mindtravel.reduction.runtime.chat' + scope + '\n' + body);
  }
  put('runtime/lifecycle/src/loop/ToolCallAccumulator.kt',
    'package com.mindtravel.reduction.runtime.lifecycle.loop\nclass ToolCallAccumulator { fun append(text: String) = text }');
  put('runtime/chat/build.gradle.kts', 'plugins { kotlin("jvm") }\ndependencies { api(project(":runtime:api")) }');
  put('plugin/harness/legacy/host/build.gradle.kts', 'plugins { kotlin("jvm") }\ndependencies { api(project(":runtime:api")) }');
  put('app/assembly/build.gradle.kts', 'plugins { kotlin("jvm") }\ndependencies { api(project(":runtime:api")) }');
  put('data/build.gradle.kts', 'plugins { kotlin("jvm") }\nkotlin {\n' +
    ' sourceSets.named("main") { kotlin.setSrcDirs(listOf("storage/src", "files/src", "sync/src")) }\n}');
  for (const name of ['storage', 'files', 'sync']) put('data/' + name + '/src/Entry.kt',
    'package fixture.' + name + '\nclass Entry { fun value() = 1 }');
  put('plugin/standard/voice/src/Speech.kt', 'package com.mindtravel.reduction.plugin.standard.voice\nclass SpeechController { fun speak(text: String) = Unit }');
  put('plugin/standard/ui/src/View.kt', 'package fixture.ui\nclass View { fun show() = Unit }');
  return root;
}
