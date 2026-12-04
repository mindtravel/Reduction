"""Isolated negative controls for the actual native suite manifest checks."""
import copy
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

import native_windows as native



def test_class(name, methods):
    """Minimal class-file structure for the discovery gate, never loaded as an application test."""
    import struct
    u2, u4 = lambda n: struct.pack(">H", n), lambda n: struct.pack(">I", n)
    pool = []
    def append(data):
        pool.append(data)
        return len(pool)
    def utf(text):
        b = text.encode()
        return append(b"\x01" + u2(len(b)) + b)
    def cls(text):
        return append(b"\x07" + u2(utf(text)))
    self_id, parent_id = cls(name.replace(".", "/")), cls("java/lang/Object")
    descriptor, attributes, tag = utf("()V"), utf("RuntimeVisibleAnnotations"), utf("Lorg/junit/Test;")
    annotation = u2(1) + u2(tag) + u2(0)
    rows = [u2(1) + u2(utf(method)) + u2(descriptor) + u2(1) + u2(attributes) + u4(len(annotation)) + annotation
            for method in methods]
    return (b"\xca\xfe\xba\xbe" + u2(0) + u2(61) + u2(len(pool) + 1) + b"".join(pool)
            + u2(0x0021) + u2(self_id) + u2(parent_id) + u2(0) + u2(0) + u2(len(rows)) + b"".join(rows) + u2(0))

class NativeClasspathTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.stage = self.root / "stage"
        self.installed = self.root / "installed"
        self.installed.mkdir()
        self.suite = native.read(native.HERE / "native-suite.json")
        self.sources = {"platform/windows/build.gradle.kts": "a" * 64}
        raw = ("a" * 64 + "  platform/windows/build.gradle.kts").encode()
        self.graph = {"distribution": [], "classpath": []}
        prod = self.add("windows.jar", ":platform:windows", "runtime",
                        {native.MANIFEST: raw, "reduction-source-version.txt": native.digest(raw)})
        (self.installed / prod.name).write_bytes(prod.read_bytes())
        self.graph["distribution"].append(self.graph["classpath"][0])
        classes = {}
        for row in self.suite:
            classes.setdefault(row["owner"], {})[row["name"].replace(".", "/") + ".class"] = test_class(row["name"], row["methods"])
        classes[":dev:checks:integration:desktop-windows"][native.RUNNER.replace(".", "/") + ".class"] = test_class(native.RUNNER, [])
        for owner, entries in classes.items():
            self.add(owner.split(":")[-1] + "-tests.jar", owner, "tests", entries)
        self.add("junit.jar", "junit", "runtime", {"org/junit/runner/JUnitCore.class": b"fixture"})
        self.add("hamcrest.jar", "hamcrest", "runtime", {"org/hamcrest/Matcher.class": b"fixture"})
        self.add("cards-fixtures.jar", ":plugin:standard:cards", "test-fixtures", {"fixture/Cards.class": b"fixture"})

    def add(self, name, owner, role, entries):
        p = self.root / name
        with zipfile.ZipFile(p, "w") as jar:
            for key, value in entries.items():
                jar.writestr(key, value)
        self.graph["classpath"].append({"component": owner, "role": role, "file": str(p)})
        return p

    def check(self, graph=None):
        rows, version = native.stage_artifacts(graph or self.graph, self.installed, self.stage, self.sources)
        native.validate_classes(self.stage, rows, self.suite)
        return rows, version

    def test_gradle_order_and_relative_paths(self):
        rows, _ = self.check()
        self.assertEqual([r["component"] for r in self.graph["classpath"]], [r["component"] for r in rows])
        self.assertTrue(all(r["path"].startswith("classpath/") for r in rows))

    def test_runtime_dependencies_are_required(self):
        for component in ["hamcrest", ":plugin:standard:cards"]:
            graph = copy.deepcopy(self.graph)
            graph["classpath"] = [r for r in graph["classpath"] if r["component"] != component]
            with self.assertRaisesRegex(ValueError, "Matcher|fixture"):
                self.check(graph)

    def test_install_dist_must_match_resolution(self):
        (self.installed / "windows.jar").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "installDist differs"):
            self.check()

    def test_duplicate_and_foreign_test_classes_fail(self):
        graph = copy.deepcopy(self.graph)
        next(r for r in graph["classpath"] if r["role"] == "tests")["component"] = ":foreign"
        with self.assertRaisesRegex(ValueError, "Wrong test owner"):
            self.check(graph)
        self.add("shadow.jar", ":other", "runtime", {self.suite[0]["name"].replace(".", "/") + ".class": b"fixture"})
        with self.assertRaisesRegex(ValueError, "exactly one"):
            self.check()

    def test_package_must_match_tested_jars_and_source(self):
        rows, version = self.check()
        manifest = {"classpath": rows, "sourceVersion": version}
        release = self.root / "package"
        lib = release / "lib"
        lib.mkdir(parents=True)
        jar = lib / "windows.jar"
        jar.write_bytes((self.installed / jar.name).read_bytes())
        info = {"sourceVersion": version, "releaseId": "test", "files": {"lib/windows.jar": native.sha(jar)}}
        header = release / "release-manifest.json"
        header.write_text(json.dumps(info))
        self.assertEqual("test", native.verify_release(release, manifest)["releaseId"])
        jar.write_bytes(b"other")
        with self.assertRaisesRegex(ValueError, "tested distribution"):
            native.verify_release(release, manifest)
        info["sourceVersion"] = "other"
        header.write_text(json.dumps(info))
        with self.assertRaisesRegex(ValueError, "source version"):
            native.verify_release(release, manifest)

    def test_reduced_case_count_fails(self):
        rows, _ = self.check()
        self.suite[0]["tests"] -= 1
        with self.assertRaisesRegex(ValueError, "45-case"):
            native.validate_classes(self.stage, rows, self.suite)

    def test_changed_jar_is_rejected_before_java(self):
        rows, version = self.check()
        source_bytes = native.canonical(self.sources)
        (self.stage / "sources.json").write_bytes(source_bytes)
        (self.stage / "status.txt").write_bytes(b"fixture")
        manifest = {"schema": 2, "sourceVersion": version, "sourceInputsSha256": native.digest(source_bytes),
                    "baseline": self.suite, "classpath": rows, "suite": native.discover(self.stage, rows, native.child),
                    "picture": {"path": "status.txt", "sha256": native.digest(b"fixture"),
                                "imagePath": "status.txt", "imageSha256": native.digest(b"fixture")}, "assets": {}}
        raw = native.canonical(manifest)
        (self.stage / "manifest.json").write_bytes(raw)
        sealed = self.root / native.digest(raw)
        self.stage.rename(sealed)
        native.verify(sealed / "manifest.json")
        (sealed / rows[0]["path"]).write_bytes(b"modified after preparation")
        with self.assertRaisesRegex(ValueError, "Classpath hash mismatch"):
            native.verify(sealed / "manifest.json")

    def test_packed_release_is_read_from_its_actual_zip(self):
        rows, version = self.check()
        payload = self.installed / "windows.jar"
        key = "lib/" + payload.name
        info = {"sourceVersion": version, "releaseId": "zip-test", "files": {key: native.sha(payload)}}
        archive = self.root / "package.zip"
        with zipfile.ZipFile(archive, "w") as packed:
            packed.writestr("bundle/release-manifest.json", json.dumps(info))
            packed.write(payload, "bundle/" + key)
        result = native.verify_release(archive, {"sourceVersion": version, "classpath": rows})
        self.assertEqual(native.sha(archive), result["zipSha256"])
        with zipfile.ZipFile(archive, "a") as packed:
            packed.writestr("bundle/lib/stale.jar", b"other-release")
        with self.assertRaisesRegex(ValueError, "tested distribution"):
            native.verify_release(archive, {"sourceVersion": version, "classpath": rows})

    def test_git_free_checkpoint_rechecks_tar_inventory_and_extracted_source(self):
        import io
        import tarfile
        from native_input import archive_identity
        checkpoint = self.root / "checkpoint"
        source = self.root / "source"
        checkpoint.mkdir()
        source.mkdir()
        blob = b"immutable source"
        (source / "Source.kt").write_bytes(blob)
        tar = checkpoint / "source.tar"
        with tarfile.open(tar, "w") as pack:
            entry = tarfile.TarInfo("Source.kt")
            entry.mode, entry.size = 0o644, len(blob)
            pack.addfile(entry, io.BytesIO(blob))
        records = {"Source.kt": [native.digest(blob), 0o644]}
        candidate = native.digest(json.dumps(records, sort_keys=True, separators=(",", ":")).encode())
        stage = {"candidate": candidate, "sourceTarSha256": native.sha(tar), "branch": "fixture"}
        (checkpoint / "stage.json").write_text(json.dumps(stage))
        (checkpoint / "inputs.json").write_text(json.dumps(records))
        git, origin = archive_identity(checkpoint, source, {"Source.kt": native.digest(blob)}, native.sha)
        self.assertIsNone(git)
        self.assertEqual(candidate, origin["candidate"])
        (source / "Source.kt").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Extracted source differs"):
            archive_identity(checkpoint, source, {}, native.sha)
        (source / "Source.kt").write_bytes(blob)
        stage["candidate"] = "0" * 64
        (checkpoint / "stage.json").write_text(json.dumps(stage))
        with self.assertRaisesRegex(ValueError, "candidate does not match"):
            archive_identity(checkpoint, source, {}, native.sha)

    def test_a_new_compiled_case_outside_the_historical_list_is_discovered(self):
        self.add("new-tests.jar", ":app:superagent", "tests",
                 {"fixture/NewCase.class": test_class("fixture.NewCase", ["isLive"])})
        rows, _ = self.check()
        suite = native.discover(self.stage, rows, native.child)
        new = next(row for row in suite if row["name"] == "fixture.NewCase")
        self.assertEqual((new["owner"], new["methods"], new["lane"]), (":app:superagent", ["isLive"], "offline"))


if __name__ == "__main__":
    unittest.main()
