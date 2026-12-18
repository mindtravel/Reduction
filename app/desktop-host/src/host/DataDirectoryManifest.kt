package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE

enum class DataUsageGroup(val label: String) {
    LIBRARY("库"),
    HISTORY("历史"),
    DIAGNOSTICS("诊断"),
    WORK("任务工作目录"),
    EXPORTS("导出"),
    RETIRED("待删除"),
}

enum class DataDirectoryPolicy {
    KEEP,
    LEGACY,
    MIGRATION_BACKUP,
    DIAGNOSTICS,
    TASK_WORK,
    EXPORT,
    RETIRED,
    UNKNOWN,
}

data class DataDirectoryManifestEntry(
    val id: String,
    val paths: List<String>,
    val writer: String,
    val readByCurrentVersion: String,
    val retention: String,
    val usage: DataUsageGroup?,
    val policy: DataDirectoryPolicy,
)

data class DataDirectoryMaintenancePolicy(
    val legacyRetiredDays: Int = 30,
    val migrationKeepCount: Int = 2,
    val migrationMinDays: Int = 14,
    val retiredPurgeDays: Int = 30,
    /** A retired batch also needs this many distinct local run days after it was moved. */
    val retiredPurgeRunDays: Int = 5,
    /** The state remembers at most this many distinct run days (bounded, oldest dropped first). */
    val retiredRunDayMemory: Int = 1000,
    val diagnosticsMaxDays: Int = 14,
    val diagnosticsMaxBytes: Long = 500L * 1024 * 1024,
    val taskWorkDays: Int = 7,
    /** One cleanup run stops after this long and resumes next run. */
    val runBudgetMillis: Long = 2_000L,
    /** One cleanup run inspects at most this many diagnostic trace directories. */
    val diagnosticEntryBudget: Int = 500,
)

/** The single manifest table; docs/data/storage/data-directory.md repeats the same rows and defaults. */
object DataDirectoryManifest {
    val defaults = DataDirectoryMaintenancePolicy()

    val entries = listOf(
        DataDirectoryManifestEntry(
            "library-core",
            listOf("personal.sqlite3", "personal.sqlite3-wal", "personal.sqlite3-shm", "personal.sqlite3-journal"),
            "PersonalStore / JdbcLedger",
            "是，正在打开的个人库",
            "不自动清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "library-snapshots",
            listOf("personal-library-snapshots/"),
            "LibrarySnapshots.beforeOpen",
            "是，恢复时读取",
            "保留最近 3 份，由 LibrarySnapshots 自己轮转，本模块不清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "library-recovery",
            listOf("personal-library-recovery/"),
            "LibraryRecovery（安装器）",
            "是，安装和回退读取",
            "安装结束后由安装器删除；失败候选保留供回退，本模块不清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "migration-backups",
            listOf(
                PERSONAL_LIBRARY_FILE + ".before-*",
                DesktopSettingsMigration.LEGACY_SETTINGS_FILE + ".before-*",
            ),
            "历史迁移留下的备份，当前不再写入；名字取自当前库文件名和安装器转换的旧设置文件名",
            "否，无当前代码路径读取",
            "每类保留最近 2 份，且最近 14 天内的都保留；更早的移入 retired/，30 天后删除；只认这两个确切前缀，其他带 `.before-` 的文件或目录归未知、不动",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.MIGRATION_BACKUP,
        ),
        DataDirectoryManifestEntry(
            "backup-before-personal",
            listOf("backup-before-personal/"),
            "旧个人资料转换前留下的备份",
            "是，OpenPersonalLibrary 仅检查存在性，防止缺少当前库时误建空库；不解析内容",
            "受保护，不清理：移走会让「旧个人资料存在时拒绝建空库」的护栏失效",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "chat-context",
            listOf("chat_history.json.context"),
            "HistoryRepository / ContextCheckpoint",
            "是，本机模型上下文",
            "不自动清理",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "card-history",
            listOf("card-history.git/", "card-history-empty/"),
            "CardVersionStore",
            "是，卡片历史读写",
            "另任务处理，本任务不清理",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "personal-log",
            listOf("personal-log/"),
            "PersonalLog",
            "是，用户私有日志",
            "不自动清理；清空聊天记录只删除消息行",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "diagnostics",
            listOf("diagnostics/v1/", "diagnostics/v2/traces/", "diagnostics/v2/reports/", "diagnostics/v2/evidence/"),
            "DiagnosticLog（v1 历史只读，新记录写 v2）",
            "是，诊断查询与核验",
            "v1 原件不动；v2/traces 与同名 v2/reports 按 trace 滚动：超过 14 天或总量超过 500 MB 时从最旧的 trace 开始移入 retired/，30 天后删除；正在写的 trace 不碰；新记录的 evidence 存在各自 trace 目录的 evidence/ 下，随 trace 一起滚动；v2/evidence 是旧版共用目录，可能仍被保留的 trace 引用，不自动清理",
            DataUsageGroup.DIAGNOSTICS,
            DataDirectoryPolicy.DIAGNOSTICS,
        ),
        DataDirectoryManifestEntry(
            "exports",
            listOf("exports/"),
            "CardFileOperations / CardFiles",
            "是，用户成果",
            "不自动删除；设置页显示占用并提供打开文件夹",
            DataUsageGroup.EXPORTS,
            DataDirectoryPolicy.EXPORT,
        ),
        DataDirectoryManifestEntry(
            "export-staging",
            listOf(".card-export-*"),
            "CardFileOperations 导出期间的暂存目录",
            "仅导出期间使用",
            "导出结束后自行删除，本模块不碰",
            DataUsageGroup.EXPORTS,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "tts-cache",
            listOf("tts_cache/"),
            "TtsCache",
            "是，朗读缓存",
            "自带上限 50 MB，超过时清到 40 MB；本模块不碰",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "voice-trace",
            listOf(
                "voice-first-response.log",
                "voice-first-response.log.1",
                "voice-first-response.log.2",
                "voice-first-response.log.3",
            ),
            "VoiceTrace",
            "否，只写入供人查看",
            "保留最近四份，自己轮转，不自动清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "cards-render",
            listOf(".cards-render/"),
            "CardRepository",
            "是，程序生成的视图缓存",
            "随个人库重建，不自动清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "native-runtime-ledger",
            listOf(
                "native-runtime/workspace-bindings.sqlite3",
                "native-runtime/ticket-grants.json",
                "native-runtime/ticket-workspaces.json",
                "native-runtime/superagent-beta/orchestrator.sqlite3",
                "native-runtime/superagent-beta/orchestrator.sqlite3-wal",
                "native-runtime/superagent-beta/orchestrator.sqlite3-shm",
            ),
            "DesktopSuperAgent / DesktopWorkspaces / 引擎 Store",
            "是，任务状态与授权",
            "不自动清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "native-runtime-workspaces",
            listOf(
                "native-runtime/superagent-beta/workspace/",
                "native-runtime/superagent-beta/orchestrator-work/",
                "native-runtime/superagent-beta/work-artifacts/",
                "native-runtime/command-staging/",
            ),
            "工作区运行时、主会话和命令暂存",
            "是",
            "不自动清理",
            DataUsageGroup.WORK,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "task-work",
            listOf("native-runtime/superagent-beta/work/"),
            "任务执行目录（ticketExecution；包括 ticket-* 和 <短名>-<编号>）",
            "是，未结束任务与交付核对读取",
            "任务结束满 7 天、最新交付里有卡片且卡片仍在卡库里时移入 retired/，30 天后删除；未交付、未结束、未登记或卡片已不在库里的目录保留，并在设置页标出保留数量；数据目录旁的新任务工作根（<数据目录名>-work）不在数据目录内，本模块绝不触碰",
            DataUsageGroup.WORK,
            DataDirectoryPolicy.TASK_WORK,
        ),
        DataDirectoryManifestEntry(
            "updates",
            listOf("updates/"),
            "DesktopUpdateRoutes / 发布工具",
            "是，手机读取更新",
            "更新工具只保留最近两个版本；本模块不碰",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "directory-lock",
            listOf(".reduction-desktop.lock"),
            "DataDirectoryLock",
            "是，单实例互斥",
            "不自动清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "maintenance-state",
            listOf(".data-maintenance/"),
            "DataDirectoryMaintenance",
            "是，读取第一次运行标记、上次清理时间和回执",
            "不自动清理",
            DataUsageGroup.LIBRARY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "retired",
            listOf("retired/"),
            "DataDirectoryMaintenance",
            "是，清理时检查并删除过期批次",
            "移入后保留 30 天再删除；第一次运行不删除任何内容",
            DataUsageGroup.RETIRED,
            DataDirectoryPolicy.RETIRED,
        ),
        DataDirectoryManifestEntry(
            "legacy-agent",
            listOf("agent-runs.json", "agent-runs.json.events/", "agent-workflow.json", "review-question.json"),
            "旧版任务、计划与事件数据，当前不再写入",
            "否，无当前代码路径读取",
            "启动后移入 retired/，30 天后删除",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.LEGACY,
        ),
        DataDirectoryManifestEntry(
            "legacy-chat",
            listOf("chat_history.json", "chat_history.json.cleared"),
            "旧版聊天 JSON，已迁入个人库",
            "是，OpenPersonalLibrary 仅检查存在性以阻止误建空库",
            "受保护，不清理：移走会让「旧个人资料存在时拒绝建空库」的护栏失效",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "legacy-ledger",
            listOf("harness.sqlite3", "harness.sqlite3-wal", "harness.sqlite3-shm"),
            "旧版任务账本，当前不再写入",
            "否，无当前代码路径读取",
            "启动后移入 retired/，30 天后删除",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.LEGACY,
        ),
        DataDirectoryManifestEntry(
            "legacy-personal",
            listOf("cards/", "memos.json", "appearance.json"),
            "旧版个人资料文件，已迁入个人库",
            "是，OpenPersonalLibrary 仅检查存在性以阻止误建空库",
            "受保护，不清理：移走会让「旧个人资料存在时拒绝建空库」的护栏失效",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "legacy-review",
            listOf("review-recordings/", "native-agent-runs/", ".edge-chat-preview/", "turn-replay/"),
            "旧版回看、运行记录和预览数据，当前不再写入",
            "否，无当前代码路径读取",
            "启动后移入 retired/，30 天后删除",
            DataUsageGroup.HISTORY,
            DataDirectoryPolicy.LEGACY,
        ),
        DataDirectoryManifestEntry(
            "runtime-logs",
            listOf("logs/", "desktop.log"),
            "桌面启动脚本写入后端输出",
            "否，供人查看",
            "不自动清理",
            DataUsageGroup.DIAGNOSTICS,
            DataDirectoryPolicy.KEEP,
        ),
        DataDirectoryManifestEntry(
            "unknown",
            listOf("(未登记)"),
            "未知",
            "未知",
            "不移动、不删除，清理时跳过；未计入六个占用分项",
            null,
            DataDirectoryPolicy.UNKNOWN,
        ),
    )

    fun matches(pattern: String, relative: String): Boolean {
        val path = relative.replace('\\', '/')
        val rule = pattern.replace('\\', '/')
        if (rule.endsWith("/")) {
            val directory = rule.dropLast(1)
            return path == directory || path.startsWith(rule)
        }
        if ('*' in rule || '?' in rule) {
            val regex = buildString {
                append('^')
                for (character in rule) {
                    when (character) {
                        '*' -> append("[^/]*")
                        '?' -> append("[^/]")
                        else -> if (character in ".\\+()[]{}|^$") append('\\').append(character) else append(character)
                    }
                }
                append('$')
            }.toRegex()
            return regex.matches(path)
        }
        return path == rule
    }

    fun entry(id: String): DataDirectoryManifestEntry = entries.first { it.id == id }

    /**
     * Exact name prefixes of the migration backups this program wrote. The matching helpers accept
     * globs, but cleanup compares these prefixes directly, so an unrelated root entry such as
     * `notes.before-2026.txt` or `随便.before-x/` stays unknown and is never moved.
     */
    fun migrationBackupPrefixes(): List<String> =
        entry("migration-backups").paths.map { it.removeSuffix("*") }

    /** The trace and report roots the diagnostic roll owns; the table above spells them. */
    fun diagnosticsRoots(): Pair<String, String>? {
        val paths = entry("diagnostics").paths
        val traces = paths.firstOrNull { it.endsWith("traces/") } ?: return null
        val reports = paths.firstOrNull { it.endsWith("reports/") } ?: return null
        return traces to reports
    }

    /** The directory a manifest path names; a trailing slash marks a directory rather than a file. */
    fun directoryPath(entry: DataDirectoryManifestEntry): String =
        entry.paths.first().let { if (it.endsWith("/")) it.dropLast(1) else it }

    fun usageGroup(relative: String): DataUsageGroup? {
        for (entry in entries) {
            val group = entry.usage ?: continue
            if (entry.paths.any { matches(it, relative) }) return group
        }
        return null
    }
}
