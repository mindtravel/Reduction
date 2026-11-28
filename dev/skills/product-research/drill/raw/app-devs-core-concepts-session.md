> ## Documentation Index
> Fetch the complete documentation index at: https://docs.mentraglass.com/llms.txt
> Use this file to discover all available pages before exploring further.

# The session

> Your background-layer handle to everything on the glasses.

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

When your miniapp connects, the SDK hands your
[`registerMiniapp`](https://docs.mentraglass.com/app-devs/core-concepts/two-layer-architecture#the-background-layer)
handler a `session`. It lives in the **background layer**, and every capability
(display, microphone, sensors, storage) is a module on it.

```typescript src/background/index.ts theme={null}
import { registerMiniapp } from "@mentra/miniapp/background";

registerMiniapp((session) => {
  // session.userId       – who this user is
  // session.packageName  – your miniapp's package name
  // session.capabilities – what the connected glasses can do (null until ready)

  session.transcription.on((data) => {
    session.display.render([
      { type: "text", id: "caption", box: { x: 0, y: 0, w: 576, h: 288 }, text: data.text },
    ]);
  });
});
```

You don't create or connect the session yourself. The host does it and runs your
handler. Everything you do with the glasses goes through `session`. (For advanced
or testing use you can `new MiniappSession()` and call `connect()` directly, but a
normal miniapp never needs to.)

## Modules

Type `session.` in your editor and autocomplete shows everything. Each module is
covered in its own page.

### Output

| Module | What it does |
| - | - |
| [`session.display`](https://docs.mentraglass.com/app-devs/core-concepts/display/layouts) | Scenes of positioned text, images, and shapes on the glasses HUD. |
| [`session.speaker`](https://docs.mentraglass.com/app-devs/core-concepts/speakers/text-to-speech) | Play audio and text-to-speech. |
| [`session.led`](https://docs.mentraglass.com/app-devs/core-concepts/led/overview) | The LED on supported glasses. |

### Input & audio

| Module | What it does |
| - | - |
| [`session.transcription`](https://docs.mentraglass.com/app-devs/core-concepts/microphone/speech-to-text) | Real-time speech-to-text. |
| [`session.translation`](https://docs.mentraglass.com/app-devs/core-concepts/translation) | Real-time translation. |
| [`session.mic`](https://docs.mentraglass.com/app-devs/core-concepts/microphone/audio-chunks) | Raw audio chunks and voice-activity detection. |
| [`session.input`](https://docs.mentraglass.com/app-devs/core-concepts/input) | Glasses button presses and touchpad gestures. |

### Sensors & device

| Module | What it does |
| - | - |
| [`session.glasses`](https://docs.mentraglass.com/app-devs/core-concepts/glasses) | Battery and connection state of the glasses. |
| [`session.location`](https://docs.mentraglass.com/app-devs/core-concepts/location) | GPS: latest fix or a stream. |
| [`session.heading`](https://docs.mentraglass.com/app-devs/core-concepts/heading) | Compass heading. |
| [`session.imu`](https://docs.mentraglass.com/app-devs/core-concepts/imu) | Head position, and raw accelerometer on G2. |
| [`session.navigation`](https://docs.mentraglass.com/app-devs/core-concepts/navigation) | Turn-by-turn navigation. |

### Phone & system

| Module | What it does |
| - | - |
| [`session.phone`](https://docs.mentraglass.com/app-devs/core-concepts/phone) | Notifications, calendar events, and phone battery. |
| [`session.system`](https://docs.mentraglass.com/app-devs/core-concepts/system) | Share sheet, downloads, clipboard, open URL. |
| [`session.permissions`](https://docs.mentraglass.com/app-devs/core-concepts/permissions) | Which permissions your miniapp declared, and changes to them. |

### Storage & data

| Module | What it does |
| - | - |
| [`session.storage`](https://docs.mentraglass.com/app-devs/core-concepts/storage) | Persistent string key-value storage. |
| [`session.blob`](https://docs.mentraglass.com/app-devs/core-concepts/blob) | Persistent binary storage (files, images, audio). |
| [`session.auth`](https://docs.mentraglass.com/app-devs/core-concepts/auth) | A miniapp-scoped backend token and an authenticated `fetch`. |

### Glasses with cameras

| Module | What it does |
| - | - |
| [`session.camera`](https://docs.mentraglass.com/app-devs/core-concepts/camera/photos) | Photos and video on camera glasses. |
| [`session.stream`](https://docs.mentraglass.com/app-devs/core-concepts/stream) | Live streaming on camera glasses. |

### Interop & UI

| Module | What it does |
| - | - |
| [`session.actions`](https://docs.mentraglass.com/app-devs/core-concepts/miniapp-interop) | Expose actions Mentra AI can call. |
| [`session.ui`](https://docs.mentraglass.com/app-devs/core-concepts/two-layer-architecture#talking-between-layers) | The message bus to your UI layer. |
| [`session.cloud`](https://docs.mentraglass.com/app-devs/core-concepts/cloud) | Cloud-connection status. |

## Lifecycle

Subscribe to lifecycle events with `session.on(event, handler)`. Each returns an
unsubscribe function.

```typescript theme={null}
registerMiniapp((session) => {
  session.on("ready", () => {
    // CONNECT_ACK received. session.capabilities / userId are now populated.
  });

  session.on("visibility", (state) => {
    // "foreground" | "background": the user opened or left your miniapp.
  });

  session.on("disconnect", (reason) => {
    // The session ended.
  });
});
```

> [!WARNING]
>
> `session.capabilities`, `session.userId`, and the user's permissions are
> populated from the connect handshake, which lands **after** your handler first
> runs. Subscribe to events immediately, but read `capabilities` inside
> `session.on("ready", …)` (or `session.onCapabilitiesChange`). It's `null` before
> then.

If the background context crashes, the host respawns it and re-runs your handler
with backoff. See [crash recovery](https://docs.mentraglass.com/app-devs/core-concepts/two-layer-architecture.md#crash-recovery).

## Subscriptions

Registering a handler subscribes; calling the returned function unsubscribes. You
never manage subscriptions by hand.

```typescript theme={null}
const stop = session.transcription.on((data) => {
  session.display.render([
    { type: "text", id: "caption", box: { x: 0, y: 0, w: 576, h: 288 }, text: data.text },
  ]);
});

stop(); // unsubscribe
```

Every `.on()`, `.onUpdate()`, `.onChunk()`, `.onButtonPress()`, and the rest
return this cleanup function. Subscriptions are ref-counted internally: the SDK
only talks to the phone on the first subscribe and last unsubscribe of a given
stream.

> [!NOTE]
>
> A successful request means **accepted**, not **done**. For streaming capabilities,
> watch the stream for the real result rather than assuming the call already
> succeeded.

## Properties

| Property | Type | Description |
| - | - | - |
| `session.userId` | `string` | The user's ID (available after `ready`). |
| `session.packageName` | `string` | Your miniapp's package name. |
| `session.capabilities` | `GlassesCapabilities \| null` | What the connected glasses can do. `null` until `ready`. |
| `session.visibility` | `"foreground" \| "background"` | Whether the user is currently in your miniapp. |
| `session.colorScheme` | `"light" \| "dark"` | The host's current color scheme. |
| `session.ready` | `boolean` | Whether the connect handshake has completed. |

## Next steps

> [card] [Display](https://docs.mentraglass.com/app-devs/core-concepts/display/layouts.md)
>
> Show text and graphics on the glasses.

> [card] [Transcription](https://docs.mentraglass.com/app-devs/core-concepts/microphone/speech-to-text.md)
>
> Turn speech into text in real time.

> [card] [Storage](https://docs.mentraglass.com/app-devs/core-concepts/storage.md)
>
> Persist data across sessions.

> [card] [Actions](https://docs.mentraglass.com/app-devs/core-concepts/miniapp-interop.md)
>
> Let Mentra AI call your miniapp.


This documentation is built and hosted on [Mintlify](https://mintlify.com), a developer documentation platform.