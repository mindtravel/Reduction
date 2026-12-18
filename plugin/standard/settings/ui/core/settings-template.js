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
      },
      "opencode-go": {
        "baseUrl": "",
        "model": "",
        "key": ""
      }
    },
    "orchestrator": {
      "plugin": "deepseek",
      "deepseek": {
        "baseUrl": "https://api.deepseek.com",
        "model": "deepseek-flash",
        "key": ""
      },
      "opencode-go": {
        "baseUrl": "",
        "model": "",
        "key": ""
      }
    },
    "worker": {
      "plugin": "deepseek",
      "deepseek": {
        "baseUrl": "https://api.deepseek.com",
        "model": "deepseek-flash",
        "key": ""
      },
      "opencode-go": {
        "baseUrl": "",
        "model": "",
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
  "wakeWordEnabled": false,
  "bargeInEnabled": true,
  "headsetMicEnabled": false,
  "summaryBeforeCut": true,
  "summaryFolder": "助手记忆",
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
      "name": "DeepSeek",
      "adapter": "completions",
      "credential": "required",
      "defaultBaseUrl": "https://api.deepseek.com",
      "defaultModel": "deepseek-flash",
      "inputs": [
        "text",
        "image"
      ],
      "environmentCredential": "DEEPSEEK_API_KEY",
      "officialBaseUrls": [
        "https://api.deepseek.com",
        "https://api.deepseek.com/v1"
      ],
      "reasoningEfforts": [
        "low",
        "high",
        "max"
      ],
      "thinking": true,
      "reasoningContent": true,
      "promptCache": true,
      "balance": {
        "url": "https://api.deepseek.com/user/balance",
        "list": "balance_infos",
        "amount": "total_balance",
        "currency": "currency",
        "available": "is_available"
      },
      "profiles": [
        {
          "id": "deepseek",
          "label": "DeepSeek V4.1 Flash · 1214（默认）"
        }
      ]
    },
    {
      "id": "opencode-go",
      "name": "OpenCode Go",
      "adapter": "completions",
      "credential": "required",
      "defaultBaseUrl": "https://opencode.ai/zen/go/v1",
      "defaultModel": "kimi-k3",
      "environmentCredential": "OPENCODE_API_KEY",
      "officialBaseUrls": [
        "https://opencode.ai/zen/go/v1"
      ],
      "sessionHeader": "x-opencode-session",
      "reasoningContent": true,
      "profiles": [
        {
          "id": "opencode-go",
          "label": "OpenCode Go"
        }
      ]
    }
  ]
});
export const DESKTOP_DEFAULTS = Object.freeze({
  "mikaPhonePort": 8765
});
