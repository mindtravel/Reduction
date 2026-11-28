---
name: product-research
description: 竞品、安卓与智能眼镜调研：检索官网手册、开发文档和原始仓库，拉取有出处的产品图或界面截图，标日期、型号和图源，输出同口径对比表，并区分厂商声明、实测与未核实。Use when the user asks for competitor research, Android device or smart-glasses comparison, spec/API due diligence, source-backed product screenshots, or a public glasses API drill.
---

# 产品调研（竞品 / 安卓 / 智能眼镜）

中文 · [English](SKILL.en.md)

## 何时用

- 对比多个品牌或型号的规格、接口、价格、上市时间。
- 调研安卓设备、智能眼镜的硬件能力、SDK、协议、开发文档。
- 需要可复核的产品图、界面截图、原始仓库证据。
- 需要把“厂商怎么说”和“实际能验证什么”分开。

## 0. 边界

- 只做执行、预筛和整理。摆出候选、原文、链接、实测输出，不替人做推荐、采购或淘汰决定。
- 不发布：不提交应用商店、不发帖、不建 PR、不上传素材到第三方。只在授权目录落盘并把结果交回。
- 只取公开页面。登录墙、付费墙、robots 禁止的内容不绕过；拿不到就写“未核实”。
- 厂商图和截图版权归原厂，仅用于内部核对，标明来源，不二次发布。

## 1. 先定口径，再检索

检索前把下面几项写进任务笔记。口径不统一，后面的表就不可比。

| 项目 | 要写清 |
| --- | --- |
| 对象 | 品牌 + 型号 + 代数 + 固件/系统版本 + 地区版本；同名不同代必须分开 |
| 时间 | 调研日期；价格、规格、文档均以该日页面为准 |
| 维度 | 选一组能逐项对齐的列，例如显示、摄像头、麦克风、扬声器、SoC/内存、Android 版本、连接、SDK/协议、重量、续航、价格 |
| 单位与条件 | mm、g、mAh；亮度 nit 的测量条件；续航的测试条件 |
| 缺失值 | 统一写“未注明”或“未核实”，不猜、不用同类产品代填 |

## 2. 找一手源（按优先级）

1. 官网产品页、规格表、support/manual（含 PDF）。
2. 官方开发文档、API reference、changelog、迁移说明。
3. 原始仓库：源码、README、release/tag、issue、commit。引用时锁定 commit SHA。
4. 需要时查监管/标准库：FCC ID、Bluetooth SIG、USB-IF。
5. 二手媒体只作线索，不单独作为结论依据。

每抓一页都记：URL、HTTP 状态、访问日期、commit/tag。把正文存到 `drill/raw/`，文件名用页面 slug。不要拿搜索摘要当原文。

```bash
mkdir -p drill/raw drill/img
curl -sSL -w '%{http_code} %{size_download}\n' <url> -o drill/raw/<slug>.md
git ls-remote <repo> refs/heads/main
```

## 3. 拉图与标注

- 来源优先级：原始仓库 `images/` 或 release 附件 > 官网 product gallery / press kit > 官方 CDN。不要用带第三方水印的评测图；确需使用时单列“第三方截图”。
- 文件名：`<brand>-<model>-<view>.<ext>`，只用字母、数字、点、横线、下划线。
- 每张图记录：图源 URL（尽量用 commit 固定链接）、访问日期、型号、像素尺寸、sha256、版权归属。
- 保留原始分辨率，不拉伸、不美颜。缩略图另存并注明是缩略图。
- 需要让对方亲眼看的图，复制到 `~/.reduction-result/`：png、jpg、webp 或 gif，最多 4 张，每张不超过 3 MB，文件名只用字母、数字、点、横线、下划线。

```bash
sha256sum drill/img/*.png
file drill/img/*.png
```

## 4. 输出同口径对比表

一行一个型号，一列一个维度；单位和条件写在表头或单元格里。缺数据不空格，写“未注明/未核实”。

| 型号（版本/地区） | 关键规格 | 接口/协议 | 价格（日期/币种） | 图（文件 + 图源） | 证据等级 | 来源（URL + 访问日期） |
| --- | --- | --- | --- | --- | --- | --- |
|  |  |  |  |  | 厂商声明 / 实测 / 未核实 |  |

规则：

- 同一列只用同一单位。厂商给“峰值”而实测是“典型值”时，分开两列或明确标注。
- 不跨代混比；必须混比时在表头写清差异。
- 厂商未给测试条件时，写“未注明条件”，不要补默认条件。
- 价格注明日期、币种、含税与否；汇率换算要写汇率和日期。

## 5. 证据分级与写法

| 等级 | 定义 | 例子 |
| --- | --- | --- |
| 厂商声明 | 官方页面/手册/文档自己说，未独立复现 | “支持 4K 录制” |
| 实测 | 自己跑过命令、装过包、请求过接口，能贴出输出 | `npm view` 版本、包导出列表、HTTP 状态、图片哈希 |
| 未核实 | 没找到原文，或无法在当前离线环境验证 | 实际延迟、佩戴体验、某型号是否带摄像头 |

硬规则：

- 不把厂商声明写成实测。没有复现就标“厂商声明，未实测”。
- 没有硬件时，能测的只有公开接口面：包版本、导出模块、类型定义、文档端点、图片哈希、仓库 commit。硬件行为一律留在“未核实”。
- 交回时分两块：**依据**只放原文、出处、链接、文件路径、实际 diff、命令输出；**分析**只放推断和判断。分析里的每句话都要能在依据里找到落点。
- 最后列出“待人工核实”的点，不写推荐结论。

## 6. 最小演练：公开眼镜接口

用 MentraOS 演示，因为它同时具备公开文档、Apache-2.0 原始仓库和 npm 包，适合在无眼镜硬件时验证接口面。

```bash
mkdir -p drill/raw drill/img
curl -sSL https://docs.mentraglass.com/llms.txt -o drill/raw/llms.txt
curl -sSL https://docs.mentraglass.com/app-devs/core-concepts/camera/photos.md -o drill/raw/photos.md
curl -sSL https://raw.githubusercontent.com/Mentra-Community/MentraOS/<commit>/images/glasses/even-realities-g2.png -o drill/img/even-realities-g2.png
npm view @mentra/miniapp version license repository.url time.modified
npm pack @mentra/miniapp@<version>
sha256sum drill/img/*.png
```

然后检查包的导出与类型定义，把“文档声称的能力”和“包里实际存在的接口”分开记录：

```bash
tar -xzf mentra-miniapp-<version>.tgz
ls package/dist/modules/
sed -n '1,80p' package/dist/index.d.ts
```

本次演练的完整原文、图源、哈希、命令输出和对比表见 `drill/EVIDENCE.md`。演练只证明公开接口面的存在与版本，不证明任何眼镜型号的实际硬件表现。

## 7. 交付格式

1. 一句话：做了什么，文件在哪。
2. **依据**：原文摘录（含 `文件:行号`）、URL、图片路径与哈希、命令输出、commit/tag。
3. **分析**：推断与判断，逐条对应依据。
4. **待人工核实**：需要看实物、问厂商或做真机测试的点。

不发布、不替人下结论。

## 8. 交回前检查

- [ ] 每个型号都有版本/地区/日期。
- [ ] 每张图都有图源 URL、访问日期、像素、sha256。
- [ ] 每个数字都有单位和证据等级。
- [ ] 厂商声明、实测、未核实三者没有混写。
- [ ] 缺失值写“未注明/未核实”，没有猜测填充。
- [ ] 链接在访问日期可用，原文已落盘。
- [ ] 没有绕过登录墙/付费墙，没有使用未授权素材。
- [ ] 没有推荐、采购或淘汰结论。
