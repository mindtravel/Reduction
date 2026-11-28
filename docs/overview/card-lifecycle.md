# 审 CARD 的 14 张状态图

[第一张图](../../plugin/standard/cards/format/process-states.md)画的是原件、卡片和分享文件之间的关系。下面每张子图都可以读两遍。先沿粗实线看到深色框，弄清这件事怎样完成。再看旁边的细虚线，判断遇到例外会停在哪里、能不能重试。

比如看[图 06：断线后重试保存](../../plugin/standard/cards/format/process-states.md#06--草稿保存回执丢失与重试)。点了保存却没收到答复，卡片可能已经存好。此时再点“重试”，应该核对上一次保存的结果。等答复时又写的两行，应该留到下一次保存。如果你认为这里应该有别的走法，指出图号和那条箭头就可以。

| 图 | 审图时可以问 |
| --- | --- |
| [01　附件怎样进入正文](../../plugin/standard/cards/format/process-states.md#01--附件怎样进入正文) | 把图片拖进正文，和只把文件挂在卡上，两条路分别走到哪里？ |
| [02　暂存原件何时归卡或释放](../../plugin/standard/cards/format/process-states.md#02--暂存原件何时归卡或释放) | 撤销插入后，什么时候还能找回原件，什么时候才可以释放它？ |
| [03　正文渲染、媒体预览与原件取回](../../plugin/standard/cards/format/process-states.md#03--正文渲染媒体预览与原件取回) | 能打开卡片、能预览图片、能取回原件，图里分清这三件事了吗？ |
| [04　编辑、标注与只读重开](../../plugin/standard/cards/format/process-states.md#04--编辑标注与只读重开) | 输入法还在选字时，哪些字应该留在屏幕上，哪些字可以写进正文？ |
| [05　PDF 版本与译文附件](../../plugin/standard/cards/format/process-states.md#05--pdf-版本与译文附件) | 换了 PDF 版本，旧版本的译文还应该显示吗？ |
| [06　草稿保存、回执丢失与重试](../../plugin/standard/cards/format/process-states.md#06--草稿保存回执丢失与重试) | 保存时断网，再点重试，会不会多出一张卡？ |
| [07　本机草稿遇到较新的卡片版本](../../plugin/standard/cards/format/process-states.md#07--本机草稿遇到较新的卡片版本) | 两个人改了同一段，什么时候可以合并，什么时候要请用户选？ |
| [08　移动卡片](../../plugin/standard/cards/format/process-states.md#08--移动卡片) | 选好新目录又点取消，卡片应该留在哪里？ |
| [09　删除、回收站与恢复](../../plugin/standard/cards/format/process-states.md#09--删除回收站与恢复) | 恢复后再次删除，上一次的恢复请求还能把卡找回来吗？ |
| [10　整理建议与逐卡确认](../../plugin/standard/cards/format/process-states.md#10--整理建议与逐卡确认) | 预览整理建议后又改了正文，确认旧建议时该怎么办？ |
| [11　从作者视图取得公开快照](../../plugin/standard/cards/format/process-states.md#11--从作者视图取得公开快照) | 作者能看到的附件里，哪些允许给别人？ |
| [12　选定格式后怎样编码](../../plugin/standard/cards/format/process-states.md#12--选定格式后怎样编码) | 同一张卡导出网页、图片或 PDF，分别该保留什么？ |
| [13　编码完成后怎样正式交付](../../plugin/standard/cards/format/process-states.md#13--编码完成后怎样正式交付) | 临时文件已经做好，这时收回权限，文件还应该交付吗？ |
| [14　文章预览与长图](../../plugin/standard/cards/format/process-states.md#14--文章预览与长图) | 显示文章预览和生成长图，各自到哪一步才算完成？ |

## 测试怎样核对图里的走法

图审定后，测试要按图执行动作，从程序里读回结果。比如“已交付”要打开交付目录里的文件才能确认。如果实际结果走到了另一个状态，测试应指出图里的哪条箭头出了问题。

附件转换与交付路径用生产登记表验收。关键状态由浏览器、真实宿主和文件回读核对，覆盖附件归卡与清理、草稿回执重试、卡片移动恢复、公开导出和发布前撤权。下方核对记录注明每条边已取得的证据。[附件与导出路径图](../../plugin/standard/cards/format/routes.md) · [现有 CARD 测试](../../plugin/standard/cards/format/renderer.md)

本轮按 01–14 核对了图和实现。遇到行为差异时，报告会并排写明图里的预期和实际结果。[子图核对记录](../dev/verification/card-state-review.md)

[返回全部流程图](README.md)
