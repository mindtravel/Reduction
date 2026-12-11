# 发版到本机为止

发一个版本，就是把这一版的手机安装包放到这台电脑上，再把电脑上的 Reduction 装好。没有服务器，也不上传任何文件。

```bash
bash dev/release/release.sh ship CHANNEL VERSION
```

`ship` 依次执行 `doctor`、`internal`、`prepare`、`install`，到本机安装成功就结束。安装成功后，它把带版本号的 APK、补丁和清单引用的其他文件复制到 Windows 数据目录下的 `updates/<channel>/`：每个文件先核对 SHA-256，最后才用临时文件改名替换 `manifest.json`。中途失败时旧清单仍然可读，手机上仍看到上一版。更新目录保留最近两个版本，清理时不删除当前清单引用的文件。

手机下次连上这台电脑时，经已经配对的 SSH 连接请求本机服务的 `GET /update/manifest`，再按清单里的文件名请求 `GET /update/file?name=...`。服务只接受清单列出的文件，支持 `Range: bytes=N-` 断点续传，不经过任何服务器。细节见[更新从哪里来：已配对的电脑](../platform/android/update.md#电脑更新状态机ut01ut07)。

以前那套上传到服务器、公网读回、切换渠道清单和回退的做法已经删除。`release.sh` 不再有 `promote`、`verify`、`release` 或 `rollback`；服务器上的旧文件也不由发版命令清理。

安装失败时手机更新目录不会被改动，修复后用同一条 `ship` 继续；已经匹配的回执阶段会跳过。
