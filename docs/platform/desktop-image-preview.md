# 桌面图片预览

点开对话中的图片后，原来的页面留在预览下方。右上角的关闭按钮、Esc 键和图片周围的空白处都能返回原处。非图片附件仍走原来的打开方式。图片读不出来时也能关闭预览。

## 图片预览

```mermaid
stateDiagram-v2
    state "原页面" as Page
    state "预览中" as Preview
    [*] --> Page
    Page --> Preview: PIC1 打开图片
    Preview --> Page: PIC2 点击关闭
    Preview --> Page: PIC3 按下退出键
    Preview --> Page: PIC4 点击空白
```

验证时读取 WebKit 当前网址、预览对话框、图片尺寸和按钮位置。关闭后，原页面地址和滚动位置均应保留。
