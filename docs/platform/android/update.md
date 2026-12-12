# Android 应用更新

手机没有连接电脑时，联网打开 Reduction 也会检查当前渠道有没有新版，并在后台下载。下载到一半断网，重新联网后会继续。APK 完整并通过校验后，只在顶部和设置里显示可以安装，不弹窗、不自动重载界面。下载完成、返回应用和重启后的已下载文件都遵循这条规则。

用户主动点「安装更新」后，应用先核对当前操作，再校验安装包；打开系统安装界面前再次核对。录音、转写、语音回复、会话发送或排队时，保留已下载文件并提示稍后再点安装，不预约空闲后的自动安装。普通文字草稿在安装前再次保存；尚未发送的附件必须先发送或移除，草稿保存失败也会暂缓安装。设置里未保存的修改、正在发送的回答、尚未保存的原生悬浮卡片编辑也会阻止安装，不替用户保存设置或提交回答。待回答草稿保存到本机并在页面重建时恢复；即使问题从列表消失，也保留草稿原文。安装前保存成功即可继续，保存失败则暂缓，避免看不见的旧草稿永久阻挡安装。只有用户随后确认系统安装界面，应用才会被升级；重新打开后读取原来的卡片、设置和文字草稿。

内测和正式版分别订阅各自清单，只接受比本机更大的 versionCode。同一旧 versionCode 可能来自不同本地候选；补丁重建仍须核对目标 APK 摘要，失败后自动改下整包。

空更新地址表示此构建没有更新渠道：自动检查与缓存恢复均不启动，也不进入安装；手动检查明确提示未配置更新地址。控制器回归显式注入受控 HTTPS 地址，并单独覆盖空地址与已有已验证缓存的反例，因此不依赖测试构建的发布渠道。

界面资源下载完成也不会重载当前页面。每个 WebView 创建时固定其资源目录或包内资源；更新只影响之后新建的页面，同版本重新下载也不覆盖正在使用的文件。准备失败保留当前资源，可在后续检查重试。

## 更新状态机

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    state "等待检查" as Idle
    state "读取清单" as Checking
    state "下载补丁" as Patch
    state "下载整包" as Full
    state "等待网络或重试" as Retry
    state "已校验，可以安装" as Ready
    state "等待系统安装结果" as Installing
    state "已打开新版" as Installed
    [*] --> Idle
    Idle --> Checking: U01 联网打开应用
    Checking --> Idle: U02 已是当前版本
    Checking --> Patch: U03 发现适用补丁
    Checking --> Full: U04 发现跨版本更新
    Patch --> Full: U05 补丁缺失或校验失败
    Patch --> Ready: U06 补丁重建并校验成功
    Full --> Retry: U07 网络中断
    Retry --> Checking: U08 恢复网络并重新打开
    Full --> Ready: U09 整包校验通过
    Full --> Retry: U10 整包校验失败
    Ready --> Installing: U11 请求系统安装
    Installing --> Ready: U12 返回旧版且安装未完成
    Installing --> Installed: U13 重开后读到新版本
    Ready --> Ready: U14 未请求安装时保持可用<br/>U15 忙碌或草稿未就绪时暂缓安装<br/>U16 校验期间变忙或退到后台
    Installed --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| U01–U04 | 没有桌面连接时收到清单请求。已是当前版本时没有 APK 请求。旧的包版本决定第一笔请求是补丁还是整包。 |
| U05–U06 | 缺失或损坏的补丁引发整包请求。可用补丁只请求补丁，重建后的 APK 摘要匹配。 |
| U07–U10 | 中断后保留经过同一服务端验证器标识的字节，恢复时观察 HTTP Range。下载完整后核对 SHA-256。摘要不符时不进入安装。 |
| U11–U13 | 只有显式点击才打开系统安装界面。拒绝授权或取消后旧版可继续安装。系统报告的已安装版本变更后，冷启动读取原卡片、设置与文字草稿。 |
| U14 | 下载、持久回执恢复、前后台切换都只更新非模态状态；没有安装或重载窗口，安装调用为零。 |
| U15–U16 | 真实录音与转写、会话请求及队列阻挡安装；校验后重新读状态。附件未发送或文字草稿无法保存时同样保留 ready。忙碌结束、返回前台不会自行安装，下一次显式点击才可继续。 |

运行 `gradle :platform:android:verifyUpdateContracts` 验证更新行为，根任务 `:verifyRelease` 也包含此入口。该任务先运行 release 单测，再执行状态与浏览器检查。三份原生回执位于 `platform/android/build/reports/update-controller/testReleaseUnitTest/`，分别是 `controller.json`、`assets.json` 和 `manual-feedback.json`。回执必须包含匹配的 producer 和完整 Test 任务路径，缺失或来自其他 variant 的回执会拒绝验收。Gradle 缓存恢复同时恢复这些已登记输出。浏览器结果保存到同目录的 `feedback-browser/report.json`。

`UpdateControllerTest` 从生产控制器收集状态、安装调用与磁盘回执；`PushToTalkUpdateSafetyTest` 和 `ConversationHistoryTest` 用真实会话核对忙碌期；`dev/checks/platform/android/android-update-state.test.mjs` 将控制器记录接入通用状态机，并核对草稿保存和附件阻挡。端到端 `android-update-e2e.mjs` 通过顶部非模态入口打开系统安装器。

正式清单只在下载产物可以通过公开 HTTPS URL 完整读取并核对摘要后切换。补丁基于实际签名安装包生成，整包可用于跨版本或补丁不可用的情况。

## 手动检查反馈

用户点击检查更新后，若当前渠道没有比本机更高的版本，按钮显示“已检查，暂无可用更新”，并允许再次检查。此结果使用 up-to-date 状态。自动检查没有新版时仍回到 idle。检查失败显示具体错误，空渠道提示未配置更新地址，已有已验证安装包继续显示可安装状态。

~~~mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "等待检查" as Idle
    state "检查中" as Checking
    state "已检查，无可用更新" as Current
    state "已有可安装更新" as Ready
    state "检查失败" as Failed
    [*] --> Idle
    Idle --> Checking: MF01 手动检查<br/>MF11 自动检查开始
    Checking --> Current: MF02 手动检查成功且无可用更新
    Current --> Checking: MF03 再次检查
    Checking --> Idle: MF04 自动检查无可用更新
    Checking --> Failed: MF05 检查失败
    Failed --> Checking: MF06 重试检查
    Idle --> Idle: MF07 手动检查未配置渠道
    Checking --> Ready: MF08 读回已验证安装包
    Ready --> Checking: MF09 再次检查可用安装包
    Checking --> Checking: MF10 手动加入在途检查
~~~

自动检查已经在途时，手动检查合并到当前检查，并在完成时显示手动反馈。重复点击沿用同一检查，不创建并行的清单请求或下载。该检查失败时仍显示错误。

UpdateControllerTest 记录实际状态事件、错误事件、请求路径和安装调用。回归涵盖同版本与渠道版本较低、手动后自动检查、再次手动检查、失败后恢复、空渠道、已有安装包的重查，以及手动加入在途检查。状态适配器从这些回执验证 MF01–MF11。浏览器通过真实设置按钮回放控制器事件，检查成功文案、错误提示、按钮可用性，以及安装调用只来自显式安装点击。自动检查与手动成功均不重载页面或触发安装。


## 界面资源状态机

```mermaid
stateDiagram-v2
    state "当前页面固定原资源" as Current
    state "为新页面准备资源" as Preparing
    state "新页面可用新版" as Published
    [*] --> Current
    Current --> Preparing: A01 下载界面资源
    Preparing --> Current: A02 准备失败后保留原资源
    Preparing --> Published: A03 完整验证后发布新目录
    Published --> Published: A04 旧页面继续读取固定资源
    Published --> Current: A05 新页面选用已发布资源
```

| 边 | 验收证据 |
| --- | --- |
| A01–A03 | 只有完整解包成功的新独立目录可被发布；失败注入后旧字节仍可读取，重试成功。 |
| A04–A05 | 已存在的页面仍读取原目录或固定包内 fallback，新页面才读新版；同版本重新下载不得覆盖旧页面引用的目录。 |

## 连接验证与更新通知

连接验证和续约继续遵循 PC02、PC05 的当前身份、取消与有效期检查。验证成功只证明电脑当前可访问，不代表电脑发布了新版。前台和定时更新检查由 UpdateController 持有，连接状态进入已验证不应额外触发清单请求。watchUpdates 收到实际 UPDATE 通知后仍立即触发更新检查。

PcNativeAuditTest 把真实 PcController 回调接到 UpdateController 和受控 UpdateClient，分别观察前台检查、三轮连接验证和真正 UPDATE 通知的 HTTP 请求数。首个偏离发生在 PC02，未收到 UPDATE 的验证结果却产生更新回调。修复保持三次连接验证和有效期结果，清单请求只来自本来已到期的前台检查。真正的更新通知仍检查并准备安装包，安装调用保持为零。

原生 bridge 审查另外记录当前 Native PcInfo 的 relay 字段和导出方法，以及 PcBridge 状态读取的设置加载次数。受控 SQLite 占锁记录只证明该调用路径可以等待存储事务，不代表用户手机上的卡顿原因。
