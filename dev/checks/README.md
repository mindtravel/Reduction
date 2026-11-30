# 测试与验收脚本

修改一个模块时，先到同名测试目录找它的回归入口。例如，`plugin/standard/ui` 的浏览器行为在 `dev/checks/plugin/standard/ui`，Windows 宿主行为在 `dev/checks/platform/windows`。模块已有的 `src/test`、`src/androidTest`、`commonTest`、`jvmTest` 保持就近；`dev/release`、`dev/maintenance` 等工具自身的测试也留在工具旁。

## 目录归属

```text
dev/checks/
├─ platform/<设备>/     平台宿主与原生验收
├─ runtime/<模块>/      运行机制与公共边界的脚本测试
├─ data/<模块>/         存储、文件与同步验收
├─ logging/<模块>/      诊断与审计验收
├─ plugin/<模块>/       插件、提示词和 harness 验收
├─ services/<服务>/     服务的外部验收脚本（按需增加）
├─ dev/<工具模块>/      构建工具、开发工具或兼容夹具的验收
├─ integration/         需要多个模块共同成立的流程、聚合入口
├─ support/             通用框架和跨模块复用的测试夹具
├─ package.json         集中的 Node 测试依赖与运行入口
└─ package-lock.json
```

归属取决于被验证的生产代码，不取决于脚本语言、运行机器或报告格式。使用浏览器测试 Windows 的 `desktop.js`，仍归到 `platform/windows`；测试皮肤生成器，归到 `dev/build`。确实需要跨模块共同验证的流程放进 `integration`，独立的模块用例不因调用共享库而改归跨模块测试。

每个 owner 目录的前两级必须对应仓库中的实际目录，例如 `dev/checks/plugin/harness` 对应 `plugin/harness`。新增模块时同步建立测试目录；模块搬迁或删除时，同一次改动迁移测试、夹具、基准样例、运行命令及文档。不要再建立无明确归属的顶层 `tests`、`desktop-check` 或 `ui-preview`。

测试专用样例、视觉基准和预期结果跟随所属模块。通用辅助代码放在 `support`，例如 [文档状态机框架](support/model/README.md)。生成截图、临时文件和测试报告写入忽略的输出目录或指定证据目录；`dev/verification` 中的历史验收记录保留原来的路径和内容。

迁移后旧目录可能只剩 `node_modules`、`__pycache__` 等生成缓存。结构检查会明确列出并忽略这些缓存，不删除它们；旧目录中只要还留有缓存之外的源码，就仍然报错。没有内容的无 owner 目录也不作为有效归属保留。

## 主要入口

从仓库根目录运行：

```sh
npm ci --prefix dev/checks --ignore-scripts --no-audit --no-fund
node dev/checks/support/check-layout.mjs
node --test dev/checks/support/repository.test.mjs dev/checks/support/check-layout.test.mjs
```

Node 依赖只在 `dev/checks` 安装；运行 owner 目录下的脚本时会使用同一份锁定依赖，不再在各测试目录维护一份 `package.json`。

| 范围 | 入口 |
| --- | --- |
| Android、桌面、共享模块及 CARD 主要合同 | 根 Gradle 任务 `verifyRelease`，见 [构建配置](../../build.gradle.kts) |
| 全部 CI 验收阶段 | [verify-release.yml](../../.github/workflows/verify-release.yml)，还包括浏览器交互、设备、文档、打包和发布工具检查 |
| 文档构建、链接、锚点与浏览器渲染 | `npm test --prefix dev/docs-site` |
| 通用状态机自身的回归 | `node --test dev/checks/support/model/model.test.mjs dev/checks/support/model/documented-machine.test.mjs` |
| 单一模块 | 同名 owner 目录中的脚本；具体验收参数沿用对应工程文档 |

`verifyRelease` 是主要 Gradle 门禁，完整验收范围以 CI 工作流为准。设备和打包测试应使用独立测试库与指定产物，不连接个人库。

## 稳定定位仓库

脚本通过 [repository.cjs](support/repository.cjs) 从自身文件向上定位仓库。定位依据是同时存在的 `settings.gradle.kts` 和 `dev/release/version.properties`（旧封存源码兼容根目录 `version.properties`），因此解包后的冻结源码无需 `.git`，也无需从仓库根目录启动。

```js
import {repositoryRoot} from '../../support/repository.cjs';
const root = repositoryRoot(import.meta.url);
```

CommonJS 使用 `require` 并传入 `__filename`。传入绝对文件路径或 `file:` URL；找不到仓库标记时显式报错。不要用 `process.cwd()` 或固定数量的 `../` 推算仓库根目录。

[测试目录与主目录协同演化](../../docs/dev/checks/test-layout.md)
