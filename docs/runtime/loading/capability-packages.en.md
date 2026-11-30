# Capability package API v1

In this device's Settings → Plugins, choose “Install extension package,” open a UTF-8 JSON file, and enable it. Import a higher version with the same ID to update it. Updates require re-enabling. Disabling, updating, or uninstalling invalidates previous bindings. Packages supply declared data; model credentials and actual file operations remain with the host.

Installing or updating stores the validated declaration in the personal library. After paired-device synchronization, another device can install or update from that library. Synchronization does not grant execution permission. Local uninstall retains the library copy; removing the library copy synchronizes its deletion. Activation and concrete hardware identifiers stay on the device. Changes do not alter the provider selected on another device. If the selected privacy extension is unavailable, public copy and export stop until authorization or provider selection is resolved. A workspace can explicitly return to its built-in Harness.

One package declares one provider. This example is for a desktop Chief node: it requests the node's already-authorized calculator, then returns the result to Chief. The node executor records arguments, success or failure, and verified artifact receipts.

```json
{
  "apiVersion": 1,
  "id": "ext-calculation",
  "version": 1,
  "kind": "harness",
  "name": "算术节点",
  "description": "通过节点计算器取得示例结果。",
  "provider": {
    "steps": [{"tool": "calculator", "arguments": {"expression": "2+2"}}],
    "result": "lastTool"
  }
}
```

IDs match `ext-[a-z][a-z0-9-]{0,40}`. A package is at most 48 KiB. Unknown fields are rejected.

| kind | provider example | Host interface |
| --- | --- | --- |
| model | `{"adapter":"completions"}` | Configure this package's own Chat Completions endpoint, model, and credentials in role model settings. |
| tool | `{"tool":"ext_example","before":"[","after":"]"}` | Accepts a string named text and adds the prefix and suffix. The tool name is the package ID with underscores. An optional operations array runs at most 24 text operations: trim, uppercase, lowercase, sha256, field (key selects a JSON string field), or replace (from and to specify literal text). |
| harness | Example above | Chief passes node context to the selected Harness. Sequential steps have no cumulative step or tool-round quota; each step still checks the current grant and binding version. An argument value such as `{"input":"assignment"}` can select assignment, role, deliverables, upstream, or lastTool. result is lastTool, assignment, or model. model receives the final step's result and continues execution. Chief decides whether to continue, adjust, pause, or stop based on actual receipts. |
| privacy | `{"redact":["内部编号"]}` | The host removes private markers, then the declared strings in order. Public destinations share this projection. |
| device | `{"type":"microphone","route":"RECOGNITION"}` | Android capture supports DEFAULT, BUILT_IN, RECOGNITION, and COMMUNICATION. Settings can also select a connected input with stable identity. Use system routing for temporary bus addresses or indistinguishable devices. |
| device | `{"type":"reminder","hour":8,"minute":30}` | Uses Android alarm and notification permissions to schedule a daily reminder in local time. |
| device | `{"type":"gaze","wasm":"…"}` | Gaze tracking in the Windows pet panel; the user selects a camera and starts calibration. |

Run `node dev/checks/platform/windows/storage-isolation.cjs --capability-packages` with temporary settings, library, and model HTTP fixtures to verify node execution and authorization receipts. Replace the flag with `--tool-plugins` for browser lifecycle tests. `--synced-providers` uses an independent SQLite peer and encrypted sync to check local-version retention, privacy projection, and camera release through desktop SSE while catalog polling is blocked. These tests require `:platform:windows:testClasses` and `:platform:windows:installDist`. Android's `capability-devices` instrumentation uses isolated preferences and simulated inputs for provider switching and restart readback.

A gaze module is Base64-encoded WebAssembly, at most 32 KiB. Its isolated Worker provides only the `host.pixels` import: linear memory with initial and maximum size of four pages. Address 0 contains a 64 × 48, one-byte grayscale frame in row order. Exports are `calibrate(i32 step, f64 x, f64 y)`, `track() -> i32`, `x() -> f64`, and `y() -> f64`. Calibration receives target numbers 1–9 and normalized viewport coordinates. A nonzero tracking result lets the host read coordinates in [0,1); zero means tracking is lost. Each Worker response has a two-second deadline. Switching or closing the provider terminates the Worker and its camera stream.
