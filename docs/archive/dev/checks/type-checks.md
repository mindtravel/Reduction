# 页面脚本的类型检查

页面向宿主要一份卡片列表，拿到后写了 `cards[0].nmae`。这个拼错的字段名在运行时只会得到 `undefined`，要到界面上少了东西才被发现。类型检查在保存前就报出来：

```text
error TS2339: Property 'nmae' does not exist on type 'CardListEntry'.
```

运行：

```sh
npm run test:types --prefix dev/checks
```

## 现在检查什么

页面与宿主之间的契约是用 TypeScript 写的，在 `plugin/standard/ui/contracts/`：

| 源文件 | 内容 |
| --- | --- |
| `host-payload.ts` | 宿主发给页面的数据，每种一个解码器，解码结果带类型 |
| `bridge-contract.ts` | 页面能调用宿主的哪些入口 |
| `native-events.ts` | 宿主推给页面的事件 |

页面实际加载的 `plugin/standard/ui/resources/js/core/host-payload.js` 等文件由这些源文件生成，发版门禁会逐字节比对。所以**改契约改 `.ts`，不要改生成的 `.js`**。

类型检查目前覆盖这三个源文件本身。使用这些解码结果的页面脚本还没有纳入。

## 把一个页面脚本纳入检查

1. 把它加进 `dev/checks/support/tsconfig.json` 的 `include`。
2. 运行上面的命令，按报错补 JSDoc 类型，直到零错误。只加类型注释，不改运行时行为。
3. 优先纳入直接使用解码结果的脚本，那里字段拼错的风险最高。

配置里 `strictNullChecks` 打开，`noImplicitAny` 关闭：先拦空值和字段名错误，不强迫旧代码一次补齐所有类型。
