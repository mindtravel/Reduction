> ## Documentation Index
> Fetch the complete documentation index at: https://docs.mentraglass.com/llms.txt
> Use this file to discover all available pages before exploring further.

# Quickstart

> Scaffold a Mentra miniapp and run it on your phone in a few minutes.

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

This Quickstart goes from zero to a miniapp running on your glasses. You need a
phone, [Bun](https://bun.sh/docs/installation), and basic TypeScript. You can do
the whole thing **without glasses**: the display just won't have anywhere to draw.

> [!NOTE]
>
> Building a mobile app that connects directly to glasses over Bluetooth? Use the
> [Bluetooth SDK Quickstart](https://docs.mentraglass.com/bluetooth-sdk/quickstart.md) instead.

> [!NOTE]
>
> **Looking for the `@mentra/sdk` cloud SDK?** Apps used to be cloud-hosted
> servers built with `@mentra/sdk`. They're now built on-device with the Mentra
> Miniapp SDK (`@mentra/miniapp`), which these docs cover. The older cloud SDK
> docs live at [mentraglass.com/legacy](https://mentraglass.com/legacy).

### Step 1: Install the Mentra App

Install the Mentra App on your Android or iPhone from
[MentraGlass.com/OS](https://mentraglass.com/os), sign in, and connect your
glasses (if you have them).

### Step 2: Scaffold a project

```bash theme={null}
bunx create-mentra-miniapp my-miniapp
```

The scaffolder asks for a project name and the kind of glasses you're targeting
(**display** glasses like Even Realities G1/G2 and Vuzix Z100, or **camera**
glasses like Mentra Live), then generates a ready-to-run two-layer project.

```bash theme={null}
cd my-miniapp
bun install
```

`bun install` pulls in [`@mentra/miniapp`](https://www.npmjs.com/package/@mentra/miniapp)
(the runtime) and [`@mentra/miniapp-cli`](https://www.npmjs.com/package/@mentra/miniapp-cli)
(the `mentra-miniapp` tooling) automatically.

### Step 3: Start the dev server

```bash theme={null}
bun dev
```

This validates your `miniapp.json`, builds both layers, serves them over your
LAN, and prints a **QR code** plus its local-network miniapp URL,
`http://<your-lan-ip>:<port>/`. It hot-reloads on save and forwards the
miniapp's console logs back to your terminal.

### Step 4: Load it on your phone

In the Mentra App, go to **Settings → Miniapp Developer Settings → Scan Miniapp
QR Code** and scan the QR from your terminal.

> [!NOTE]
>
> Your phone and your laptop must be on the **same Wi-Fi network**. `bun dev`
> watches for Wi-Fi changes and reprints the QR if your LAN IP moves.
>
> On Android you can skip the Wi-Fi requirement entirely: plug the phone in and
> run `bun dev --usb`. The CLI sets up `adb reverse` and points the QR at the
> phone's own loopback address, so guest networks and client isolation stop
> mattering.

The miniapp installs and starts. In the starter project, pressing a glasses
button shows text on the display, and opening the miniapp's UI tile shows a
round-trip latency demo between the UI and background layers.

## Understanding the starter

A scaffolded miniapp has two entry points wired together by a shared, typed
channel registry:

```
my-miniapp/
├── miniapp.json              # manifest: package name, permissions, hardware, entries
├── build.ts                  # bundles both layers
└── src/
    ├── background/index.ts   # always-on glasses logic: owns the session
    ├── ui/                   # the on-demand WebView (React)
    └── shared/channels.ts    # typed messages between the two layers
```

**Background**: owns the `session` and all glasses logic:

```typescript src/background/index.ts theme={null}
import { registerMiniapp } from "@mentra/miniapp/background";
import "../shared/channels";

registerMiniapp((session) => {
  session.input.onButtonPress(() => {
    // render() replaces the whole frame — a full-canvas text element here.
    // Box coordinates are raw device px from session.capabilities.display.
    const d = session.capabilities?.display;
    session.display.render([
      { type: "text", id: "hello", box: { x: 0, y: 0, w: d?.width ?? 576, h: d?.height ?? 288 }, text: "Hello from MentraOS" },
    ]);
  });

  // Reply to a "ping" from the UI with a "pong".
  session.ui.on("ping", ({ at }) => {
    session.ui.send("pong", { at: Date.now(), roundtripMs: Date.now() - at });
  });
});
```

**UI**: a normal React app that talks to the background over `mentra`. It has no
direct hardware access:

```tsx src/ui/App.tsx theme={null}
export function App() {
  useEffect(() => mentra.on("pong", ({ roundtripMs }) => { /* update UI */ }), []);
  return <button onClick={() => mentra.send("ping", { at: Date.now() })}>Ping</button>;
}
```

**Shared channels**: the single source of truth for what flows between the two
layers, enforced at compile time:

```typescript src/shared/channels.ts theme={null}
export interface Channels {
  ping: { at: number };                          // UI → background
  pong: { at: number; roundtripMs: number };     // background → UI
}
```

## Next steps

> [card] [Two-layer architecture](https://docs.mentraglass.com/app-devs/core-concepts/two-layer-architecture.md)
>
> How background and UI work and communicate.

> [card] [The session](https://docs.mentraglass.com/app-devs/core-concepts/session.md)
>
> Every capability you can reach on the glasses.

> [card] [The manifest](https://docs.mentraglass.com/app-devs/core-concepts/miniapp-manifest.md)
>
> Permissions, hardware requirements, and entry points.

> [card] [Test a release](https://docs.mentraglass.com/app-devs/getting-started/distribution.md)
>
> Pack a release and install it on local test devices.


This documentation is built and hosted on [Mintlify](https://mintlify.com), a developer documentation platform.