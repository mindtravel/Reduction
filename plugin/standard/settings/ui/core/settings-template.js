// Generated from config/release by tools/release-settings.mjs.
export const DEFAULT_SETTINGS = Object.freeze({
  "assistantName": "",
  "wakePhrase": "",
  "apiKey": "",
  "roleModels": {
    "assistant": {
      "plugin": "deepseek",
      "deepseek": {
        "baseUrl": "https://api.deepseek.com",
        "model": "deepseek-flash",
        "key": ""
      }
    },
    "orchestrator": {
      "plugin": "deepseek",
      "deepseek": {
        "baseUrl": "https://api.deepseek.com",
        "model": "deepseek-flash",
        "key": ""
      }
    },
    "worker": {
      "plugin": "deepseek",
      "deepseek": {
        "baseUrl": "https://api.deepseek.com",
        "model": "deepseek-flash",
        "key": ""
      }
    }
  },
  "voice": "stella",
  "autoSpeak": true,
  "pcHost": "",
  "pcPort": 22,
  "pcUser": "",
  "webSearchEnabled": true,
  "calculatorEnabled": true,
  "wakeWordEnabled": false,
  "bargeInEnabled": true,
  "headsetMicEnabled": false,
  "opencodeEnabled": false,
  "opencodeWriteEnabled": false,
  "opencodeSessionId": "",
  "promptLibrary": {
    "versions": [],
    "assistantId": ""
  },
  "agentDirectories": []
});
export const MODEL_PLUGIN_CATALOG = Object.freeze({
  "version": 1,
  "providers": [
    {
      "id": "deepseek",
      "adapter": "completions",
      "credential": "required",
      "defaultBaseUrl": "https://api.deepseek.com",
      "defaultModel": "deepseek-flash",
      "environmentCredential": "DEEPSEEK_API_KEY",
      "officialBaseUrls": [
        "https://api.deepseek.com",
        "https://api.deepseek.com/v1"
      ],
      "profiles": [
        {
          "id": "deepseek",
          "label": "DeepSeek · API"
        }
      ]
    }
  ]
});
export const DESKTOP_DEFAULTS = Object.freeze({
  "mikaPhonePort": 8765
});
