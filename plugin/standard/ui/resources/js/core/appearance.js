import { decodeAppearance } from './host-payload.js';
import { callBridge } from './bridge.js';
// The library owns appearance. localStorage caches the last confirmed values for first paint.
//
// The page is written in Chinese. Rather than sprinkle lookups through every feature, this
// module translates the text nodes and the labels the browser shows (placeholder, title,
// aria-label) as the page is drawn. The original text is remembered on each node, so switching
// back to Chinese restores it exactly. The chat, cards and editors are never touched: they hold
// what the user wrote, not the interface.

const LANG_KEY = 'reduction.lang';
const SKIN_KEY = 'reduction.skin';
const LANGS = ['zh', 'en'];
const catalog = globalThis.ReductionSkinCatalog;
const skins = new Map(catalog.skins.map(skin => [skin.id, skin]));
const renamedSkins = catalog.renamed ?? {};
const currentSkinId = skin => Object.hasOwn(renamedSkins, skin) ? renamedSkins[skin] : skin;
const isSkinId = value => typeof value === 'string' && value.trim() === value && /^[a-z][a-z0-9_-]{0,39}$/.test(value);
let selectedSkin = catalog.fallback;

function read(key, allowed, fallback) {
  try {
    const value = localStorage.getItem(key);
    return allowed.includes(value) ? value : fallback;
  } catch (_) {
    return fallback;
  }
}

function write(key, value) {
  try { localStorage.setItem(key, value); } catch (_) {}
}

export function getLanguage() {
  return read(LANG_KEY, LANGS, 'zh');
}

function getSkin() {
  try {
    const selected = localStorage.getItem(SKIN_KEY);
    if (isSkinId(selected)) return currentSkinId(selected);
  } catch (_) {}
  return catalog.fallback;
}

function renderSkinOptions() {
  const select = /** @type {HTMLSelectElement|null} */ (document.getElementById('skinSelect'));
  if (!select) return;
  const language = document.documentElement.lang === 'en' ? 'en' : 'zh';
  const missing = !skins.has(selectedSkin);
  const options = catalog.skins.map(skin => new Option(skin[language], skin.id));
  if (missing) {
    const label = language === 'en' ? 'Unavailable on this device' : '此设备未安装';
    const unavailable = new Option(label + ' · ' + selectedSkin, selectedSkin);
    unavailable.disabled = true;
    options.unshift(unavailable);
  }
  select.replaceChildren(...options);
  select.value = selectedSkin;
  const status = document.getElementById('skinStatus');
  if (status) {
    status.hidden = !missing;
    status.textContent = language === 'en' ? 'Showing the default theme.' : '正在显示默认皮肤。';
  }
}

function applySkin(skin) {
  selectedSkin = currentSkinId(skin);
  const current = skins.get(selectedSkin) || skins.get(catalog.fallback);
  document.documentElement.dataset.skin = current.id;
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute('content', current.themeColor);
  renderSkinOptions();
}

function saveAppearance(key, value) {
  try { return callBridge('setAppearance', key, value) === true; } catch (_) { return false; }
}

export function setSkin(skin) {
  if (!skins.has(skin) || !saveAppearance('skin', skin)) {
    renderSkinOptions();
    return false;
  }
  write(SKIN_KEY, skin);
  applySkin(skin);
  return true;
}

export function previewSkin(skin) {
  if (skins.has(skin)) applySkin(skin);
}

export function setLanguage(language) {
  const next = LANGS.includes(language) ? language : 'zh';
  if (!saveAppearance('language', next)) {
    applyLanguage(activeLanguage);
    return activeLanguage;
  }
  write(LANG_KEY, next);
  applyLanguage(next);
  return next;
}

// ── The words the interface uses ────────────────────────────────────────────────────────────

const EN = {
  "放弃本页修改": "Discard edits on this page",
  "两个角色的服务、模型、API 地址和保存的密钥会随个人资料库加密同步。配置完整不代表已经联网调用成功。": "Providers, models, API URLs, and saved keys for both roles sync through the encrypted personal library. Complete configuration does not confirm a successful network call.",
  "重新读取设置": "Reload settings",
  "重新读取（放弃本页修改）": "Reload and discard edits",
  "查看完整配置冲突": "Review complete conflicting configurations",
  "共享配置暂不可用": "Shared configuration unavailable",
  "存在完整配置冲突": "Complete configurations are in conflict",
  "尚未保存共享配置": "No shared configuration saved yet",
  "已加密保存到本机资料库": "Saved encrypted in this device’s library",
  "本机已保存，等待对端确认": "Saved locally, awaiting peer confirmation",
  "对端已确认此版本": "A peer has confirmed this version",
  "资料库中此角色已更新，请重新读取": "This role changed in the library. Reload to review.",
  "本页模型修改尚未保存": "Model edits on this page are not saved",
  "已确认此角色的完整配置，其他草稿已保留。": "This role’s complete configuration is confirmed. Other drafts are kept.",
  "修改尚未保存到资料库。": "Edits have not been saved to the library.",
  "共享配置暂时无法读取，草稿已保留。": "Shared configuration cannot be read. Your draft is kept.",
  "正在读取资料库设置…": "Reading library settings…",
  "正在保存并读回设置…": "Saving and reading back settings…",
  "设置已保存到资料库，同步状态以对端确认为准。": "Settings saved to the library. Sync status requires peer confirmation.",
  "个人资料库已切换，请保留草稿并重新打开设置。": "The personal library changed. Keep your draft and reopen settings.",
  "模型设置已在其他设备或窗口修改，请保留草稿并重新读取。": "Model settings changed on another device or window. Keep your draft and reload.",
  "模型设置存在同步冲突，请保留草稿并先核对完整配置。": "Model settings have a sync conflict. Keep your draft and review the complete configurations.",
  "设置格式无效，草稿已保留。": "The settings format is invalid. Your draft is kept.",
  "尚未确认保存结果，请保留草稿并重新读取设置。": "Saving is not confirmed. Keep your draft and reload settings.",
  "核对模型配置冲突 ·": "Review model configuration conflicts ·",
  "选择会替换该角色的完整配置和本页修改，其他角色及普通设置的草稿会保留。": "Choosing replaces this role’s entire configuration and edits on this page. Drafts for other roles and preferences are kept.",
  "重新读取候选": "Reload candidates",
  "正在读取完整冲突配置…": "Reading complete conflicting configurations…",
  "请选择一份完整配置。只有确认选择后才会保存。": "Choose a complete configuration. It is saved only after your explicit choice.",
  "正在提交配置选择…": "Submitting the configuration choice…",
  "显示密钥": "Show key",
  "隐藏密钥": "Hide key",
  "供应商选项": "Provider options",
  "保留当前已保存配置": "Keep the currently saved configuration",
  "采用这份完整配置": "Use this entire configuration",
  "本页草稿（选择后将替换）": "Draft on this page (replaced by your choice)",
  "本页未保存修改": "Unsaved edits on this page",
  "当前已保存配置": "Currently saved configuration",
  "冲突候选": "Conflicting candidate",
  "正在处理模型配置冲突，请等待确认后再安装更新": "Resolving model configuration conflicts. Wait for confirmation before installing an update.",
  "设置正在保存，请等待确认后再安装更新": "Settings are being saved. Wait for confirmation before installing an update.",
  "设置中有未保存或未确认的修改，请先保存、重新读取或放弃修改，再安装更新": "Settings have unsaved or unconfirmed edits. Save, reload, or discard them before installing an update.",
  "助手": "Assistant",
  "主管": "Chief",
  "员工": "Staff",
  '阅读方式': 'Reader',
  '阅读版': 'Reading view',
  '编辑文件': 'Edit file',
  '所选阅读器不可用，正在使用原文。': 'The selected reader is unavailable. Showing the source.',
  '外观': 'Appearance',
  '主题': 'Theme',
  '助手名称': 'Assistant name',
  '模型': 'Models',
  '角色模型': 'Role models',
  '安装': 'Install',
  '本机程序': 'Local program',
  '状态暂时不可用': 'Status temporarily unavailable',
  '状态暂时不可用，请重试': 'Status temporarily unavailable. Try again',
  '连接状态待确认': 'Connection not confirmed',
  '连接账号': 'Connect accounts',
  '安装步骤': 'Install steps',
  '未安装': 'Not installed',
  '需要登录': 'Login required',
  '需要填写密钥': 'API key required',
  '已就绪': 'Ready',
  '检查连接': 'Check connection',
  '填写密钥': 'Enter key',
  '登录': 'Sign in',
  '复制命令': 'Copy command',
  '请在登录窗口完成验证': 'Complete verification in the login window',
  '正在检查连接…': 'Checking connection…',
  '用它做助手模型': 'Use as assistant model',
  '我已登录，重新检查': 'I have signed in; check again',
  '安装官方 Codex CLI，使本机有可用的 codex.exe。': 'Install the official Codex CLI so codex.exe is available on this computer.',
  '启动 Reduction 前，把环境变量 REDUCTION_CODEX_EXE 设为这个 codex.exe 的完整路径。': 'Before starting Reduction, set the REDUCTION_CODEX_EXE environment variable to the full path of this codex.exe.',
  '重新打开 Reduction，再点「检查连接」。': 'Reopen Reduction, then click “Check connection”.',
  '在电脑的命令行执行下面的命令，按提示用 ChatGPT 登录：': 'Run this command in a terminal on the computer and follow the prompts to sign in with ChatGPT:',
  '当前登录方式不是 ChatGPT。请先在命令行退出其他登录方式，再执行：': 'The current login is not ChatGPT. Sign out of the other login method in a terminal first, then run:',
  '用电脑上已登录的 ChatGPT 订阅做助手或执行模型。': 'Use the ChatGPT subscription signed in on this computer for the assistant or worker model.',
  '所选模型不可用，点此设置': 'Selected model unavailable',
  '不可用：连接失败，请检查服务': 'Unavailable: connection failed. Check the service',
  '不可用：需要重新验证': 'Unavailable: verification needed again',
  '不可用：连接状态待确认': 'Unavailable: connection not confirmed',
  '不可用：状态暂时不可用': 'Unavailable: status temporarily unavailable',
  '不可用：登录状态待确认': 'Unavailable: login not confirmed',
  '不可用：当前模型不可用': 'Unavailable: current model unavailable',
  '登录状态待确认': 'Login not confirmed',
  '当前模型不可用': 'Current model unavailable',
  '本机订阅账号': 'Local subscription account',
  '助手 · 对话和分配任务': 'Assistant · Chat and dispatch',
  '执行者 · 动手做事': 'Worker · Does the work',
  '任务账本': 'Task ledger',
  '选择要对话的主管': 'Choose a Chief to talk to',
  '选择主管': 'Choose a Chief',
  '工作区主管': 'Workspace Chief',
  '服务': 'Provider',
  '模型插件': 'Provider',
  'API 地址': 'API URL',
  'API 基础地址': 'API base URL',
  '模型 ID': 'Model ID',
  'API 密钥': 'API key',
  'API 兼容 Chat Completions。按服务商要求填写版本路径（如 /v1）。': 'Use a Chat Completions endpoint. Include the provider’s version path if required, such as /v1.',
  '自定义接口只需填地址、模型和密钥，接口类型在保存时自动识别。按服务商要求填写版本路径（如 /v1）。': 'A custom endpoint needs only its address, model and key; the interface type is detected when you save. Include the provider’s version path if required, such as /v1.',
  '接口类型': 'Interface type',
  '保存时自动识别接口类型': 'The interface type is detected when you save',
  '正在识别接口类型…': 'Detecting the interface type…',
  '有接口未能自动识别，请看对应模型下的说明。': 'An interface could not be detected. See the note under that model.',
  '会话头名': 'Session header name',
  '自定义请求头': 'Custom headers',
  '可留空': 'Optional',
  '每行一个：名称: 值': 'One per line: Name: value',
  'API 使用兼容 Chat Completions 的接口。服务商要求版本路径时，在地址中填写 /v1 等路径。': 'Use a Chat Completions endpoint. Include the provider’s version path if required, such as /v1.',
  '设备': 'Devices',
  '电脑连接': 'Computer connection',
  'SSH 已连接': 'SSH connected',
  '等待电脑连接': 'Waiting for the computer connection',
  '已连接电脑，请先配对个人库。': 'Computer connected. Pair your personal library to continue.',
  '正在同步个人库…': 'Syncing the personal library…',
  '个人库已同步': 'Personal library synced',
  '正在提交个人库…': 'Committing the personal library…',
  '已校验原件': 'Verified originals',
  '个人库同步暂未完成，应用会重试。': 'Personal library sync is incomplete. Reduction will retry.',
  '配对电脑后，这里会显示电脑上的卡片。': 'Pair with the computer to see its cards here.',
  '正在同步电脑上的卡片…': 'Syncing cards from the computer…',
  '个人库已同步，当前没有个人卡片。': 'Personal library synced. There are no personal cards yet.',
  '卡片同步暂未完成，应用会重试。': 'Card sync is incomplete. Reduction will retry.',
  '配对完成，个人库同步进度见下方。': 'Paired. See the personal library sync status below.',
  '手机委派授权': 'Phone delegation',
  '授权已配对手机': 'Authorize paired phone',
  '请在电脑的「手机委派授权」中授权这台手机，再重试': 'Open Phone delegation on the computer and authorize this phone, then try again.',
  '手机已配对，尚未授权 Assistant': 'Phone paired. Assistant access is pending.',
  '请先配对手机的个人库': 'Pair the phone’s personal library first.',
  '配对身份': 'Paired identity',
  '允许配对的手机使用本机 Assistant 已获准访问的工作区和模型。': 'Allow the paired phone to use the workspaces and models authorized for this computer’s Assistant.',
  '检查更新': 'Check for updates',
  '高级设置': 'Advanced settings',
  '桌宠手势': 'Pet gestures',
  '长按桌宠': 'Press and hold the pet',
  '显示录音和截屏': 'Show record and screenshot controls',
  '打开卡片': 'Open a card',
  '更改立即生效。': 'Changes take effect immediately.',
  '助手提示词': 'Assistant prompt',
  'Assistant 补充提示词': 'Assistant prompt',
  '提示词版本': 'Prompt version',
  '提示词存档': 'Prompt versions',
  '补充提示词': 'Additional instructions',
  '补充提示词（保存修改会生成新版本）': 'Additional instructions (saving creates a new version)',
  '无补充提示词': 'No additional instructions',
  '保存修改会创建新版本。': 'Saving changes creates a new version.',
  '语音 API Key': 'Voice API key',
  '自动朗读': 'Read replies aloud',
  '免按住（实验）': 'Hands-free (experimental)',
  '英文唤醒词': 'English wake word',
  '唤醒词打断（需耳机）': 'Interrupt with wake word (headphones needed)',
  '员工只读访问': 'Staff read-only access',
  '员工执行与写入': 'Staff execution and write access',
  '填写已授权的目录': 'Enter an authorized folder',
  '填写已授权的项目目录': 'Enter a project folder you’ve granted access to',
  '目录授权与绑定': 'Folder access and bindings',
  '工作区绑定与目录权限': 'Workspace bindings and folder access',
  '填写工作区标识以显示目录。支持 Windows 盘符、/ 与 ~/，以子目录权限为准。': 'Add a workspace ID to show the folder. Use a Windows drive path, / or ~/. Subfolder permissions take priority.',
  '数据与诊断': 'Data and diagnostics',
  '分享诊断': 'Share diagnostics',
  '待配置': 'Needs setup',
  '配对电脑': 'Paired desktop',
  '发送时核验配对电脑': 'Verify paired desktop on send',
  '使用 @工作区 提问': 'Use @workspace to ask',
  '未配置': 'Not configured',
  '由启动环境配置': 'Set by the environment',
  '研究插件': 'Research plugins',
  '学术检索 API Key': 'Research API key',
  '保存密钥': 'Save key',
  '移除密钥': 'Remove key',
  '已绑定 · 输入新目录可更换': 'Folder linked. Enter a new path to change it.',
  '输入工作区目录': 'Enter a workspace folder',
  '工作区标识（可选）': 'Workspace ID (optional)',
  '工作区标识': 'Workspace ID',
  '每个项目只能绑定一个工作目录': 'Link each project to one folder',
  '现有设置无法读取，请重新配置并保存': 'Couldn’t read your settings. Set them up again and save.',
  '请先重新配置并保存设置': 'Set up and save your settings first',
  '请配置 Assistant 的模型插件': 'Set up the Assistant’s model',
  '检查并自动下载更新': 'Check for updates',
  '正在检查更新…': 'Checking for updates…',
  '已检查，暂无可用更新': 'Checked. No update available.',
  '准备自动下载…': 'Preparing download…',
  '安装更新': 'Install update',
  '正在安装…': 'Installing…',
  '重试下载更新': 'Retry download',
  '当前版本未配置更新地址，无法检查更新': 'This build has no update server configured',
  '无法打开安装窗口': 'Couldn’t open the installer',
  '暂时无法读取手机委派授权': 'Couldn’t load phone delegation settings',
  '一次性连接码': 'One-time connection code',
  '电脑上的一次性连接码': 'One-time connection code from your computer',
  '使用电脑 Assistant': 'Use the desktop Assistant',
  '连接电脑': 'Connect to computer',
  '连接设置（SSH）': 'Connection settings (SSH)',
  '首次连接请先完成下方的连接设置，再填写电脑上五分钟内生成的连接码。': 'Set up the connection below first, then enter a code generated on your computer within the last five minutes.',
  '请先完成下方的连接设置，核对主机指纹并连接成功，再使用连接码。': 'Complete the connection settings below, verify the host fingerprint and connect before using the code.',
  '正在连接…': 'Connecting…',
  '正在核对连接码，请稍候…': 'Checking the connection code. Please wait…',
  '连接未完成，请重试。': 'The connection could not be completed. Try again.',
  '连接手机并共享 Assistant 权限': 'Connect a phone and share Assistant access',
  '将连接码粘贴到手机的「电脑连接」。五分钟内有效。': 'Paste the code into Computer connection on your phone. It expires in five minutes.',
  '连接码暂不可用': 'The connection code is temporarily unavailable',
  '连接码已过期': 'The connection code has expired',
  '复制连接码': 'Copy connection code',
  '已复制，请粘贴到手机的「电脑连接」。': 'Code copied. Paste it into Computer connection on your phone.',
  '已选中连接码，可以复制。': 'The code is selected and ready to copy.',
  '作废连接码': 'Cancel connection code',
  '连接码已作废': 'The connection code has been cancelled',
  '请粘贴电脑显示的完整连接码': 'Paste the full connection code shown on your computer',
  '已连接这台电脑，可以使用电脑 Assistant。': 'Connected. You can now use the desktop Assistant.',
  '撤销手机授权': 'Revoke phone access',
  '已授权一台手机': 'One phone authorized',
  '还没有授权手机': 'No phone authorized',
  '正在读取授权状态': 'Checking phone access…',
  '电脑任务查询超时': 'The desktop task request timed out',
  '配对码已失效，请在电脑上生成新码': 'The pairing code has expired. Generate a new code on the computer.',
  '配对码有误或已失效': 'The pairing code is incorrect or expired',
  '请先连接已配对的电脑': 'Connect to your paired computer first',
  '请先核对电脑连接': 'Verify the computer connection first',
  '电脑端需要更新至支持任务同步的版本': 'Update the desktop app to use task sync',
  '手机助手配对失败': 'Couldn’t pair the phone Assistant',
  '数据同步与任务目录已验证': 'Sync and task list verified',
  '数据同步可达，任务目录未验证': 'Sync is reachable. The task list hasn’t been verified.',
  '手机助手可以把任务交给电脑主管': 'The phone Assistant can delegate to the desktop Chief',
  '手机助手尚未连接电脑主管。请核对电脑授权和中继版本。': 'Connect the phone Assistant to the Chief. Check desktop permissions and the relay version.',
  '任务目录可读，桌面尚未绑定工作区': 'The task list is available. No desktop workspaces are linked yet.',
  '请核对同步中转指向的桌面实例及版本。': 'Check the desktop instance and version configured in the sync relay.',
  '电脑连接成功': 'Connected to the computer',
  '已收到主机信息，电脑服务尚未验证': 'Host information received. Computer service has not been verified.',
  '已收到主机信息': 'Host information received',
  '电脑操作失败': 'Computer operation failed',
  '连接电脑失败': 'Couldn’t connect to the computer',
  '主机指纹未能验证': 'Couldn’t verify the host fingerprint',
  '命令为空': 'Enter a command',
  '命令执行失败': 'Couldn’t run the command',
  '生成公钥失败': 'Couldn’t generate a public key',
  '已有发布正在执行': 'A release is already in progress',
  '测试与 lint': 'Tests and lint',
  '构建': 'Building',
  '上传': 'Uploading',
  '线上校验': 'Verifying the release',
  '准备': 'Preparing',
  '外观和名称': 'Appearance and name',
  '模型与工具': 'Models and tools',
  '语音': 'Voice',
  '子任务与授权': 'Staff and access',
  '设备与数据': 'Device and data',
  '子助手仅用 Dot Astra': 'Use Dot Astra for all staff',
  'DS TTS · 女声 Stella': 'DS TTS · Stella (female)',
  'DS TTS · 男声 Tide': 'DS TTS · Tide (male)',
  '安卓原生 · 中文离线音色': 'Android · offline Chinese voice',
  '请填写互不重复的绝对目录路径': 'Enter unique, absolute directory paths',
  '支持 Windows 盘符路径、/ 或 ~/ 开头的路径。子目录的授权优先；写入还需开启修改权限。': 'Use a Windows drive path, /, or ~/. A subdirectory’s permissions take priority. Enable write access above to allow changes.',
  '对话': 'Chat',
  '朗读': 'Read',
  '卡片': 'Cards',
  '只看卡片': 'Cards only',
  '切换分屏': 'Toggle split view',
  '电脑连接（SSH）': 'Computer connection (SSH)',
  '返回设置': 'Back to Settings',
  '例如 203.0.113.10': 'e.g. 203.0.113.10',
  '电脑连接状态': 'Computer connection status',
  '未连接': 'Offline',
  '软件更新': 'Software update',
  '可更新': 'Update',
  '电脑': 'Computer',
  '设置': 'Settings',
  '你的随身语音助手': 'Your pocket voice assistant',
  '子任务': 'Subtasks',
  '新增卡片': 'Add card',
  '审核并锁定': 'Review & lock',
  '悬浮': 'Float',
  '取消悬浮': 'Stop floating',
  '导出 ▾': 'Export ▾',
  '选择格式': 'Choose format',
  '内置基础插件，负责卡片正文、组件编辑和标注。': 'Built-in plugin for card documents, component editing and annotations.',
  'ZIP · 含附件': 'ZIP · with attachments',
  'PNG · 长图': 'PNG · long image',
  'PDF · 文档': 'PDF · document',
  '导出卡片': 'Export card',
  '复制正文': 'Copy body',
  '附件': 'Attachment',
  '删除卡片': 'Delete card',
  '删除': 'Delete',
  '名称': 'Name',
  '比如：科研想法/检索（“/”前面是文件夹）': 'e.g. Research ideas/search ("/" creates a folder)',
  '松开发送': 'Release to send',
  '取消': 'Cancel',
  '长按说话，轻点出键盘': 'Hold to talk; tap for the keyboard',
  '切换到语音': 'Switch to voice',
  '添加图片或 PDF': 'Add images or PDF',
  '添加附件': 'Add attachments',
  '移除附件': 'Remove attachment',
  '每条消息最多添加 4 个附件': 'Add up to 4 attachments per message',
  'Markdown 附件不能超过 1 MiB': 'Markdown attachments must be 1 MiB or smaller',
  '发图片': 'Send image',
  '输入消息、粘贴或拖入附件': 'Type a message, paste or drop an attachment',
  '发送': 'Send',
  '关闭': 'Close',
  '界面语言': 'Interface language',
  '中文': 'Chinese',
  '界面皮肤': 'Theme',
  '交互': 'Interaction',
  '插件分类': 'Plugin categories',
  '未接入': 'Not integrated',
  '已运行': 'Running',
  '已选用，尚未启动': 'Selected, awaiting startup',
  '可选用': 'Available',
  '按工作区编排任务、分配任务，并把结果送回原对话。': 'Runs and delegates work per workspace, then returns results to the original conversation.',
  '桌面工具由配对电脑管理。': 'Desktop tools are managed on the paired computer.',
  '安装扩展包': 'Install extension',
  '助手名字': 'Assistant name',
  '安卓唤醒词（英文）': 'Android wake word (English)',
  '主助手': 'Main assistant',
  'Dot Astra（使用电脑）': 'Dot Astra (uses computer)',
  'DeepSeek 模型': 'DeepSeek model',
  'DeepSeek Flash（快，推荐）': 'DeepSeek Flash (fast, recommended)',
  'DeepSeek V4 Pro（更强）': 'DeepSeek V4 Pro (stronger)',
  '朗读音色': 'Voice',
  '女声 Stella': 'Female Stella',
  '男声 Tide': 'Male Tide',
  '自动朗读回复': 'Speak replies automatically',
  '联网搜索': 'Web search',
  '免按住模式（实验）': 'Hands-free mode (experimental)',
  '麦克风': 'Microphone',
  '系统默认': 'System default',
  '刷新麦克风列表': 'Refresh microphones',
  '正在读取麦克风列表…': 'Loading microphones…',
  '正在保存麦克风选择…': 'Saving microphone selection…',
  '上次选择的麦克风': 'Previously selected microphone',
  '所选麦克风未连接。请重新连接或选择其他输入。': 'The selected microphone is disconnected. Reconnect it or choose another input.',
  '选择未保存，已显示当前麦克风。': 'Selection was not saved. The current microphone is shown.',
  '下次录音将使用所选麦克风。': 'The next recording will use the selected microphone.',
  '未能确认麦克风选择，请刷新列表。': 'Couldn’t confirm the selection. Refresh the microphone list.',
  '无法读取麦克风列表，请刷新重试。': 'Couldn’t load microphones. Refresh to try again.',
  '允许 Staff 只读分析项目': 'Allow Staff to analyze projects read-only',
  '允许 Staff 修改代码和执行任务': 'Allow Staff to modify code and run tasks',
  '填写工作区标识后，该目录会出现在「工作区」列表。路径支持 Windows 盘符、/ 和 ~/；子目录授权优先。':
    'Add a workspace ID to show the directory in Workspaces. Windows drive paths, /, and ~/ are supported. Subdirectory permissions take priority.',
  '工作区': 'Workspaces',
  '工作区任务': 'Workspace tasks',
  'Staff 执行中…': 'Staff running…',
  '子代理目录权限': 'Staff directory permissions',
  '填写电脑上的绝对路径或 ~/ 路径。子目录可单独设置，优先于上级目录。写入还需要开启上方的修改开关。':
    'Enter absolute or ~/ paths on the computer. Subdirectories can be set separately and take priority. Writing also requires the toggle above.',
  '选择文件夹': 'Choose folder',
  '无法打开系统文件夹选择器': 'Could not open the folder picker',
  '文件夹': 'Folder',
  '读取文件夹…': 'Reading folders…',
  '没有匹配的文件夹': 'No matching folders',
  '在当前电脑的文件夹': 'In a folder on this computer',
  '卡片窗口': 'Card window',
  '关闭窗口': 'Close window',
  '文件夹标识': 'Folder ID',
  '文件夹标识（可选）': 'Folder ID (optional)',
  '请输入文件夹目录': 'Enter a folder path',
  '请输入文件夹标识': 'Enter a folder ID',
  '允许配对的手机使用本机 Assistant 已获准访问的文件夹和模型。': 'Allow the paired phone to use the folders and models authorized for this computer’s Assistant.',
  '新手机兑换后将接收这台电脑的卡片和已授权文件夹。旧手机将失去资料库和 Assistant 访问权限。生成替换码？':
    'The new phone will receive this computer’s cards and authorized folders. The old phone will lose library and Assistant access. Generate a replacement code?',
  '按文件夹编排任务、分配任务，并把结果送回原对话。': 'Runs and delegates work per folder, then returns results to the original conversation.',
  '请输入工作区目录': 'Enter a workspace directory',
  '请输入工作区标识': 'Enter a workspace ID',
  '尚未绑定工作区。': 'No workspaces are bound yet.',
  '添加目录': 'Add directory',
  '保存': 'Save',
  '测试朗读': 'Test speech',
  '清除音频缓存': 'Clear audio cache',
  '清空聊天记录': 'Clear chat history',
  '分享诊断信息': 'Share diagnostics',
  '目录路径': 'Directory path',
  '目录权限': 'Directory permission',
  '只读': 'Read-only',
  '读写': 'Read/write',
  '完全权限': 'Full access',
  '这个文件夹里的任务可以改动电脑上任何你能改的东西。': 'Tasks in this folder can change anything you can change on this computer.',
  '保护 .git（防止删除，不影响提交）': 'Protect .git (prevents deletion, does not block commits)',
  '管理': 'Manage',
  '打开文件夹': 'Open folder',
  '无法打开文件夹': 'Couldn’t open the folder',
  '移除': 'Remove',
  '电脑主机（Tailscale / MagicDNS）': 'Computer host (Tailscale / MagicDNS)',
  'SSH 端口': 'SSH port',
  'SSH 用户': 'SSH user',
  '连接测试': 'Test connection',
  '复制公钥': 'Copy public key',
  'SSH 主机（域名或 IP）': 'SSH host (domain or IP)',
  'SSH 用户名': 'SSH username',
  '可信主机指纹': 'Trusted host fingerprint',
  '核对指纹并配对': 'Verify fingerprint and pair',
  '请填写 SSH 主机、用户及完整 SHA256 指纹': 'Enter the SSH host, user and complete SHA256 fingerprint',
  '正在核对主机指纹…': 'Verifying host fingerprint…',
  '主机指纹已验证并保存': 'Host fingerprint verified and saved',
  '在服务器控制台或向管理员核对 SHA256 主机指纹。将此手机的公钥加入该 SSH 账户后，输入指纹进行配对。':
    'Check the SHA256 host fingerprint in the server console or with its administrator. Authorize this phone’s public key on the SSH account, then enter the fingerprint to pair.',
  '例如 notepad': 'e.g. notepad',
  '复制': 'Copy',
  '识别中…': 'Recognizing…',
  '思考中…': 'Thinking…',
  '已连接': 'Connected',
  '已设置': 'Set',
  '未设置': 'Not set',
  '连接中': 'Connecting',
  '连接已断开，正在恢复…': 'Connection lost, restoring conversation…',
  '已完成': 'Completed',
  '连接中…': 'Connecting…',
  '有新版本': 'New version',
  '下载中': 'Downloading',
  '下载中 ${progress}%': 'Downloading ${progress}%',
  '进行中': 'In progress',
  '等你': 'Waiting for you',
  '成功': 'Succeeded',
  '任务数未知': 'Task counts unavailable',
  '目录不可用': 'Directory unavailable',
  '失败': 'Failed',
  '工具': 'Tool',
  '输入': 'Input',
  '输出': 'Output',
  '用时': 'Duration',
  '已中断': 'Interrupted',
  '秒': 's',
  '请填写 API Key': 'Enter the API key',
  '需要麦克风权限': 'Microphone permission required',
  '保存失败': 'Save failed',
  '设置已保存': 'Settings saved',
  '免按住模式已开启，正在加载唤醒词': 'Hands-free mode is on; loading the wake word',
  '正在测试朗读，请确认媒体音量已打开': 'Testing speech; make sure media volume is up',
  '再点一次即可清空本机聊天记录': 'Tap again to clear the chat history on this device',
  '聊天记录清理未完成，请重试': 'Chat history cleanup is incomplete. Please retry.',
  '音频缓存未全部清除，请重试': 'Some audio cache files could not be cleared. Please retry.',
  '再点一次确认清空': 'Tap again to confirm clearing',
  '再点一次确认在电脑上执行': 'Tap again to confirm running on the computer',
  '再点一次执行': 'Tap again to run',
  '聊天记录已清空': 'Chat history cleared',
  '出错了': 'Something went wrong',
  '卡片链接无效': 'Invalid card link',
  '设置好后回到这里，状态会自动更新': 'Come back here after setting it up; the status updates automatically',
  '界面资源已更新，重启 App 生效': 'UI resources updated; restart the app to apply',
  '自动更新失败': 'Automatic update failed',
  '请填写不同的实际目录路径，如 ~/projects/example': 'Enter different real directory paths, e.g. ~/projects/example',
  '唤醒词请输入英文单词，用空格分隔': 'Enter an English wake word using spaces',
  '你好，我是 Reduction，现在正在测试朗读。': 'Hello, I am Reduction. This is a speech test.',
  '保存电脑设置失败': 'Could not save computer settings',
  '保存附件失败': 'Could not save attachment',
  '允许精确闹钟': 'Allow exact alarms',
  '打开通知权限': 'Open notification settings',
  '准备中…': 'Preparing…',
  '分': ' min',
  '前': ' ago',
  '加粗': 'Bold',
  '卡片已复制': 'Card copied',
  '卡片是空的': 'The card is empty',
  '卡片路径': 'Card path',
  '卡片路径已变化，请核对保存位置': 'The card path changed; check where it is saved',
  '原文 ·': 'Source ·',
  '去掉这张图': 'Remove this image',
  '可写': 'Writable',
  '可派发': 'Dispatchable',
  '同名卡片已存在，请修改卡名': 'A card with that name already exists; rename it',
  '名称不可用，正文已保存': 'Name unavailable; the body was saved',
  '听': 'Listen',
  '命令执行完成': 'Command finished',
  '回到分屏': 'Back to split view',
  '回复中…': 'Replying…',
  '图注': 'Caption',
  '图片未保存，请检查大小和格式': 'Image not saved; check its size and format',
  '图片编码失败': 'Image encoding failed',
  '复制图片失败，请检查剪贴板权限。': 'Could not copy the image; check clipboard permission.',
  '失败原因': 'Reason',
  '好的': 'OK',
  '完成': 'Done',
  '对话和卡片分屏显示': 'Show conversation and cards side by side',
  '收起卡片，只看对话': 'Fold the cards away and show only the conversation',
  '导出失败': 'Export failed',
  '工具失败，继续回答…': 'Tool failed; continuing…',
  '工具完成，继续回答…': 'Tool finished; continuing…',
  '已保存': 'Saved',
  '已保存本机草稿': 'Local draft saved',
  '已保存版本': 'Saved version',
  '已保存的修改': 'Saved changes',
  '已停止朗读': 'Speech stopped',
  '已删除卡片“': 'Deleted card "',
  '已取消': 'Cancelled',
  '已取消悬浮': 'Floating stopped',
  '已合并并保存': 'Merged and saved',
  '已复制': 'Copied',
  '已复制到剪贴板：': 'Copied to clipboard: ',
  '已导出到': 'Exported to ',
  '已导出！': 'Exported!',
  '已恢复本机草稿': 'Local draft restored',
  '已挂载': 'Mounted',
  '已放进卡片': 'Added to the card',
  '已解锁，可以再改': 'Unlocked; editing is allowed',
  '已过期': 'Overdue',
  '已锁定为 prompt：之后谁也改不了它，直到你解锁': 'Locked as a prompt: nobody can change it until you unlock it',
  '已验收': 'Accepted',
  '张图': ' images',
  '当前的任务与指令': 'Current tasks and instructions',
  '录音': 'Recording',
  '待开始': 'Not started',
  '待验收': 'Awaiting review',
  '我的修改': 'My edit',
  '我的草稿': 'My draft',
  '执行中…': 'Running…',
  '找不到这张卡片': 'Card not found',
  '指令': 'Instruction',
  '播放中…': 'Playing…',
  '改不了这一条': 'This item cannot be changed',
  '放不进去：': 'Cannot add: ',
  '放不进去：收图片、录音、视频和 PDF，单个不超过 20 MB': 'Cannot add: images, audio, video and PDF only, up to 20 MB each',
  '文件不在这台设备上': 'The file is not on this device',
  '文字格式': 'Text format',
  '斜体': 'Italic',
  '时': ' when',
  '最近结束': 'Recently finished',
  '朗读失败': 'Speech failed',
  '未来': 'Future',
  '本机草稿保存失败，请复制当前内容': 'Could not save the local draft; copy the current content',
  '查看分歧': 'View differences',
  '次': ' times',
  '正在听…': 'Listening…',
  '正在录音…': 'Recording…',
  '正在把 PDF 渲染成页面…': 'Rendering PDF pages…',
  '正在比较分歧': 'Comparing differences',
  '此设备无法定位该路径': 'This device cannot locate that path',
  '段落位置或结构已改变，请比较两个版本': 'Paragraph positions or structure changed; compare the two versions',
  '比较冲突修改': 'Compare conflicting changes',
  '没日期': 'No date',
  '没有精确闹钟权限：早上的提醒可能晚一些，也可能在省电时被推迟。': 'Exact alarm permission is off: morning reminders may be late or delayed in battery saver.',
  '没有识别到文字': 'No text recognized',
  '消息发送失败': 'Message failed to send',
  '重试': 'Retry',
  '添加图注': 'Add caption',
  '正在合并': 'Merging',
  '今天': 'Today',
  '全部': 'All',
  '全部卡片': 'All cards',
  '返回目录': 'Back to directory',
  '公钥已复制': 'Public key copied',
  '用途说明过长，本机草稿已保留': 'The purpose is too long; the local draft was kept',
  '写入失败，本机草稿已保留': 'Write failed; the local draft was kept',
  '到达剪切板！': 'Copied to clipboard!',
  '已清理音频缓存': 'Audio cache cleared',
  '已自动保存': 'Autosaved',
  '微信号': 'WeChat',
  '· 已过期': '· overdue',
  '· 正在渲染': '· rendering',
  '· 正在渲染…': '· rendering…',
  '· 渲染不了：': '· cannot render: ',
  '一次最多发': 'At most ',
  '下的卡片': ' cards under',
  '个在跑': ' running',
  '个已结束': ' finished',
  '中断': 'Interrupted',
  '交回的结果': 'Result',
  '任务': 'Task',
  '你': 'You',
  '使用工具…': 'Using a tool…',
  '免按住录音失败': 'Hands-free recording failed',
  '取不到': 'Unavailable',
  '图片': 'Image',
  '已停止': 'Stopped',
  '思考中': 'Thinking',
  '户': 'Account',
  '播放中允许唤醒词打断（需耳机）': 'Allow wake word to interrupt playback (headphones)',
  '结束': 'Finish',
  '继续编辑': 'Continue editing',
  '耳机麦克风（实验）': 'Headset microphone (experimental)',
  '联网搜索中…': 'Searching the web…',
  '自动连接中…': 'Connecting automatically…',
  '视频': 'Video',
  '解锁': 'Unlock',
  '计划': 'Plan',
  '计算中…': 'Calculating…',
  '识别中': 'Recognizing',
  '说完请说：完毕': 'Say “done” when finished',
  '请允许麦克风权限': 'Allow microphone permission',
  '请先保存卡片': 'Save the card first',
  '请先保存当前草稿': 'Save the current draft first',
  '请先完成当前文件的编辑': 'Finish editing the current file first',
  '请先填写 DeepSeek API Key': 'Enter the DeepSeek API key first',
  '改用已有 SSH 连接': 'Use the existing SSH connection',
  '扫描电脑二维码': 'Scan the computer QR code',
  '相机暂不可用，可以手动输入连接码。': 'Camera unavailable. Enter the connection code manually.',
  '二维码不是有效的电脑连接码。': 'This QR code is not a valid computer connection code.',
  '语音录入需要配置语音 API Key': 'Voice input requires a speech API key',
  '所选朗读声音需要配置语音 API Key': 'The selected voice requires a speech API key',
  '请先退出当前编辑，再打开卡片': 'Leave the current edit before opening a card',
  '请在打开的系统页面里允许“显示在其他应用上层”，再回来点一次': 'Allow “display over other apps” on the system page, then come back and tap again',
  '请填写主机和 SSH 用户': 'Enter the host and SSH user',
  '请把光标放在插图位置，或先选中一张图片。': 'Put the cursor where the image goes, or select an image first.',
  '请求失败': 'Request failed',
  '请等待当前回复完成': 'Wait for the current reply to finish',
  '请输入要执行的命令': 'Enter a command to run',
  '请逐项确认分歧': 'Resolve each difference',
  '读不了这个文件': 'Cannot read this file',
  '超时': 'Timed out',
  '返回格式异常': 'Unexpected response format',
  '还没有卡片。新建几张，比如“科研想法/某方向”“备忘”，之后口述就会记进去。': 'No cards yet. Create a few, such as “Research ideas/topic” and “Memos”; later they are filled from what you say.',
  '这两种情况下，App 被系统杀掉后不能保证还会提醒；计划卡片本身始终准确。': 'In both cases, reminders are not guaranteed after the system kills the app; the plan card itself stays accurate.',
  '这个 Markdown 文件没有正文': 'This Markdown file has no body',
  '这个 Markdown 文件读不了': 'Cannot read this Markdown file',
  '这张图读不了': 'Cannot read this image',
  '选择': 'Select',
  '通知权限没有打开：早上不会弹出当天的提醒。': 'Notification permission is off: morning reminders will not appear.',
  '采用已保存版本': 'Use saved version',
  '采用我的完整草稿': 'Use my full draft',
  '锁不了这张卡片': 'Cannot lock this card',
  '附件超过 20 MB': 'Attachment exceeds 20 MB',
  '页': ' page',
  '页存不下': 'page could not be saved',
  '验收证据': 'Review evidence',
  '麦克风已就绪': 'Microphone ready',
  '（无输出）': '(no output)',
  '（没有）': '(none)',
  '目录不可读': 'Directory unreadable',
  '空目录': 'Empty directory',
  '原件': 'Original',
  '编辑卡片路径': 'Edit card path',
  'HTML 卡片': 'HTML card',
  '私人卡片仅供作者查看': 'Private cards are visible only to the author',
  '私人标注有分歧，请在本机选择。': 'Private annotations differ; choose on this device.',
  '离开应用后，这张卡片会浮在屏幕上': 'This card will float over other apps after you leave',
  '两处修改可能影响原意，请选择要保留的文字。': 'The two edits may change the meaning; choose the text to keep.',
  '确认合并': 'Confirm merge',
  '稍后': 'Later'
};

// Whole sentences that carry a value or a name, translated without needing every combination.
/** @type {Array<[RegExp, string]>} */
const PHRASES = [
  [/^不可用：(.+)$/, 'Unavailable: $1'],
  [/^已识别：(.+)$/, 'Detected: $1'],
  [/^接口类型：(.+)$/, 'Interface type: $1'],
  [/^Reduction 电脑端 · (.+) · 朗读缓存 (.+) MB$/, 'Reduction desktop · $1 · Speech cache $2 MB'],
  [/^已复制到剪贴板：(.*)$/, 'Copied to clipboard: $1'],
  [/^已删除卡片“(.+)”$/, 'Deleted card "$1"'],
  [/^已导出到 ?(.+)$/, 'Exported to $1'],
  [/^已连接：(.+)$/, 'Connected: $1'],
  [/^正在渲染 ?(.+)$/, 'Rendering $1'],
  [/^渲染不了：(.*)$/, 'Cannot render: $1'],
  [/^PDF 已放进卡片，共 ?(.*)$/, 'PDF added to the card, $1'],
  [/^版本 (.+)$/, 'Version $1'],
  [/^Key：已设置$/, 'Key: Set'],
  [/^Key：未设置$/, 'Key: Not set'],
  [/^PDF 第 ?(.+)$/, 'PDF page $1'],
  [/^第 ?(.+?) ?页$/, 'Page $1'],
  [/^下载中 (\d+)%$/, 'Downloading $1%'],
  [/^正在下载 (\d+)%$/, 'Downloading $1%'],
  [/^安装更新 (.+)$/, 'Install update $1'],
  [/^数据同步服务可达 · (.+)$/, 'Sync service reachable · $1'],
  [/^· (\d+) 张任务$/, '· $1 tasks'],
  [/^检查时间：(.*)$/, 'Checked at: $1'],
  [/^(\d+) 个在跑$/, '$1 running'],
  [/^(\d+) 个已结束$/, '$1 finished'],
  [/^(\d+) 次$/, '$1 times'],
  [/^(\d+) 张图$/, '$1 images'],
  [/^(\d+) 分$/, '$1 min'],
  [/^(\d+) 秒$/, '$1 s'],
  [/^主机：(.*)$/, 'Host: $1'],
  [/^用户：(.*)$/, 'User: $1'],
  [/^系统：(.*)$/, 'System: $1'],
  [/^时间：(.*)$/, 'Time: $1'],
  [/^设备 (.*)$/, 'Device $1'],
  [/^音频缓存：(.*)$/, 'Audio cache: $1'],
  [/^Key：(.*)$/, 'Key: $1'],
  [/^电脑：未设置$/, 'Computer: Not set'],
  [/^电脑：(.*)$/, 'Computer: $1']
];

// What is the user's, not the interface's: messages, cards, the editors, names and paths.
const SKIP = [
  '.messages', '.bubble', '.markdown', '#messages',
  '.card-read', '.card-plan', '.card-editor', '#cardBody', '#cardPlan', '#cardEditor',
  '#cardText', '#cardNameInput', '#cardLivePreview', '#cardCrumbs', '.crumb',
  '.card-row', '.card-folder', '.run-text', '.tool-text', '#runRows',
  'textarea', 'input', 'pre', 'code', '[contenteditable]', '[translate="no"]', 'iframe',
  '.article', '.drawing', '.pdf-pages', '.bubble-pictures'
].join(',');

let activeLanguage = 'zh';
let writing = false;
let observer = null;
const textTranslations = new WeakMap();
const attributeTranslations = new WeakMap();
const fieldsWithInterfaceLabels = '#textInput, :is(#settingsSheet, #pcSheet, #modelSettingsConflict) :is(input, textarea, code)';

function skipped(node) {
  const element = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement;
  if (!element) return true;
  // Directory permissions and counts are interface labels alongside a user-defined workspace name.
  if (element.closest('#runRows .chief-native-space :is(.chief-row-name small, .chief-counts)')) return false;
  // The same labels on a bound folder row in the card directory, whose folder name is user text.
  if (element.closest('#cardList .directory-workspace-meta :is(small, .directory-task-counts, .directory-unknown, .directory-manage, .directory-folder-button)')) return false;
  try { return !!element.closest(SKIP); } catch (_) { return false; }
}

function translateText(raw) {
  const parts = raw.match(/^(\s*)([\s\S]*?)(\s*)$/);
  if (!parts) return raw;
  const leading = parts[1];
  const core = parts[2];
  const trailing = parts[3];
  if (!core || !/[\u4e00-\u9fff]/.test(core)) return raw;
  let translated = translateLine(core);
  if (translated === core && core.includes('\n')) {
    const joined = core.split('\n').map((line) => {
      const lineParts = line.match(/^(\s*)([\s\S]*?)(\s*)$/);
      if (!lineParts) return line;
      return lineParts[1] + translateLine(lineParts[2]) + lineParts[3];
    }).join('\n');
    if (joined !== core) translated = joined;
  }
  if (!translated || translated === core) return raw;
  return leading + translated + trailing;
}

function translateLine(core) {
  if (!core) return core;
  let translated = EN[core];
  if (translated) return translated;
  for (const [pattern, replacement] of PHRASES) {
    if (pattern.test(core)) return core.replace(pattern, replacement);
  }
  return core;
}

function translateTextNode(node) {
  if (skipped(node)) return;
  const raw = node.nodeValue;
  if (textTranslations.get(node)?.translation === raw) return;
  const next = translateText(raw);
  if (next === raw) {
    textTranslations.delete(node);
    return;
  }
  textTranslations.set(node, {source: raw, translation: next});
  node.nodeValue = next;
}

const ATTRS = ['placeholder', 'aria-label', 'title', 'alt', 'label'];

function translateAttributes(element) {
  if (skipped(element) && !element.matches(fieldsWithInterfaceLabels)) return;
  let translations = attributeTranslations.get(element);
  for (const name of ATTRS) {
    if (name === 'label' && !element.matches('#settingsSheet optgroup')) continue;
    const raw = element.getAttribute(name);
    if (raw === translations?.get(name)?.translation) continue;
    if (raw === null) {
      translations?.delete(name);
      continue;
    }
    const next = translateText(raw);
    if (next === raw) {
      translations?.delete(name);
      continue;
    }
    translations ??= new Map();
    translations.set(name, {source: raw, translation: next});
    element.setAttribute(name, next);
  }
  if (translations?.size) attributeTranslations.set(element, translations);
  else attributeTranslations.delete(element);
}

function walk(root, visit) {
  if (!root) return;
  if (root.nodeType === Node.TEXT_NODE) {
    visit(root);
    return;
  }
  if (root.nodeType !== Node.ELEMENT_NODE && root.nodeType !== Node.DOCUMENT_NODE) return;
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT);
  /** @type {Node|null} */
  let node = walker.currentNode;
  while (node) {
    if (node.nodeType === Node.TEXT_NODE) visit(node);
    else if (node.nodeType === Node.ELEMENT_NODE && activeLanguage === 'en') translateAttributes(node);
    node = walker.nextNode();
  }
}

function translateAll() {
  writing = true;
  walk(document.body, translateTextNode);
  writing = false;
}

function restoreAll() {
  writing = true;
  walk(document.body, (node) => {
    const entry = textTranslations.get(node);
    if (entry && node.nodeValue === entry.translation) node.nodeValue = entry.source;
    textTranslations.delete(node);
  });
  const elements = document.body.querySelectorAll('*');
  for (const element of elements) {
    const translations = attributeTranslations.get(element);
    if (!translations) continue;
    for (const [name, {source, translation}] of translations) {
      if (element.getAttribute(name) === translation) element.setAttribute(name, source);
    }
    attributeTranslations.delete(element);
  }
  writing = false;
}

function observe() {
  if (observer) return;
  observer = new MutationObserver((records) => {
    if (activeLanguage !== 'en' || writing) return;
    for (const record of records) {
      if (record.type === 'characterData') {
        translateTextNode(record.target);
      } else if (record.type === 'attributes') {
        translateAttributes(record.target);
      } else {
        for (const node of record.addedNodes) {
          if (node.nodeType === Node.TEXT_NODE) translateTextNode(node);
          else if (node.nodeType === Node.ELEMENT_NODE) walk(node, translateTextNode);
        }
      }
    }
  });
  observer.observe(document.body, {
    childList: true,
    subtree: true,
    characterData: true,
    attributes: true,
    attributeFilter: ATTRS
  });
}

export function applyLanguage(language) {
  activeLanguage = LANGS.includes(language) ? language : 'zh';
  document.documentElement.lang = activeLanguage === 'en' ? 'en' : 'zh-CN';
  renderSkinOptions();
  const select = /** @type {HTMLSelectElement|null} */ (document.getElementById('languageSelect'));
  if (select && select.value !== activeLanguage) select.value = activeLanguage;
  if (activeLanguage === 'en') {
    translateAll();
    observe();
  } else {
    restoreAll();
    if (observer) {
      observer.disconnect();
      observer = null;
    }
  }
  return activeLanguage;
}

function bind() {
  const language = /** @type {HTMLSelectElement|null} */ (document.getElementById('languageSelect'));
  const skin = /** @type {HTMLSelectElement|null} */ (document.getElementById('skinSelect'));
  if (language) {
    language.value = getLanguage();
    language.addEventListener('change', () => setLanguage(language.value));
  }
  if (skin) {
    skin.addEventListener('change', () => setSkin(skin.value));
  }
}

export function restoreAppearance(raw) {
  if (raw === undefined) return;
  const data = decodeAppearance(JSON.parse(raw), 'appearance');
  const language = data.language?.value ?? 'zh';
  const skin = data.skin?.value ?? catalog.fallback;
  write(LANG_KEY, language);
  write(SKIN_KEY, skin);
  applyLanguage(language);
  applySkin(skin);
}

bind();
applySkin(getSkin());
applyLanguage(getLanguage());
restoreAppearance(callBridge('loadAppearance'));
