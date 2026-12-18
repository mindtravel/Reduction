"""Exercise the real model script against isolated, checksum-pinned local fixtures."""
import hashlib
import io
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import internal_build as builder


class FetchModelsTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.repo = self.root / "repo"
        self.script = self.repo / "dev/build/models/fetch-models.sh"
        self.script.parent.mkdir(parents=True)
        self.cache = self.root / "cache"
        self.cache.mkdir()
        recipe = (Path(__file__).resolve().parents[2] / "dev/build/models/fetch-models.sh").read_text()
        for key, group in (("ENGLISH", "english"), ("CHINESE", "chinese")):
            directory = re.search(rf"^{key}_DIR=(.*)$", recipe, re.M).group(1)
            archive = self.cache / f"kws-{group}.tar.bz2"
            decoder = "decoder.onnx" if group == "chinese" else "decoder.int8.onnx"
            with tarfile.open(archive, "w:bz2") as bundle:
                for name in ("encoder.onnx", "encoder.int8.onnx", decoder, "joiner.int8.onnx", "tokens.txt"):
                    data = f"{group}:{name}".encode()
                    header = tarfile.TarInfo(f"{directory}/{name}")
                    header.size = len(data)
                    bundle.addfile(header, io.BytesIO(data))
            recipe = re.sub(rf"^{key}_SHA=.*$", f"{key}_SHA={self.sha(archive)}", recipe, flags=re.M)
        for key, name in (("LIBRARY", "sherpa-onnx-2.0.1.aar"), ("VAD", "silero_vad.onnx")):
            asset = self.cache / name
            asset.write_bytes(key.encode())
            recipe = re.sub(rf"^{key}_SHA=.*$", f"{key}_SHA={self.sha(asset)}", recipe, flags=re.M)
        self.script.write_text(recipe)
        fake_bin = self.root / "bin"
        fake_bin.mkdir()
        curl = fake_bin / "curl"
        curl.write_text('''#!/bin/sh
printf '%s\\n' "$*" >> "$MODEL_TEST_CURL_LOG"
while [ "$#" -gt 0 ]; do
  if [ "$1" = "-o" ]; then shift; output=$1; fi
  shift
done
[ -n "${MODEL_TEST_DOWNLOADS:-}" ] || exit 91
name=${output##*/}
cp "$MODEL_TEST_DOWNLOADS/${name%.part}" "$output"
''')
        curl.chmod(0o755)
        self.network_log = self.root / "curl.log"
        self.env = {**os.environ, "PATH": f"{fake_bin}{os.pathsep}{os.environ['PATH']}",
                    "REDUCTION_MODEL_CACHE": str(self.cache), "MODEL_TEST_CURL_LOG": str(self.network_log),
                    "MODEL_TEST_DOWNLOADS": ""}

    @staticmethod
    def sha(path):
        return hashlib.sha256(path.read_bytes()).hexdigest()

    def state(self):
        return {str(path.relative_to(self.root)): (path.stat().st_mtime_ns,
                self.sha(path) if path.is_file() else None) for path in self.root.rglob("*")}

    def run_script(self, *arguments):
        return subprocess.run(["bash", str(self.script), *arguments], cwd=self.repo,
                              env=self.env, capture_output=True, text=True, timeout=20)

    def test_check_preserves_custom_models_keywords_and_unpack_directory(self):
        custom = self.repo / "platform/android/resources/assets/kws"
        custom.mkdir(parents=True)
        (custom / "keywords.txt").write_text("my custom end phrase\n")
        (custom / "encoder.onnx").write_bytes(b"my custom model")
        unpacked = self.cache / "unpacked"
        unpacked.mkdir()
        (unpacked / "keep.txt").write_text("existing unpacked data")
        before = self.state()
        result = self.run_script("--check")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(before, self.state())
        self.assertIn("cache verified", result.stdout)
        self.assertFalse(self.network_log.exists())

    def test_check_does_not_create_missing_cache(self):
        self.env["REDUCTION_MODEL_CACHE"] = str(self.root / "absent-cache")
        before = self.state()
        result = self.run_script("--check")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(before, self.state())
        self.assertFalse(self.network_log.exists())

    def test_check_reports_corrupt_cache_without_repairing_or_deploying(self):
        (self.cache / "kws-chinese.tar.bz2").write_bytes(b"corrupt")
        before = self.state()
        result = self.run_script("--check")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("kws-chinese.tar.bz2", result.stdout)
        self.assertEqual(before, self.state())
        self.assertFalse(self.network_log.exists())

    def assert_deployed(self):
        android = self.repo / "platform/android"
        files = [path for path in android.rglob("*") if path.is_file()]
        self.assertEqual(12, len(files))
        self.assertEqual(b"LIBRARY", (android / "libs/sherpa-onnx-arm64.aar").read_bytes())
        self.assertEqual(b"VAD", (android / "resources/assets/vad/silero_vad.onnx").read_bytes())
        assets = android / "resources/assets"
        self.assertEqual(b"english:encoder.int8.onnx", (assets / "kws-en/encoder.onnx").read_bytes())
        self.assertEqual(b"chinese:decoder.onnx", (assets / "kws/decoder.onnx").read_bytes())
        self.assertEqual("w án b ì @完毕\n", (assets / "kws/keywords.txt").read_text())

    def test_offline_deploys_verified_cache_without_downloads(self):
        result = self.run_script("--offline")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assert_deployed()
        self.assertFalse(self.network_log.exists())

    def test_offline_rejects_missing_or_corrupt_cache_without_downloads(self):
        asset = self.cache / "kws-chinese.tar.bz2"
        for data in (None, b"corrupt"):
            with self.subTest(data=data):
                if data is None:
                    asset.unlink()
                else:
                    asset.write_bytes(data)
                result = self.run_script("--offline")
                self.assertNotEqual(0, result.returncode)
                self.assertFalse(self.network_log.exists())

    def test_default_downloads_missing_dependency_and_deploys(self):
        downloads = self.root / "downloads"
        downloads.mkdir()
        shutil.move(self.cache / "sherpa-onnx-2.0.1.aar", downloads / "sherpa-onnx-2.0.1.aar")
        self.env["MODEL_TEST_DOWNLOADS"] = str(downloads)
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assert_deployed()
        self.assertEqual(1, len(self.network_log.read_text().splitlines()))

    def test_materialize_keeps_older_recipes_offline(self):
        # Earlier frozen recipes treated the unrecognized --offline switch as a
        # default installation. Emulate that interface around the real recipe.
        self.script.rename(self.script.with_name("recipe.sh"))
        self.script.write_text('''#!/bin/bash
if [ "${1:-}" = "--offline" ]; then shift; fi
exec bash "$(dirname "$0")/recipe.sh" "$@"
''')
        curl = self.root / "bin/curl"
        curl.write_text("#!/bin/sh\nprintf called > " + shlex.quote(str(self.network_log)) + "\nexit 91\n")
        development = self.root / "development"
        development.mkdir()
        with patch.dict(os.environ, self.env), patch.object(Path, "home", return_value=self.root):
            hashes = builder.materialize_inputs(self.repo, development)
            self.assertEqual(12, len(hashes))
            self.assert_deployed()
            (self.cache / "kws-chinese.tar.bz2").write_bytes(b"corrupt")
            with self.assertRaisesRegex(ValueError, "passed fetch-models"):
                builder.materialize_inputs(self.repo, development)
        self.assertFalse(self.network_log.exists())


if __name__ == "__main__":
    unittest.main()
