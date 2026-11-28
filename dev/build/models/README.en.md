# Models and speech runtime

[中文](README.md) · English

The repository does not include the following items: they are tens of MB. After cloning, run once:

```bash
dev/build/models/fetch-models.sh
```

By default, the script downloads missing dependencies or replaces cached files that fail verification, checks each sha256, and deploys the files to the App directories below. Valid cached files are not downloaded again. The cache defaults to `.models/` (not committed); set `REDUCTION_MODEL_CACHE` to use another directory.

| Command | Behavior |
| --- | --- |
| `dev/build/models/fetch-models.sh` | Download the required dependencies, verify them, and deploy them. |
| `dev/build/models/fetch-models.sh --check` | Strictly read-only: check that cached files exist and match their sha256 values. Do not download, create, overwrite, or delete files. Missing or corrupt cache files produce a nonzero exit status. |
| `dev/build/models/fetch-models.sh --offline` | Unpack, copy, and deploy only from verified local cache files, without downloading. Missing or corrupt cache files produce a nonzero exit status. |

`--check` validates the cache; success does not mean the files already deployed in the App directories are complete. Use `--offline` to prepare build inputs from the cache.

| Where it goes | What it is | Upstream | Size | sha256 |
| --- | --- | --- | --- | --- |
| `platform/android/libs/sherpa-onnx-arm64.aar` | Speech runtime (sherpa-onnx 2.0.1) | `sherpa-onnx-2.0.1.aar` of [sherpa-onnx v2.0.1](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.1) | 47.2 MB | `a8d09d1d32f3eb8520482c6d3d43fae674681c5b050385967c70a3c2c9bf0ee7` |
| `platform/android/src/main/assets/kws-en/` | English keyword model for the wake word “Hi Reduction” | `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2` of [kws-models](https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models) | 16.8 MB | `f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a` |
| `platform/android/src/main/assets/kws/` | Chinese keyword model for the end word “完毕” (mobile version) | Same as above, `sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile.tar.bz2` | 31.1 MB | `b812a043aef628a6915f89cb9a94e55f8e87e89ff904b516f822d7e0a3e6de2b` |
| `platform/android/resources/assets/vad/silero_vad.onnx` | Silero VAD v4 that determines whether someone is speaking | Same as above, `silero_vad_v4.onnx` in `asr-models` | 1.7 MB | `a35ebf52fd3ce5f1469b2a36158dba761bc47b973ea3382b3186ca15b1f5af28` |

After the two keyword models are unpacked, the script renames encoder, decoder, joiner to `encoder.onnx`, `decoder.onnx`, `joiner.onnx` and places them into the App, and writes the words to recognize according to `keywords.txt`. To switch to another model or other keywords, edit the few lines of configuration at the beginning of the script.

The Chinese keyword model has a full version and a mobile version; here the mobile version is used: one fifth smaller in size, and on 111 actual recordings it recognized “完毕” the same number of times as the full version (93 recordings), even more than the full version. It recognizes the pinyin letters `w án b ì`, so the two characters “完毕” written after `@` in `keywords.txt` are only annotation.
