// The desktop host that the workspace and waiting-list checks share. installDesktopShell runs in the
// page before the check's own host: it supplies the bridge every screen reads at start, the language
// and skin, and the desktop-client class. A check then adds or replaces bridge methods on window.Android.

export function installDesktopShell({settings, activity, skin = 'white_minimal', desktop = true}) {
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    loadAppearance: () => JSON.stringify({language: {value: 'zh'}, skin: {value: skin}}),
    setAppearance: () => true,
    loadHistory: () => '[]',
    installedModelProviders: () => '[]',
    hasMicPermission: () => false,
    pcState: () => 'connected',
    pcConnectionStatus: () => JSON.stringify({state: 'connected', transport: 'ssh', sshConnected: true,
      checkedAt: Date.now(), validForMs: 60000}),
    voiceState: () => '{"state":"IDLE"}',
    updateState: () => 'idle',
    updateVersion: () => '',
    agentActivity: () => activity,
    agentActivityHistory: () => activity,
    publicCardPrivacy: () => 'redact-private',
    mikaPhoneSettings: () => '{"enabled":false,"configured":false,"baseUrl":""}',
    copyText: () => {},
    canShareCard: () => true,
    memoView: () => '{}',
    setMemoDone: () => false,
  };
  try {
    localStorage.setItem('reduction.skin', skin);
    localStorage.setItem('reduction.lang', 'zh');
  } catch (_) {}
  if (!desktop) return;
  const mark = () => {
    if (!document.documentElement) return false;
    document.documentElement.classList.add('desktop-client');
    return true;
  };
  if (!mark()) {
    const observer = new MutationObserver(() => { if (mark()) observer.disconnect(); });
    observer.observe(document, {childList: true});
  }
}

// waitForFunction runs in an isolated world; this reads the page's own fixture from the main world.
export async function waitUntil(page, predicate, value) {
  const deadline = Date.now() + 7000;
  while (Date.now() < deadline) {
    if (await page.evaluate(predicate, value)) return;
    await new Promise(resolve => setTimeout(resolve, 50));
  }
  throw new Error('waitUntil timed out');
}

export async function settleFrames(page) {
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() =>
    requestAnimationFrame(() => setTimeout(resolve, 0)))));
}

/** Host calls by action, from window.workspaceFixture, and card reads, from window.cardReads. */
export async function callCounts(page) {
  return page.evaluate(() => {
    const actions = {};
    for (const call of window.workspaceFixture.snapshot().calls) actions[call.action] = (actions[call.action] || 0) + 1;
    const cardReads = {};
    for (const name of window.cardReads) cardReads[name] = (cardReads[name] || 0) + 1;
    return {actions, cardReads};
  });
}

/** Saves a full-page screenshot into `output` and lists it in `report.screenshots`; no-op without output. */
export async function capturePage(output, report, page, name) {
  if (!output) return;
  const file = name + '.png';
  await page.screenshot({path: output + '/' + file, fullPage: true});
  report.screenshots.push(file);
}
