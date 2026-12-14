import { androidOnlyMethods, checkBridgeArgs, checkBridgeResult } from './bridge-contract.js';

export function callBridge(method, ...args) {
  checkBridgeArgs(method, args);
  const bridge = window.Android;
  if (document.documentElement.classList.contains('desktop-client') && androidOnlyMethods.includes(method)) return undefined;
  if (!bridge || typeof bridge[method] !== 'function') return undefined;
  const result = bridge[method](...args);
  checkBridgeResult(method, result);
  return result;
}

/** As [callBridge], for a host answer that arrives later. The page stays live until it does. */
export async function callBridgeAsync(method, ...args) {
  checkBridgeArgs(method, args);
  const bridge = window.Android;
  if (document.documentElement.classList.contains('desktop-client') && androidOnlyMethods.includes(method)) return undefined;
  if (!bridge || typeof bridge[method] !== 'function') return undefined;
  const result = await bridge[method](...args);
  checkBridgeResult(method, result);
  return result;
}
