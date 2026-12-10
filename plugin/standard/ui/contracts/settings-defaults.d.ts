/** Runtime module adjacent to the generated host-payload.js in the shared Web assets. */
export const MODEL_PROFILES: Readonly<Record<string, {
  readonly id: string;
  readonly model?: string;
  readonly defaultBaseUrl?: string;
  readonly defaultModel?: string;
}>>;
export const CUSTOM_PROFILE: string;
