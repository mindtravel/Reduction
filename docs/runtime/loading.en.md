# Capability packages and loading

A capability package declares one kind of extension as installable, enableable data. The device selects a UTF-8 JSON file from “Install extension package”, validates it, stores it in the personal library, and enables it locally. Importing a higher version with the same id updates it; disabling, updating, or uninstalling invalidates old bindings.

A package provides declared data only. Model keys and actual file operations remain owned by the host. Syncing to a paired device only makes the package installable; it grants no execution permission. Local enabled state and hardware identity stay on the installing device. Uninstalling locally keeps the library copy; selecting “Remove library copy” synchronizes the deletion.

## Package structure

```json
{
  "apiVersion": 1,
  "id": "ext-calculation",
  "version": 1,
  "kind": "harness",
  "name": "Arithmetic node",
  "description": "Gets an example result through the node calculator.",
  "provider": {
    "steps": [{"tool": "calculator", "arguments": {"expression": "2+2"}}],
    "result": "lastTool"
  }
}
```

- Ids match `ext-[a-z][a-z0-9-]{0,40}`; one package is at most 48 KiB; unknown fields are rejected.
- One package declares one provider; `kind` selects the host interface.
- `model` uses package-specific endpoint, model, and credential; `tool` declares string operations; `harness` executes steps; `privacy` removes private marks and named words from public output; `device` declares microphone, reminders, eye tracking, and other local capabilities.
- Version only increases; updating requires enabling again.

## Lifecycle

```mermaid
stateDiagram-v2
  direction TB
  state "Absent" as Absent
  state "Stored" as Stored
  state "Enabled" as Enabled
  state "Disabled" as Disabled
  state "Rejected" as Rejected
  [*] --> Absent
  Absent --> Stored: import and validate
  Stored --> Enabled: enable locally
  Enabled --> Disabled: disable
  Disabled --> Enabled: enable again
  Stored --> Rejected: invalid version or fields
  Enabled --> Stored: update or uninstall
```

- Import validates fields, size, version, and id; failure leaves existing packages unchanged.
- Enabling reads current device capabilities and authorization; missing hardware or permission shows an unavailable reason.
- Update, disable, or uninstall invalidates old bindings; running tasks check the original snapshot, while new calls use the new binding.
- When a privacy extension is unavailable on the device, public copy and export stop; the user can reauthorize or choose another rule.

## Host interface

The loading layer discovers, parses, and assembles; it does not execute business logic.

- Package declarations are stored in the personal library; enabled state stays on the device.
- The host turns declarations into plugin instances and supplies only the contract context.
- Tool arguments, success and failure, and artifact receipts are recorded by the actual executor.
- Declared capability and actual execution use the same definition; missing capability returns an explicit state rather than fake success.
- A workspace may explicitly switch back to the built-in harness; switching does not alter saved business data.

## Sync and isolation

- Paired devices can install or update from the personal library after declarations sync; sync itself grants no execution permission.
- Local uninstall keeps the library copy; removing the library copy synchronizes deletion.
- Disable, update, or uninstall on one device does not change another device's chosen provider.
- Capability packages, workspace directories, and model credentials are located separately; tests use isolated configuration and temporary libraries.
