# 桌面原件查看与导出复核

中文 · [English](README.en.md)

在仓库根目录运行以下命令。需要本机 Chromium、Node/npm、JDK 17 和 Python 3；`CHROME_PATH` 可指定浏览器。首次运行会准备锁定的页面验收依赖和 CARD 单文件渲染依赖。缺少安装分发时会运行 `:desktop:installDist`。已有分发可用 `FORCE_BUILD=1` 重新构建。

```bash
bash docs/plugin/prompt/versions/verify/run_verify.sh
```

脚本创建隔离卡库、只读挂载和临时端口。终端显示本轮输出目录，其中 `records/` 包含两份 JSON 和服务日志，`samples/` 包含截图、PNG、PDF 和 ZIP。可用 `REDUCTION_VERIFY_EVIDENCE_PARENT` 指定已存在的输出父目录。`PORT` 可指定空闲端口。

- `ui_check.mjs` 在真实桌面页面打开原件，核对只读源码、逐块复制、定位和隐私过滤。夹具记录复制与定位请求，在临时页面中核对内容和路径。
- `export_check.py` 将带私密备注、源码和原件的卡片保存到另一份隔离库，通过桌面 `CardFiles` 导出。PNG、PDF 使用与宿主一致的视觉渲染器，ZIP 使用 CARD 归档器。检查会打开成品，核对尺寸、页数、公开源码、附件字节和哈希。
- 独立运行 `python3 docs/plugin/prompt/versions/verify/export_check.py` 会在临时目录生成新的导出样本。`--output-dir` 可指定其他目录。

仓库中的 `samples/` 和 `records/` 保存先前的核验记录。[当时的验证边界](../source-copy-evidence.md)
