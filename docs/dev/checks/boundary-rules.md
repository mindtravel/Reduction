# 模块边界检查清单

边界检查分两层。第一层读 Gradle 报告、编译产物和目录归属，回答“谁能依赖谁、谁编译了哪个类”。第二层只读源码，用来补第一层看不到的事实，例如某段文字是不是厂商协议、某块代码有没有反射或静默回退。第二层容易误伤，所以每条规则都登记在这里，新增规则先回答为什么要读文字。

执行入口：

```sh
node --test dev/checks/integration/module-boundaries.test.mjs
node --test dev/checks/integration/module-layout.test.mjs
```

完整报告由 `:verifyPluginBoundaries` 生成，写入 `build/reports/plugin-boundaries/`。检查器本身在 [`module-boundaries.mjs`](../../../dev/checks/integration/module-boundaries.mjs)。

## 规则盘点

“结构”表示读依赖报告、字节码、编译源码归属或目录名称；“文字”表示匹配源码字符串。本页盘点边界、归属和提示词打包规则里读源码文字的检查；界面行为测试对渲染文本的断言属于行为验收，不在这里重复。

| 规则 | 想保证什么 | 当前依据 | 处理 |
| --- | --- | --- | --- |
| BM01 | 依赖方向正确，生产配置不间接引入未允许模块 | 结构：Gradle 解析后的项目图和字节码引用 | 保留。补了 `:platform:windows` 与 `:platform:wsl` 双向互不依赖的负例。 |
| BM02 | 模块只编译自己的源码，应用根不吸收插件实现 | 结构：源码根、编译输入和目录 | 保留。 |
| BM03 | 已编译类型引用不越过边界 | 结构：class 常量池 | 保留。 |
| BM04 | 中性模块不出现厂商请求字段，不用反射或静默回退绕开依赖 | 文字：`providerWireProtocolFields`、`providerWireProtocolPatterns`、`reflectiveAccessPattern`、`silentServiceFallbackPattern` | 厂商字段和“思考关闭”措辞集中到单一清单；反射和回退集中到具名常量。文字原因见下。 |
| BM05 | 同一生产类不能由两个模块输出 | 结构：class 名与输出目录 | 保留。 |
| BM06 | 包归属唯一，runtime 不声明实现包 | 结构：package 声明、owner 目录 | 保留。 |
| BM07 | 生产源码不写死端口、路径、主机和端点 | 文字：`hardcodedSettings` 规则表 | 保留。值本身就是文本，没有结构替代。 |
| BM08 | 测试源码由自己的测试 owner 编译 | 结构：测试 owner 目录 | 保留。 |
| BM09 | 不保留旧源码根和兼容软链接 | 结构：路径和文件系统 | 保留。 |
| BM10 | 每个源码都有编译 owner | 结构：编译输入与仓库清单 | 保留。 |
| BM11 | 插件源码不引用桌面/Android 框架 | 文字：`pluginPlatformReferenceProblems` | 保留。字节码检查在插件未真正引用类型时抓不到源码里的平台 import。 |
| BM12 | 桌面宿主不直接依赖 SuperAgent 宿主或引擎 | 文字：`desktopHostHarnessImports` | 保留。它检查 import 意图，比等到字节码出现引用更早。 |
| BM13 | 注册插件可按宿主创建多个实例且没有共享可变状态 | 结构：ServiceLoader 注册表 + 源码块 | 新增。见下。 |
| ML01–ML06 | chat、cards、data、runtime 的具体实现位置 | 混合：符号/路径结构，ML02 的接线仍读文字 | 保留。ML02 在隔离目录里没有编译产物，只能核对约定的调用文本。 |
| 提示词措辞 | （已删除）某段提示词必须等于固定句子 | 文字 | 删除。提示词归用户所有；改为核对清单声明、源文件绑定和非空文本。 |
| 生成皮肤 CSS | 生成结果不漂移 | 文字：生成文件的固定片段 | 保留。它比较生成器输出，不是用户措辞。 |

## 厂商协议名

单一清单在 [`module-boundaries.mjs`](../../../dev/checks/integration/module-boundaries.mjs)：

```js
export const providerWireProtocolFields = [
  'reasoning_content', 'dots_tool_lease', 'dots_release_tool_lease',
];
export const providerWireProtocolPatterns = [
  ['thinking mode disabled', /thinking[^\n]{0,60}disabled/],
];
export const providerWireProtocolOwners = [':plugin:model:'];
```

模型发现、线程创建、请求发送和厂商的输入格式同样受 BM04 约束。反过来，模型接入、通用会话循环和模型选择也不能引用聊天交付工具或主助手提示词的编号。负例在桌面宿主、Harness 和生命周期层逐个放入协议字段，正例将相同字段放入模型插件。规则是“只允许出现在 `plugin/model/**`”。`providerProtocolProblems(report)` 扫描生产源码（先去掉注释），命中就报 BM04。`runtime:http` 是一个显式例外：诊断层必须在写日志前隐去这些字段，但它不构造厂商请求，原因登记在 `providerWireProtocolNeutralOwners`。

新增厂商字段只改上面的清单，不要再写第二份正则。反例测试在 `provider wire fields stay in model plugins or the diagnostic redactor`。

## 插件无状态

注册表是各模块的 `resources/META-INF/services/com.mindtravel.reduction.runtime.loading.plugin.Plugin`。`pluginStateProblems(report)` 对注册表里的每个类检查：

- 必须声明为 `class`，不能是 `object` 单例；
- 必须有 ServiceLoader 需要的无参构造；
- `object`、`companion object` 和文件顶层不能有 `var` 或非 final 的可变集合；
- 例外只能是显式登记的进程级缓存，写在 `pluginSharedStateAllowlist`，键为 `完整类名#字段名`，值是理由。

结构检查保证“可以创建两个独立实例”。真实行为由 `dev/checks/integration/application/test/kotlin/plugin/RegistryStatelessnessTest.kt` 验证：它从实际 ServiceLoader 注册表取每个插件，用两个不同的 `PluginContext` 各创建一次，比较元数据、声明的工具、模型提供方和工具清单，并重复调用确认返回值不受另一个实例影响。

加白名单前先问：这个缓存能不能放到宿主服务或实例字段上？只有确实必须跨宿主共享时才登记。

## 仍是文字匹配的规则

- **厂商协议名**：字段名是厂商选择的 JSON 键，没有类型或字节码结构能证明“其他模块没有构造这个键”。做法是把清单收成一处，并加负例。
- **思考关闭措辞**：个别厂商用句子描述模式，不是稳定字段；与字段清单放在一起。
- **反射**：`Class.forName` 和 `loadClass` 的类名可能来自字符串，编译期看不到类型引用；源码扫描加字节码字符串检查都要保留。
- **静默服务回退**：`ServiceLoader.load(...).singleOrNull() ?: Default()` 是控制流，不是依赖边；字节码看不到“缺少提供方时静默替换”。
- **硬编码设置**：端口、主机、路径和端点本身就是字面量。
- **平台 import / 桌面宿主 import**：规则要抓“源码写了这个 import”，而不是等它真的被调用。
- **ML02 接线**：隔离布局夹具没有编译产物，只能核对约定符号和调用文本。

删掉的提示词措辞断言没有降低门禁：提示词仍必须在清单里声明、绑定到源文件、非空，并由打包测试核对摘要和身份。

## 新增一条规则

1. 先判断能否从 Gradle 报告、字节码或目录结构得到答案。能就不读文字。
2. 必须读文字时，把清单或正则写成具名常量，不要散落多份。
3. 在 `verifyReport` 里接上，并在 `writeBoundaryDiagnostics` 写出诊断 JSON。
4. 在 `module-boundaries.test.mjs` 放一个通过用例和一个“故意违规必须失败”的反例；反例用临时目录和临时源码构造，不改生产代码。
5. 更新本页的盘点表和原因。

## 相关文档

- [测试目录约定](test-layout.md)
- [模型与 Harness 边界](../../plugin/model/model-harness-boundary.md)
- [架构规范](../../overview/architecture.md)
