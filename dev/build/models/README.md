# 模型和语音运行库

中文 · [English](README.en.md)

仓库里不放下面这几样：它们有几十 MB。clone 之后跑一次：

```bash
dev/build/models/fetch-models.sh
```

默认运行会从上游下载缺失或校验不通过的依赖，逐个核对 sha256，再部署到下表中的 App 目录。校验通过的缓存不会重复下载。缓存默认放在 `.models/`（不入库），可用 `REDUCTION_MODEL_CACHE` 指定其他目录。

| 命令 | 行为 |
| --- | --- |
| `dev/build/models/fetch-models.sh` | 下载所需依赖、校验并部署。 |
| `dev/build/models/fetch-models.sh --check` | 严格只读地校验缓存文件是否齐全、sha256 是否匹配；不下载，不创建、覆盖或删除文件。缓存缺失或损坏时返回非零状态。 |
| `dev/build/models/fetch-models.sh --offline` | 仅使用校验通过的本地缓存解包、复制并部署，不下载；缓存缺失或损坏时返回非零状态。 |

`--check` 检查的是缓存，成功不代表 App 目录中已部署的文件完整。需要从缓存准备构建输入时使用 `--offline`。

| 放到哪 | 是什么 | 上游 | 大小 | sha256 |
| --- | --- | --- | --- | --- |
| `platform/android/libs/sherpa-onnx-arm64.aar` | 语音运行库（sherpa-onnx 2.0.1） | [sherpa-onnx v2.0.1](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.1) 的 `sherpa-onnx-2.0.1.aar` | 47.2 MB | `a8d09d1d32f3eb8520482c6d3d43fae674681c5b050385967c70a3c2c9bf0ee7` |
| `platform/android/src/main/assets/kws-en/` | 唤醒词 “Hi Reduction” 的英文关键词模型 | [kws-models](https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models) 的 `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2` | 16.8 MB | `f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a` |
| `platform/android/src/main/assets/kws/` | 结束词“完毕”的中文关键词模型（mobile 版） | 同上，`sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile.tar.bz2` | 31.1 MB | `b812a043aef628a6915f89cb9a94e55f8e87e89ff904b516f822d7e0a3e6de2b` |
| `platform/android/resources/assets/vad/silero_vad.onnx` | 判断有没有人在说话的 Silero VAD v4 | 同上，`asr-models` 里的 `silero_vad_v4.onnx` | 1.7 MB | `a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28` |

两个关键词模型解开后，脚本把 encoder、decoder、joiner 改名成 `encoder.onnx`、`decoder.onnx`、`joiner.onnx` 放进 App，并按 `keywords.txt` 写入要认的词。想换别的模型或别的关键词，改脚本开头那几行配置。

中文关键词模型有完整版和 mobile 版，这里用 mobile：体积小五分之一，在 111 段实际录音上认出“完毕”的次数与完整版相同（93 段），比完整版还多。它认的是拼音字母 `w án b ì`，所以“完毕”两个字写在 `keywords.txt` 的 `@` 后面只是标注。
