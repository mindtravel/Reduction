# CARD 公开交付提交

导出可以先在隔离位置生成图片、PDF 或 ZIP。公开文件前，再在同一张卡库的提交事务中核对正文、草稿、原件、分享范围和宿主授权，然后执行文件公开动作。编码和大文件复制不占用这个事务。

撤权或改稿先提交，旧快照必须拒绝公开；导出先进入提交段，其他卡库写入要等本次公开完成。这两种先后顺序都有明确的结果，不能在最后检查已经返回后让另一笔修改插进文件公开之前。

Windows 将暂存文件移动到交付目录；Android 29 及以后将 MediaStore 项的 `IS_PENDING` 改为 0，旧 Android 移动私有暂存文件。它们都通过绑定原卡库的 `PublicExportSnapshot.publish` 完成同一次复核和公开。失败时删除本次暂存或 pending 项，保留已有文件。

## 提交状态

```mermaid
%%{init: {"layout": "elk", "state": {"useMaxWidth": false, "nodeSpacing": 80, "rankSpacing": 80}}}%%
stateDiagram-v2
    state "可以编码" as Ready
    state "文件尚未公开" as Staged
    state "复核通过且持有提交事务" as Committing
    state "文件已公开" as Published
    state "拒绝并清理本次文件" as Rejected
    [*] --> Ready
    Ready --> Staged: EC01 暂存文件已写入
    Staged --> Committing: EC02 同一库事务完成最终复核
    Committing --> Committing: EC03 并发改稿或撤权等待
    Committing --> Published: EC04 公开文件并释放事务
    Published --> Published: EC05 后续卡库修改提交
    Staged --> Rejected: EC06 先发生的改稿或撤权使复核失败
    Committing --> Rejected: EC07 公开动作失败且清理暂存
    Rejected --> [*]
```

## 验收

用真实个人库、线程屏障和隔离文件证明先后关系：先编码后撤权不得公开；在最终复核之后尝试写库，写入在公开前不能提交；公开失败不留下本次交付文件。回读实际正文、分享范围、文件字节和 pending 项，不以“调用了检查函数”代替行为。

Android 仪器测试在真正 MediaStore 的 pending 行创建后、公开前撤权或改稿，核对没有可见文件且 pending 项被删除。桌面 ZIP 生命周期验收继续检查完整公开快照、暂存字节、交付时撤权及重试。两端共用提交接口，平台适配仅实现最终文件操作。
