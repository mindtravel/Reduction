# 文档的中英文阅读

在导航栏选择中文或 English，可以留在同一篇文档。已核对的译文按对应章节切换；尚无译文时，英文页明确说明未翻译并提供中文原文，不把中文正文冒充英文。

中文原稿与 `.en.md` 译稿位于同一目录，构建时合并为一个文档身份。正文中的协议字段、代码示例和状态边编号保持原样。译文审阅记录保存对应中文内容的摘要；中文变化后，译文自动标记为需要同步。仅有英文文件并不表示已完成现状核对。

## 语言切换状态

```mermaid
stateDiagram-v2
    state "正在阅读一篇文档" as Reading
    state "已打开对应语言和章节" as Translated
    state "显示待同步译文" as Stale
    state "显示未翻译提示和原文入口" as Missing
    [*] --> Reading
    Reading --> Translated: L01 切换到已同步译文
    Reading --> Stale: L02 切换到未核对或过时译文
    Reading --> Missing: L03 对应语言尚无正文
    Translated --> Reading: L04 返回原语言并保留章节
    Missing --> Reading: L05 打开中文原文
    Stale --> Reading: L06 返回中文原文核对
```

实际浏览器检查同一文档路径、语言、章节锚点和状态提示；页内链接不跳入错误语言。缺译提示属于当前文档的英文入口，新增中文页面会自动获得该入口，无需手工添加路由。

## 更新和验证

编辑仓库 Markdown 原稿，避免修改 `dev/docs-site/build/` 中的生成文件。审阅完成后，将中文源摘要写入 `dev/docs-site/translations.json`。构建报告列出已同步、待核对、过时和缺译页面。

运行 `npm --prefix dev/docs-site test`，验证双语言构建、页内链接、章节切换、缺译提示以及桌面和窄屏下的流程图。
