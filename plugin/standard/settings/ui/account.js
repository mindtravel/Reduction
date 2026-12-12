const native = /** @type {any} */ (window).ReductionAccountNative;
const desktop = document.documentElement.classList.contains('desktop-client');
const section = document.getElementById('accountSettings');
const sheet = document.getElementById('settingsSheet');
let accountRequest;

/** Used only when the phone's computer panel opens or the owner submits a code. */
export async function readReductionAccount() {
  if (!accountRequest || desktop) return null;
  try { return await accountRequest('status'); }
  catch { return {status:'unavailable'}; }
}

/** The account transport carries only commands and view state. Native code retains the device proof and session. */
function mountAccount() {
  if (window.top !== window || !section || !sheet || (!desktop && !native)) return;
  const status = document.getElementById('accountStatus');
  const username = document.getElementById('accountUsername');
  const signIn = /** @type {HTMLButtonElement} */ (document.getElementById('accountSignIn'));
  const cancel = /** @type {HTMLButtonElement} */ (document.getElementById('accountCancel'));
  const signOut = /** @type {HTMLButtonElement} */ (document.getElementById('accountSignOut'));
  const retry = /** @type {HTMLButtonElement} */ (document.getElementById('accountRetry'));
  const computer = /** @type {HTMLButtonElement} */ (document.getElementById('accountComputerCodes'));
  const pending = new Map();
  const notices = {
    'approval-ended':'本次登录已结束，请重新开始。',
    'browser-unavailable':'无法打开系统浏览器。',
    expired:'登录已过期，请重新登录。',
    'revocation-unconfirmed':'已从本机退出，服务器注销未确认。',
    'service-unavailable':'暂时无法确认账户状态。',
  };
  const states = {
    'signed-out':'未登录',
    pending:'请在浏览器确认登录，然后返回此处。',
    'signed-in':'已登录',
    unavailable:'账户服务暂不可用。',
  };
  let state = '';
  let busy = false;
  let unsupported = false;
  let pollTimer;

  if (!desktop) native.onmessage = event => {
    let reply;
    try { reply = JSON.parse(event.data); } catch { return; }
    pending.get(reply.id)?.(reply.account);
  };

  function call(action) {
    if (desktop) {
      return fetch('/account-client', {method:'POST', credentials:'omit', cache:'no-store',
        referrerPolicy:'same-origin', headers:{'Content-Type':'application/json', 'X-Reduction':'1'},
        body:JSON.stringify({action}), signal:AbortSignal.timeout(25_000)})
        .then(response => {
          if (response.status === 404) {
            unsupported = true;
            section.hidden = true;
            return null;
          }
          if (!response.ok) throw Error('Account transport unavailable');
          return response.json();
        });
    }
    return new Promise((resolve, reject) => {
      const id = crypto.randomUUID();
      const timer = setTimeout(() => { pending.delete(id); reject(Error('Account transport timed out')); }, 25_000);
      pending.set(id, value => { clearTimeout(timer); pending.delete(id); resolve(value); });
      native.postMessage(JSON.stringify({id, action}));
    });
  }
  accountRequest = call;

  function render(value) {
    if (unsupported) return;
    section.hidden = false;
    state = Object.hasOwn(states, value?.status) ? value.status : 'unavailable';
    status.textContent = notices[value?.message] || states[state];
    username.textContent = state === 'signed-in' ? String(value.username || '') : '';
    username.hidden = !username.textContent;
    signIn.hidden = state === 'signed-in' || state === 'pending' || value?.canLogout === true;
    cancel.hidden = state !== 'pending';
    signOut.hidden = value?.canLogout !== true;
    retry.hidden = state !== 'unavailable';
    computer.hidden = !desktop || state !== 'signed-in';
    if (state === 'pending' && !sheet.classList.contains('hidden') && !document.hidden) {
      pollTimer = setTimeout(() => execute('poll'), Math.max(500, Math.min(60_000, Number(value.pollAfterMs) || 3_000)));
    }
  }

  async function execute(action) {
    if (busy || unsupported) return;
    busy = true;
    clearTimeout(pollTimer);
    for (const button of [signIn,cancel,signOut,retry,computer]) button.disabled = true;
    try { render(await call(action)); }
    catch { render({status:'unavailable'}); }
    finally {
      busy = false;
      for (const button of [signIn,cancel,signOut,retry,computer]) button.disabled = false;
    }
  }

  signIn.onclick = () => execute('start');
  cancel.onclick = () => execute('cancel');
  signOut.onclick = () => execute('logout');
  retry.onclick = () => execute('status');
  computer.onclick = async () => {
    computer.disabled = true;
    try {
      const result = await call('computer');
      if (result?.ready !== true) throw Error('Computer is not available');
      document.getElementById('desktopPhoneAssistant')?.click();
    } catch { status.textContent = '该账户暂无法通过公网连接本机个人库。'; }
    finally { computer.disabled = false; }
  };
  const whenVisible = () => {
    clearTimeout(pollTimer);
    if (!sheet.classList.contains('hidden') && !document.hidden) execute(state === 'pending' ? 'poll' : 'status');
  };
  new MutationObserver(whenVisible).observe(sheet, {attributes:true, attributeFilter:['class']});
  document.addEventListener('visibilitychange', whenVisible);
  if (!desktop) section.hidden = false;
}

mountAccount();
