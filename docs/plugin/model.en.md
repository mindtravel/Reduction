# Models

Model plugins give assistant, orchestrator, and worker their reasoning ability. Every call declares tools, sends a request, associates the result, and states what happens to resources on cancellation or failure. Model, role, and executor are independent choices: changing the model does not change permissions, and changing the executor does not change delivery semantics.

## Model plugins

Each provider is a model plugin declaring id, capabilities, default endpoint, and credential requirements. A new provider implements the shared interface, registers with PluginHost, and lets settings read the same definition instead of holding another model list.

| Part | Responsibility |
| --- | --- |
| Definition | id, display name, capabilities, default model, endpoint, credential reference |
| Session | request creation, streaming deltas, tool calls, cancellation, close |
| Routing | choose model and provider by role, handle fallback and combinations |
| Credentials | encrypted locally; re-encrypted by the receiver during paired sync |

An uninstalled provider is never reported as available. Saved role choices and credentials remain when a provider is absent, and settings show why it is unavailable.

## Role selection and request switching

A role selection stores the full “role → provider + model + options” configuration. The send path reads the same configuration as chat, workspace, and settings.

- Confirm the provider is installed, the model is available, and credentials are readable before sending.
- Streaming requests, tool continuation, and cancellation use the same session lease; configuration is not swapped mid-request.
- Changing configuration after a request starts does not change that request; a new attempt records the new configuration.
- When names collide, use the selected stable id instead of guessing by display name.

## Service capabilities

Service capabilities describe what a provider actually supports: text, streaming, tools, images, voice, or realtime sessions. Declaration and execution use the same effective capability.

- Declaring tool support while not sending tool schemas must be reported as unavailable.
- Unavailable states explain why: missing configuration, missing credential, unsupported model, network failure, or revoked access.
- The host gives an explicit fallback or refusal; it does not silently change the user's choice.
- Realtime voice such as GPT Realtime is configured and credentialed separately from ordinary text models.

## Model and harness boundary

`runtime/api` defines the model session contract, `runtime/chat` implements the shared loop, `runtime/lifecycle` manages task lifecycle, and provider adapters live under `plugin/model/`. A harness does not depend directly on one provider.

```mermaid
stateDiagram-v2
  direction TB
  state "Ready" as Ready
  state "Waiting for model" as Waiting
  state "Streaming" as Streaming
  state "Running tools" as Tools
  state "Done" as Done
  state "Failed" as Failed
  state "Cancelled" as Cancelled
  [*] --> Ready
  Ready --> Waiting: submit
  Waiting --> Streaming: first delta
  Waiting --> Failed: network or service failure
  Waiting --> Cancelled: cancel
  Streaming --> Tools: tool request
  Tools --> Waiting: tool results
  Streaming --> Done: normal end
  Streaming --> Failed: stream interrupted
  Streaming --> Cancelled: cancel
  Failed --> Waiting: retry by rule
```

### Sessions and continuation

- Every call has an explicit active session and close barrier.
- Tool continuation uses the same session lease; when release fails, keep the barrier and do not resend reasoning.
- Network retry and model budget waiting are different facts; retry counts cannot derive a budget state.
- Cancellation propagates first; late deltas cannot reopen a closed session.

### Transport

HTTP or command transport returns responses and underlying resources on one path. Timeout, connection failure, protocol error, and remote refusal keep their original class; a call is not marked released before resource close is confirmed.

## Combinations

The same role on phone and desktop should obtain consistent model configuration and credential availability; device-specific capability differences must be explainable. After adding or removing a provider, saved role selections, model configuration, and encrypted credentials remain, and paired devices read the current configuration from the desktop and recheck the original authorization generation.
