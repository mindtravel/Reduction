# 产品与插件清单

想知道桌面端或手机端到底带了哪些能力，看 `dev/release/config/products.json`。它按 harness、model、tool、device、standard 列出每个产品装的插件。给某个产品加减一个插件，改这个文件和对应宿主的构建文件；两边不一致时检查会失败并指出差在哪一项。

```mermaid
flowchart LR
  M[products.json<br/>每个产品装哪些插件] ==> D[桌面宿主构建文件]
  M ==> A[Android 构建文件]
  C[check-products] -.核对.-> M
  C -.核对.-> D
  C -.核对.-> A
```

当前两个产品：

| 产品 | harness | model | tool | device |
| --- | --- | --- | --- | --- |
| 桌面 | superagent、opencode、legacy | deepseek、chatgpt、chatgpt-dot | calculator、github、search、article、workspace、zhihu、wechat、email | desktop-capture、mika |
| Android | legacy | deepseek、chatgpt、chatgpt-dot | 无 | 无 |

Android 不带 superagent：手机上的任务经配对的电脑执行。

## 约定

- 清单只列插件。`plugin/model/support`、`plugin/tool/support`、`plugin/harness/shared` 是插件共用的库，记在 `libraries` 里，不算产品能力。
- 只在测试里用到的依赖不算产品带的插件。
- 皮肤列在 `skins`，须与 `plugin/skin/` 下的目录一致。
- 检查入口：`npm run test:layout --prefix dev/checks`，其中 `dev/checks/support/check-products.mjs` 负责本清单。
