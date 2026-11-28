import type {
  BridgeArguments, BridgeMethod, BridgeResult,
} from '../../../contracts/bridge-contract.js';

/** undefined also represents an unavailable host, such as a detached preview. */
export function callBridge<M extends BridgeMethod>(method: M, ...args: BridgeArguments<NoInfer<M>>): BridgeResult<M> | undefined;
