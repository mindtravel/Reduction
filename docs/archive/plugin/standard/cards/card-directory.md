# 卡片目录的展开与收起

打开卡片页，先看到的只有最上面一层：不在任何文件夹里的卡片，和顶层文件夹的名字及各自的卡片数。想看哪个文件夹，点它，它展开一层；里面的子文件夹仍是收着的，再点才展开。展开过的文件夹下次打开应用时还是展开的。

从一张打开的卡片点「回到目录」，或在路径上点某个文件夹，目录会把通往它的每一层都展开，并滚到那里。这样读完一张卡回来，不用重新一层层找。

卡片再多，打开目录时也只画顶层这些行；库里有两百张卡、五十个文件夹时，首屏仍是十几行。

## 目录折叠状态

```mermaid
stateDiagram-v2
    direction LR
    state "收起：只显示文件夹名和卡片数" as Collapsed
    state "展开：显示这一层的卡片和子文件夹" as Expanded
    [*] --> Collapsed
    Collapsed --> Expanded: CD01 点文件夹
    Expanded --> Collapsed: CD02 再点一次
    Collapsed --> Expanded: CD03 回到目录或点路径上的文件夹
    Expanded --> Expanded: CD04 重新载入页面
    Collapsed --> Collapsed: CD05 新出现的文件夹或重新载入页面
```

每条边的判据都从页面读：文件夹行的 `aria-expanded`，以及它下面是否画出了子行。

| 边 | 判据 |
| --- | --- |
| CD01 | 该文件夹 `aria-expanded` 变为 `true`，其直接子行出现；子文件夹自己仍为 `false` |
| CD02 | `aria-expanded` 变为 `false`，其下所有层级的行都被移除 |
| CD03 | 目标文件夹及其每一级上层都为 `true`，目标文件夹行在可见区域内 |
| CD04 | 重新载入后，之前展开的文件夹仍为 `true` |
| CD05 | 没有被展开过的文件夹在载入后为 `false`，包括之后才出现的新文件夹 |

## 约定

- 展开的文件夹路径记在浏览器本地的 `reduction.openCardFolders`。只记展开的，所以新文件夹默认收起。
- 早期版本记的是收起的名单，键为 `reduction_closed_folders`。新版本不再读写它，也不删除它；装回旧版本时，旧的折叠状态原样还在。
- 挂载目录下的原件文件夹另有自己的展开记录 `reduction.openSourceDirectories`，行为与此相同，本次没有改动。
- 键盘操作沿用树形目录的约定：→ 展开或进入，← 收起或回到上层，Enter 和空格等同点击。
- 检查入口：`node dev/checks/plugin/standard/ui/card-directory-folding.mjs`。
