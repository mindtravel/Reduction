package com.mindtravel.reduction.hardware.pc

import com.mindtravel.reduction.feature.chat.model.tools.AgentActivity
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

class PcPublisher(
    private val gateway: PcGateway,
    private val scope: CoroutineScope,
    private val emit: (String) -> Unit
) {
    private val polling = AtomicBoolean()

    fun start(profile: PcProfile, project: String) {
        if (project.isBlank()) { emit(JSONObject().put("notice", "请先在设置中选定发布项目目录").toString()); return }
        if (!polling.compareAndSet(false, true)) {
            emit(JSONObject().put("notice", BUSY).toString())
            return
        }
        scope.launch(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val id = AgentActivity.begin("发布", "构建双端内部版", true)
            try {
                require(project.isNotBlank()) { "设置中的 pcProject 为空" }
                val response = gateway.exec(profile, launchCommand(project)).trim()
                check(response == "STARTED") { response.ifBlank { "发布启动失败" } }
                while (true) {
                    val snapshot = gateway.exec(profile, readCommand)
                    val data = parse(snapshot, started)
                    AgentActivity.progress(id, data.getString("version"), data.getString("step"))
                    emit(data.toString())
                    if (!data.getBoolean("active")) break
                    delay(1_000)
                }
            } catch (e: Exception) {
                emit(JSONObject().put("active", false).put("step", "失败").put("log", e.message).toString())
            } finally {
                AgentActivity.end(id)
                polling.set(false)
            }
        }
    }

    companion object {
        const val BUSY = "已有发布正在执行"
        private const val LOG = "~/reduction-agents/logs/publish.log"
        private val stages = mapOf("== tests and lint" to "测试与 lint", "== build" to "构建",
            "== upload" to "上传", "== live check" to "线上校验")
        private val versionLine = Regex("""^== .* -> ([0-9.]+) .*""")

        internal fun launchCommand(project: String): String {
            val homeRelative = project.startsWith("~/")
            val quoted = "'" + project.removePrefix("~/").replace("'", "'\"'\"'") + "'"
            val path = if (homeRelative) "~/$quoted" else quoted
            return """
                cd -- $path || exit 1
                channel_script=dev/release/channels.sh
                if [ ! -f "${'$'}channel_script" ]; then channel_script=tools/release/channels.sh; fi
                [ -f "${'$'}channel_script" ] || { echo '内部构建脚本不存在：dev/release/channels.sh'; exit 1; }
                mkdir -p ~/reduction-agents/logs || exit 1
                exec 9>$LOG.lock
                flock -n 9 || { echo '$BUSY'; exit 1; }
                : > $LOG || exit 1
                nohup sh -c 'bash "$1" internal; printf "\nPUBLISH_EXIT %s\n" "$?"' publish "${'$'}channel_script" </dev/null >>$LOG 2>&1 &
                echo STARTED
            """.trimIndent()
        }

        private val readCommand = """
            test -f $LOG || { echo '发布日志不存在'; exit 1; }
            grep '^== ' $LOG | tail -n 8
            echo LOG_TAIL
            tail -n 15 $LOG
        """.trimIndent()

        internal fun parse(snapshot: String, started: Long): JSONObject {
            val lines = snapshot.lines()
            val marker = lines.indexOf("LOG_TAIL")
            check(marker >= 0) { snapshot }
            val headers = lines.take(marker)
            val tail = lines.drop(marker + 1).dropLastWhile { it.isEmpty() }
            val exit = tail.lastOrNull()?.let {
                Regex("""PUBLISH_EXIT (\d+)""").matchEntire(it)?.groupValues?.get(1)?.toInt()
            }
            val step = when (exit) {
                null -> headers.mapNotNull { stages[it] }.lastOrNull() ?: "准备"
                0 -> "完成"
                else -> "失败"
            }
            return JSONObject().put("active", exit == null).put("startedAt", started)
                .put("number", started).put("kind", "发布").put("title", "构建双端内部版")
                .put("step", step).put("version", headers.firstNotNullOfOrNull {
                    versionLine.matchEntire(it)?.groupValues?.get(1)
                }.orEmpty()).put("log", tail.joinToString("\n"))
        }
    }
}
