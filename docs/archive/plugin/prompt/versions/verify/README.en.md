# Desktop source viewing and export checks

[中文](README.md) · English

Run this command from the repository root with Chromium, Node/npm, JDK 17 and Python 3 installed. Set `CHROME_PATH` to select a browser. The first run prepares the locked UI test dependencies and the bundled CARD rendering dependency. The script runs `:desktop:installDist` if the distribution is missing. Set `FORCE_BUILD=1` to rebuild it.

```bash
bash docs/plugin/prompt/versions/verify/run_verify.sh
```

The script creates an isolated library, a read-only mount and a temporary port. It prints a new output directory with JSON results and the server log in `records/`, plus screenshots and exported files in `samples/`. Set `REDUCTION_VERIFY_EVIDENCE_PARENT` to choose an existing parent directory or `PORT` to choose an available port.

- `ui_check.mjs` opens an original file in the desktop UI and checks read-only source, block copy, locate and privacy filtering. The fixture captures the copy and locate requests to verify their content and path.
- `export_check.py` saves a card containing a private note, source code and an original attachment in a separate temporary library. It uses the desktop `CardFiles` entry point. PNG and PDF use the visual renderer, and ZIP uses the CARD archive writer. It checks image dimensions, page count, public source text, original bytes and digest.
- Running `python3 docs/plugin/prompt/versions/verify/export_check.py` on its own keeps new samples in a temporary directory. Use `--output-dir` to choose another destination.

The repository's `samples/` and `records/` hold historical evidence. [Verification scope of the earlier run](../source-copy-evidence.en.md)
