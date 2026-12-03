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
      "chatgpt": {
        "baseUrl": "https://api.openai.com/v1",
        "model": "",
        "key": ""
      },
      "dsh": {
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
      "chatgpt": {
        "baseUrl": "https://api.openai.com/v1",
        "model": "",
        "key": ""
      },
      "dsh": {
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
      "chatgpt": {
        "baseUrl": "https://api.openai.com/v1",
        "model": "",
        "key": ""
      },
      "dsh": {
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
    },
    {
      "id": "chatgpt",
      "adapter": "completions",
      "credential": "openai-host",
      "profiles": [
        {
          "id": "chatgpt",
          "label": "GPT · API",
          "group": "GPT"
        }
      ]
    },
    {
      "id": "codex",
      "adapter": "codex",
      "credential": "host",
      "profiles": [
        {
          "id": "codex-sol",
          "label": "GPT-6.2-Sol",
          "group": "GPT",
          "model": "gpt-6.2-sol"
        },
        {
          "id": "codex-astra",
          "label": "GPT-6.2-Astra",
          "group": "GPT",
          "model": "gpt-6.2-astra"
        },
        {
          "id": "codex-6-1-terra",
          "label": "GPT-6.1 Terra",
          "group": "GPT",
          "model": "gpt-6.1-terra"
        },
        {
          "id": "codex-6-1-sol",
          "label": "GPT-6.1 Sol",
          "group": "GPT",
          "model": "gpt-6.1-sol"
        },
        {
          "id": "codex-6-astra",
          "label": "GPT-6 Astra",
          "group": "GPT",
          "model": "gpt-6-astra"
        },
        {
          "id": "codex-6-sol",
          "label": "GPT-6 Sol",
          "group": "GPT",
          "model": "gpt-6-sol"
        },
        {
          "id": "codex-6-luna",
          "label": "GPT-6 Luna",
          "group": "GPT",
          "model": "gpt-6-luna"
        },
        {
          "id": "codex-5-6-sol",
          "label": "GPT-5.6 Sol",
          "group": "GPT",
          "model": "gpt-5.6-sol"
        },
        {
          "id": "codex-5-6-terra",
          "label": "GPT-5.6 Terra",
          "group": "GPT",
          "model": "gpt-5.6-terra"
        },
        {
          "id": "codex-5-6-luna",
          "label": "GPT-5.6 Luna",
          "group": "GPT",
          "model": "gpt-5.6-luna"
        }
      ]
    },
    {
      "id": "gpt-dot",
      "adapter": "gpt-dot",
      "credential": "host",
      "profiles": [
        {
          "id": "dot-astra",
          "label": "GPT-Dot · GPT-6.2-Astra",
          "group": "GPT",
          "model": "gpt-6.2-astra-dot"
        },
        {
          "id": "dot-sol",
          "label": "GPT-Dot · GPT-6.2-Sol",
          "group": "GPT",
          "model": "gpt-6.2-sol-dot"
        },
        {
          "id": "dot-6-astra",
          "label": "GPT-Dot · GPT-6-Astra (legacy)",
          "group": "GPT",
          "model": "gpt-6-astra-dot"
        }
      ]
    },
    {
      "id": "dsh",
      "adapter": "completions",
      "credential": "openai-host",
      "profiles": [
        {
          "id": "dsh",
          "label": "DSH · API"
        }
      ]
    }
  ]
});
