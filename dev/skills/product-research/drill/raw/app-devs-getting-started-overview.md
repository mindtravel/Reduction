> ## Documentation Index
> Fetch the complete documentation index at: https://docs.mentraglass.com/llms.txt
> Use this file to discover all available pages before exploring further.

# Overview

> Build on-device apps for smart glasses with the Mentra Miniapp SDK.

> [!WARNING]
>
> **Mentra Miniapp SDK beta**
>
> The SDK is in beta, so its APIs may change before general availability.
>
> To put a miniapp in front of users, host it at an HTTPS URL and share the link,
> or get it listed in the Mentra Miniapp Store. See
> [Publish your miniapp](https://docs.mentraglass.com/app-devs/getting-started/publish.md).
>
> Developing on Mentra Live? We recommend using the
> [Mentra Bluetooth SDK](https://docs.mentraglass.com/bluetooth-sdk/overview.md).
>
> The developer tools are available in the Mentra App under **Settings →
> Miniapp Developer Settings**.
>
> Share feedback with an in-app bug report, on
> [Discord](https://discord.gg/5ukNvkEAqT), or by email at
> [help@mentra.glass](mailto:help@mentra.glass).

MentraOS is the operating system for smart glasses. A **miniapp** is an app that
runs on the user's phone, inside the Mentra App, and drives the glasses through the
Mentra Miniapp SDK (`@mentra/miniapp`). You write a bundle that runs on the
user's device, host it at an HTTPS URL, and people install it from that URL.
Submit it to the Mentra Miniapp Store to get it listed. See
[Publish your miniapp](https://docs.mentraglass.com/app-devs/getting-started/publish.md).

> [!NOTE]
>
> Building a mobile app that connects directly to glasses over Bluetooth? Use the
> [Bluetooth SDK docs](https://docs.mentraglass.com/bluetooth-sdk/overview.md) instead.

> [!NOTE]
>
> **Looking for the `@mentra/sdk` cloud SDK?** Apps used to be cloud-hosted
> servers built with `@mentra/sdk`. They're now built on-device with the Mentra
> Miniapp SDK (`@mentra/miniapp`), which these docs cover. The older cloud SDK
> docs live at [mentraglass.com/legacy](https://mentraglass.com/legacy).

## How a miniapp is built

Every miniapp has **two layers**:

* **Background**: an always-on JavaScript context (no DOM) that owns all the
  glasses logic: subscribing to the microphone, drawing to the display, reacting
  to button presses. It holds your `session`.
* **UI**: an on-demand WebView (React + your styles) that opens when the user
  taps your miniapp's tile, and is torn down when they leave. It has no direct
  hardware access; it talks to the background layer over a typed message bus.

This split exists so dozens of miniapps can stay resident on a phone without each
one holding a heavyweight WebView in memory. See
[Two-layer architecture](https://docs.mentraglass.com/app-devs/core-concepts/two-layer-architecture.md) for the
full picture.

## Hello world

This background entry shows text on the glasses when the user presses a button:

```typescript src/background/index.ts theme={null}
import { registerMiniapp } from "@mentra/miniapp/background";

registerMiniapp((session) => {
  // Runs once the miniapp connects. `session` is your handle to the glasses.
  // display.render() replaces the frame; a stable id updates the element in
  // place. Boxes are raw device px — see session.capabilities.display.
  const hud = { x: 0, y: 0, w: 576, h: 288 };
  session.input.onButtonPress(() => {
    session.display.render([{ type: "text", id: "hud", box: hud, text: "Hello from MentraOS!" }]);
  });

  // React to what the user says.
  session.transcription.on((data) => {
    session.display.render([{ type: "text", id: "hud", box: hud, text: data.text }]);
  });
});
```

You don't `new` a server or call `start()`. The host evaluates your background
bundle and hands you a `session`. Everything you do with the glasses goes through
[`session`](https://docs.mentraglass.com/app-devs/core-concepts/session).

## The toolchain

Three npm packages, but you only ever invoke one of them directly:

| Package | Role | Where it lives |
| - | - | - |
| [`create-mentra-miniapp`](https://www.npmjs.com/package/create-mentra-miniapp) | Scaffolds a new project. Run once via `bunx`, never installed. | N/A |
| [`@mentra/miniapp`](https://www.npmjs.com/package/@mentra/miniapp) | The runtime SDK you `import` (`session.*`, React hooks). | your `dependencies` |
| [`@mentra/miniapp-cli`](https://www.npmjs.com/package/@mentra/miniapp-cli) | The `mentra-miniapp` CLI (`dev` / `pack` / `release`). | your `devDependencies` |

`create-mentra-miniapp` writes a `package.json` that already pins the other two,
so a single `bun install` brings everything down.

## What you could build

* **Live captions** that show spoken words on the HUD
* **Real-time translation** for conversations
* **Hands-free note-taking** triggered by a button or your voice
* **Navigation** prompts on supported glasses
* **Teleprompters**, fitness coaches, inspection checklists, and more

## Next steps

> [card] [Quickstart](https://docs.mentraglass.com/app-devs/getting-started/quickstart.md)
>
> Scaffold, run, and load a miniapp on your phone in minutes.

> [card] [Two-layer architecture](https://docs.mentraglass.com/app-devs/core-concepts/two-layer-architecture.md)
>
> How the background and UI layers work and talk to each other.

> [card] [The session](https://docs.mentraglass.com/app-devs/core-concepts/session.md)
>
> The object that connects you to the glasses.

> [card] [Mobile Bluetooth apps](https://docs.mentraglass.com/bluetooth-sdk/overview.md)
>
> Connecting to glasses directly over BLE instead.


This documentation is built and hosted on [Mintlify](https://mintlify.com), a developer documentation platform.