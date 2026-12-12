const base = new URL('./api/', import.meta.url);
const mode = document.body.dataset.mode;
const byId = id => document.getElementById(id);
const status = byId('status');
const messages = {
  invalid_enrollment: '此激活链接已失效，请联系账号管理员。',
  password_mismatch: '两次输入的密码不一致。',
  weak_password: '建议使用至少 14 个字符，且与用户名不同的长密码或短语。',
  invalid_credentials: '用户名或密码有误。',
  try_later: '尝试次数较多，请稍后再试。',
  not_authenticated: '请先登录账号。',
  invalid_grant: '设备授权码已失效，请在设备上重新开始登录。',
};

function message(text) {
  status.textContent = text;
}

function useFragment() {
  const value = location.hash.slice(1);
  if (value) history.replaceState(null, '', location.pathname);
  return value;
}

async function call(path, body) {
  const response = await fetch(new URL(path, base), {
    method: body === undefined ? 'GET' : 'POST',
    credentials: 'same-origin',
    cache: 'no-store',
    headers: body === undefined ? {} : {'Content-Type': 'application/json'},
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (response.status === 204) return null;
  const data = await response.json();
  if (!response.ok) {
    const error = new Error(messages[data.error] ?? '暂时无法完成，请稍后再试。');
    error.code = data.error;
    throw error;
  }
  return data;
}

function onSubmit(form, action) {
  form.addEventListener('submit', async event => {
    event.preventDefault();
    const button = form.querySelector('button[type=submit]');
    if (button.disabled) return;
    button.disabled = true;
    message('');
    try {
      await action(new FormData(form));
    } catch (error) {
      message(error.message);
    } finally {
      button.disabled = false;
    }
  });
}

if (mode === 'activate') {
  const ticket = useFragment();
  const form = byId('activate');
  if (!/^[a-zA-Z0-9_-]{43}$/.test(ticket)) {
    message('请通过账号管理员提供的一次性链接打开此页。');
  } else {
    form.querySelector('button').disabled = false;
    onSubmit(form, async data => {
      await call('activate', {ticket, password: data.get('password'), confirm: data.get('confirm')});
      form.reset();
      form.hidden = true;
      byId('activation-done').hidden = false;
    });
  }
} else {
  const login = byId('login'), approve = byId('approve');
  if (approve) {
    const code = useFragment();
    if (/^[A-Z2-9]{4}-[A-Z2-9]{4}$/.test(code)) approve.elements.code.value = code;
    onSubmit(approve, async data => {
      await call('device/approve', {user_code: data.get('code')});
      approve.reset();
      approve.hidden = true;
      message('设备已获授权。请返回设备上的 Reduction。');
    });
  }

  function showSession(account) {
    login.hidden = !!account;
    byId('session').hidden = !account;
    byId('username').textContent = account?.username ?? '';
    if (approve) approve.hidden = !account;
  }

  onSubmit(login, async data => {
    const result = await call('login', {username: data.get('username'), password: data.get('password')});
    login.reset();
    showSession(result.account);
  });

  byId('logout').addEventListener('click', async event => {
    const button = event.currentTarget;
    if (button.disabled) return;
    button.disabled = true;
    try {
      await call('logout', {});
      showSession(null);
      message('已退出。');
    } catch (error) {
      message(error.message);
    } finally {
      button.disabled = false;
    }
  });

  call('session').then(data => showSession(data.account)).catch(error => {
    showSession(null);
    if (error.code !== 'not_authenticated') message(error.message);
  });
}

