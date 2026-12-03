# 58-tool-plugins：去掉空壳工具插件

## 核实结果

四个空插件都在 `resources/META-INF/services/com.mindtravel.reduction.runtime.loading.plugin.Plugin` 中注册，都能被 `Plugins.discover` 找到。

按插件 id 查找的结果：

- `email`、`wechat`、`workspace`：没有宿主代码按 `ToolPlugin` id 查找它们。`email`、`wechat` 只出现在 `SavedIntegrationFields` 的设置分组键里；`workspace` 只作为普通字符串出现在其他业务数据中。
- `zhihu`：`tool-catalog.json` 和 `ToolPluginsContract` 里的 `zhihu` 指向 Windows Staff 的 `zhihu_cli`（`ZhihuCliTool`），不是本模块的网页 `ZhihuTool`；本模块插件此前也没有被按 id 取用。
- `WorkspaceBusinessTools` 只按 id 取 `search`、`calculator`、`github`。
- 宿主 `Integrations.kt` 直接创建了 `EmailTool`、`WeChatTool`、`ZhihuTool`，但只用于启动时写三张入口卡。

## 选择与理由

### email / wechat / zhihu：保留插件并返回真实工具

三个模块里的工具实现是完整能力，插件改为像 `SearchPlugin`、`ArticlePlugin` 一样从 `PluginContext` 取宿主服务：

- `IntegrationConfig`：本机私有配置；
- `ProgramCards`：程序卡片写入。

缺少任一服务时返回空列表；服务齐全时分别返回 `email`、`wechat`、`zhihu` 工具。工具的 `ToolSpec`、参数、执行逻辑都未改动。

宿主 `Integrations.kt` 不再直接 `new EmailTool/WeChatTool/ZhihuTool`，而是按 id 从宿主已经发现的 `installedPlugins` 取工具；启动卡仍由同一批工具写出。

### workspace：删除空插件

工作区工具需要每张工单的授权目录、shell 运行时和工单资料，确实无法由 `PluginContext` 提供；宿主已经通过 `WorkspaceTools` / `WorkspaceBusinessTools` 在工作区上下文中注册这些工具。没有任何代码按 `ToolPlugin` id `workspace` 查找它，因此删除：

- `plugin/tool/workspace/src/WorkspacePlugin.kt`
- `plugin/tool/workspace/resources/META-INF/services/...Plugin`
- `plugin/tool/workspace/test/WorkspacePluginTest.kt`

`plugin/tool/workspace` 仍作为工作区工具库被宿主使用，模块和发行配置保持不变。

## 验收命令与输出末尾

### 插件模块测试

验收命令先正常执行通过；为确保测试真实重跑，又附加 `--rerun-tasks` 执行一次。输出末尾：

```text
$ . dev/build/env.sh && ./gradlew :plugin:tool:email:test :plugin:tool:wechat:test :plugin:tool:zhihu:test :plugin:tool:workspace:test --console=plain --rerun-tasks
...
> Task :plugin:tool:email:test
> Task :plugin:tool:zhihu:test
> Task :plugin:tool:workspace:test

BUILD SUCCESSFUL in 1m 7s
51 actionable tasks: 51 executed
```

### 桌面宿主编译

```text
$ . dev/build/env.sh && ./gradlew :app:desktop-host:compileKotlin --console=plain
...
> Task :app:desktop-host:compileKotlin

BUILD SUCCESSFUL in 22s
60 actionable tasks: 2 executed, 58 up-to-date
```

### 空壳注释检查

```text
$ git grep -n "intentionally empty\|故意留空" -- plugin/tool
（无结果，退出码 1）
```
