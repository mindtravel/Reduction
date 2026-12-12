# 外部执行代理须知

本页给 opencode + DeepSeek 等外部执行代理读。每个任务的简报只写目标、范围和验收；本页写不变的背景。开始前读完本页和根目录 `AGENTS.md`。

## 你在做什么

Reduction 是随身助手：手机收集需求，电脑上的 SuperAgent 工作区接单、派 worker 执行、把结果交付回对话或卡片。当前唯一的核心目标是：**桌面端 SuperAgent 稳定完成交付任务**。与之无关的插件不在迭代范围内。

## 仓库地图

| 目录 | 内容 |
| :-- | :-- |
| `app/` | 宿主装配：`desktop-host`（桌面）、`assembly` |
| `runtime/` | 与具体插件无关的核心：api、chat、config、http、lifecycle |
| `data/` | 存储（SQLite、卡库） |
| `platform/` | android、windows、wsl、desktop-common |
| `plugin/harness/` | 执行框架。`superagent/runtime` 是工单、派工、退避、出站；`superagent/desktop` 是桌面装配；`legacy/` 是旧调度器，不再扩展 |
| `plugin/model/`、`plugin/tool/`、`plugin/skill/`、`plugin/device/` | 模型提供方、工具、技能、设备 |
| `plugin/standard/` | 标准功能：chat（含 `send_request` 等助手工具）、cards、tasks |
| `plugin/harness/superagent/panel/ui/upstream/` | 上游 TypeScript 原型，Kotlin 实现以它为对照，**不要修改** |
| `dev/checks/` | 集中测试，按 `<主目录>/<模块>/` 归档；`integration/` 放跨模块旅程 |

Gradle 模块由目录下的 `build.gradle.kts` 自动注册，模块名即路径（`:plugin:harness:superagent:runtime`）。

## 硬规则

1. 只改简报列出的文件范围。需要越界时停下，在结果里说明原因和建议改动。
2. 不改提示词正文（`resources/prompts/`）、`README*.md`、上游原型、发版脚本。
3. 不新增插件之间的直接依赖。插件只依赖 `runtime/api` 等契约模块；需要别的插件的能力时停下报告。
4. 测试改到哪个模块就放在那个模块的测试目录，移动代码时同步测试。
5. 不删除、跳过或放宽已有断言来让测试通过。测试本身错了就在结果里说明，不要自行改。
6. 不 `git commit`、不 `push`、不切分支，由调用方处理。
7. 不发真实网络请求，除非简报明确要求；真实模型验收只用 `deepseek-flash` 调 `https://api.deepseek.com/chat/completions`。
8. 不读写 `~/.local/share/opencode`、`~/.claude` 等凭据目录。

## 常用命令

```bash
. dev/build/env.sh                                  # 先载入工具链
./gradlew :plugin:harness:superagent:runtime:test   # 单模块测试，模块名换成简报指定的
./gradlew :<模块>:test --tests '<类名>'              # 单个测试类
npm run test:layout --prefix dev/checks              # 测试归属检查，移动测试后必跑
```

Gradle 首次运行较慢，超时不等于失败；看到 `BUILD FAILED` 才算失败。

## 交付格式

结束时把下面内容写到 `~/.reduction-result/result.md`（不存在就写到工作目录根的 `RESULT.md`）：

```text
状态: 完成 | 部分完成 | 阻塞
改动文件: 每行一个路径
验收命令与结果: 原样贴出命令和最后 30 行输出
未做/越界: 没做的部分和原因
疑点: 对现有代码或测试的怀疑，附 文件:行号
```

如实报告：测试没跑就写没跑，失败就贴失败输出。调用方会自行复跑验收命令，与自述不符的结果会被整体退回。
