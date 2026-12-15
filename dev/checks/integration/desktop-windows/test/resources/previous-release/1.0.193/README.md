# 1.0.193 留下的个人库与设置夹具

这里的二进制文件由 beta 通道上一个封存版本 **1.0.193** 的代码写出，提交是 `8eb9a16e1883f756641a922de0e2dd17da55efda`（`docs/overview/preview-todolist.md` 记录的 1.0.193 候选 `75ecd2c0…`，beta 推送到 `8eb9a16e`）。不是用当前代码重造的。

- `personal.sqlite3`：上一版写出的个人库（schema 3）。里面有三张卡（`项目/计划报告`、`资料/阅读清单`、`无附件笔记`，其中两张有原件附件，卡在文件夹里）、四条对话消息（两条带附件、两条不带；消息行是旧的三字段格式）、三条备忘（含一条 `DAILY` 重复规则，行有八个字段；另两条是七字段）、一条修改建议、外观偏好 `zh` / `classic`、可同步偏好（含 `assistant.name`、`wake.phrase`、`provider.public-card`），以及设备设置密文 `settings.device.v1` 和三个角色的共享模型记录 `settings.shared-models.v1`。
- `settings-key.v1`：上一版写出的本机设置密钥包装（WSL 格式 `private:` 加原始 AES 密钥的 Base64）。设置密文本身在 `personal.sqlite3` 的 `content_parts`（`kind=device, id=settings.device.v1`）里，用这把密钥解开。旧设备记录包含已经删除的 `calculatorEnabled` 字段，文件夹授权还是旧的 `writable` 布尔值。
- `settings.json`：同一份旧设置按上一版 `AppSettings.toJson()` 写出的旧设置文件，安装器的 `DesktopSettingsMigration.convert` 转换步骤在已有加密设置的库上仍需要它存在才会执行。测试会核对转换步骤不修改它的字节。

## 怎么重新生成

在本仓库工作树中运行（只读当前提交，不修改当前树）：

```bash
bash dev/checks/integration/desktop-windows/test/resources/previous-release/1.0.193/generate.sh
```

脚本在 `/tmp` 建临时 git worktree 检出 `8eb9a16e`（可传提交号覆盖第一个参数），把 `PreviousReleaseFixtureWriterTest.kt.tmpl` 复制成旧提交里的 `app/desktop-host/test/PriorReleaseFixtureWriterTest.kt`，用旧代码的 Gradle 测试写出个人库、设置密文和旧 `settings.json`，把 `personal.sqlite3`、`settings-key.v1`、`settings.json` 复制到这里，最后在 Python 里把 SQLite 页大小压到 1024 并 `VACUUM`。结束时删除临时 worktree 和目录。生成命令必须带 `timeout`，构建入口沿用 `~/reduction-tasks/.bin/gradlew-polite`。

被测测试是 `dev/checks/integration/desktop-windows/test/integration/PreviousReleaseDataTest.kt`。它会复制夹具到临时个人资料目录，在当前宿主上重新包装设置密钥（WSL 用 `private:`，Windows 用 DPAPI），启动真正的 `DesktopEntryKt`，再从页面桥接入口读取卡片列表、打开卡片、对话历史、设置、外观、备忘视图和修改建议；最后用同一份夹具测试 `DesktopSettingsMigration.convert`。读取前后比较数据库所有表与内容行，唯一允许的变化是当前版本对旧 `writable` 文件夹授权的一次性改写（`AgentDirectory.migrateLegacyRows`，见 `LibrarySettings`）：只改 `settings.device.v1` 那一行密文，卡片、消息、备忘、建议、偏好、附件和其余记录都不变；`settings.json` 与设置密钥文件也不被改写。
