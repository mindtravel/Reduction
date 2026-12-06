"""PB01-PB08 against a local-directory fake of the update host."""
import hashlib
import json
import os
from pathlib import Path
import re
from tempfile import TemporaryDirectory
import unittest
from urllib.parse import urlsplit

import publish_files
from publish_files import CONTRACT, MANIFEST, CommandResult, GetResult, HeadResult, PublishRefused, Target
import channels
from unittest.mock import patch


def digest(data):
    return hashlib.sha256(data).hexdigest()


class LocalHost:
    """A channel directory plus an in-memory public reader behind the fixed pattern."""

    def __init__(self, directory, manifest_url, *, probe_status=None, manifest_directory=None):
        self.directory = Path(directory)
        self.directory.mkdir(parents=True, exist_ok=True)
        # The update host serves the channel manifest from another directory than the files.
        self.manifest_directory = Path(manifest_directory or directory)
        self.manifest_directory.mkdir(parents=True, exist_ok=True)
        self.manifest_url = manifest_url
        self.prefix = urlsplit(manifest_url).path.removesuffix(MANIFEST)
        self.probe_status = probe_status
        self.puts = []
        self.heads = []
        self.commands = []
        self.corrupt = set()
        self.wrong_lengths = {}
        self.fail_command = None
        self.fail_get_call = None
        self.get_calls = 0

    def _name(self, url):
        path = urlsplit(url).path
        if not path.startswith(self.prefix):
            return None
        name = path[len(self.prefix):]
        if "/" in name or not publish_files._allowed(name):
            return None
        return name

    def run(self, command):
        self.commands.append(command)
        if self.fail_command is not None and self.fail_command(command):
            return CommandResult(1, b"", b"injected failure")
        import subprocess
        result = subprocess.run(["bash", "-c", command], cwd="/",
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        return CommandResult(result.returncode, result.stdout, result.stderr)

    def put(self, local, remote):
        local, remote = Path(local), Path(remote)
        self.puts.append((local.name, str(remote)))
        expected = self.manifest_directory if remote.name.startswith(".manifest.json.") else self.directory
        if remote.parent != expected:
            raise AssertionError(f"upload escaped its directory: {remote}")
        data = local.read_bytes()
        if local.name in self.corrupt:
            data = b"corrupted " + data
        remote.write_bytes(data)

    def get(self, url):
        name = self._name(url)
        if name is None:
            return GetResult(404)
        if name == MANIFEST:
            self.get_calls += 1
            if self.fail_get_call == self.get_calls:
                return GetResult(503)
        path = (self.manifest_directory if name == MANIFEST else self.directory) / name
        if not path.is_file():
            return GetResult(404)
        return GetResult(200, path.read_bytes())

    def head(self, url):
        name = self._name(url)
        self.heads.append(name)
        if name is None:
            return HeadResult(404)
        path = (self.manifest_directory if name == MANIFEST else self.directory) / name
        if not path.is_file():
            if self.probe_status is not None and name != CONTRACT:
                return HeadResult(self.probe_status)
            return HeadResult(404)
        length = path.stat().st_size + self.wrong_lengths.get(name, 0)
        return HeadResult(200, length)


def make_release(root, host, *, channel="beta", version="1.0.164", code=164, previous=None):
    folder = root / "state" / channel / version
    folder.mkdir(parents=True)
    apk = f"Reduction-v{version}.apk"
    patch = f"patch-{code - 1}-{code}.bin"
    archive = f"Reduction-Windows-x64-v{version}.zip"
    metadata = f"release-{version}.json"
    files = {
        apk: f"android {version}".encode(),
        patch: f"patch {version}".encode(),
        archive: f"windows {version}".encode(),
        metadata: json.dumps({"versionName": version, "versionCode": code}, sort_keys=True).encode(),
        CONTRACT: b'{"protocol": "reduction-public-downloads-v1"}',
    }
    manifest = dict(versionName=version, versionCode=code, apk=apk, sha256=digest(files[apk]),
                    patch=dict(fromVersionCode=code - 1, apk=patch, sha256=digest(files[patch])))
    raw = json.dumps(manifest, sort_keys=True).encode()
    for name, data in files.items():
        (folder / name).write_bytes(data)
    (folder / MANIFEST).write_bytes(raw)
    prefix = urlsplit(host.manifest_url).path.removesuffix(MANIFEST)
    kinds = {apk: "android", patch: "patch", archive: "windows", metadata: "windows-metadata",
             CONTRACT: "download-contract"}
    entries = [dict(kind="manifest", name=MANIFEST, sha256=digest(raw), size=len(raw), path=prefix + MANIFEST)]
    for name, data in files.items():
        entries.append(dict(kind=kinds[name], name=name, sha256=digest(data), size=len(data),
                            path=prefix + name))
    seal = dict(candidate="f" * 64, manifest=digest(raw), channel=channel, version=version, code=code,
                url=host.manifest_url, android=manifest["sha256"], source="7" * 64,
                baseline=digest(previous) if previous is not None else None,
                publication=dict(schema=1, channel=channel, version=version, url=host.manifest_url,
                                 artifacts=entries))
    (folder / "seal.json").write_bytes(json.dumps(seal).encode())
    return folder, raw


def seed_contract(host, folder):
    data = (folder / CONTRACT).read_bytes()
    destination = host.directory / CONTRACT
    if destination.is_file() and destination.read_bytes() == data:
        return
    destination.unlink(missing_ok=True)
    destination.write_bytes(data)


def seed_previous(host, data):
    (host.directory / MANIFEST).write_bytes(data)


class PublishFilesTest(unittest.TestCase):
    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.channel = "beta"
        self.directory = self.root / "published/Reduction/beta"
        self.directory.mkdir(parents=True)
        self.private = self.root / "legacy.staging/beta"
        url = "https://example.test/Reduction/beta/manifest.json"
        self.host = LocalHost(self.directory, url)
        self.target = Target(self.channel, url, str(self.directory), str(self.private))

    def release(self, **kwargs):
        folder, raw = make_release(self.root, self.host, channel=self.channel, **kwargs)
        seed_contract(self.host, folder)
        return folder, raw

    def names(self):
        return sorted(path.name for path in self.directory.iterdir() if path.is_file())

    def test_files_publisher_is_selected_only_for_new_seals_and_the_cutover_setting(self):
        with patch.dict(os.environ, {"REDUCTION_UPDATE_PUBLISH": "files"}):
            self.assertTrue(channels.publishes_with_files({"publication": {}}))
            self.assertFalse(channels.publishes_with_files({"publication": {}, "routeUpdate": {}}))
            self.assertFalse(channels.publishes_with_files({}))
        with patch.dict(os.environ, {"REDUCTION_UPDATE_PUBLISH": ""}):
            self.assertFalse(channels.publishes_with_files({"publication": {}}))

    def test_PB01_refuses_when_the_host_is_not_serving_the_channel(self):
        self.host.directory.joinpath(CONTRACT).unlink(missing_ok=True)
        folder, raw = make_release(self.root, self.host, channel=self.channel)
        with self.assertRaisesRegex(PublishRefused, r"PB01: .*docs/dev/release-publish\.md"):
            publish_files.publish(self.target, folder, self.host)
        self.assertEqual(self.host.puts, [])
        self.assertFalse((self.directory / MANIFEST).exists())

    def test_PB01_refuses_when_a_missing_name_is_not_a_plain_404(self):
        folder, raw = self.release()
        self.host.probe_status = 403
        with self.assertRaisesRegex(PublishRefused, r"PB01: .*fixed read-only pattern"):
            publish_files.publish(self.target, folder, self.host)
        self.assertEqual(self.host.puts, [])
        self.assertFalse((self.directory / MANIFEST).exists())

    def test_PB01_refuses_to_overwrite_a_same_named_file_with_other_bytes(self):
        folder, raw = self.release()
        (self.directory / "Reduction-v1.0.164.apk").write_bytes(b"someone else")
        with self.assertRaisesRegex(PublishRefused, r"PB01: .*different bytes"):
            publish_files.publish(self.target, folder, self.host)
        self.assertEqual(self.host.puts, [])
        self.assertFalse((self.directory / MANIFEST).exists())

    def test_PB01_refuses_when_the_live_baseline_moved(self):
        folder, raw = self.release(previous=b'{"expected": "base"}')
        seed_previous(self.host, b'{"someone": "else"}')
        with self.assertRaisesRegex(PublishRefused, r"PB01: .*baseline moved"):
            publish_files.publish(self.target, folder, self.host)
        self.assertEqual(self.host.puts, [])

    def test_PB02_uploads_every_file_and_makes_it_read_only(self):
        folder, raw = self.release()
        verified = publish_files.publish(self.target, folder, self.host)
        self.assertEqual(verified["manifest"], digest(raw))
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)
        for entry in json.loads((folder / "seal.json").read_bytes())["publication"]["artifacts"]:
            if entry["kind"] == "manifest":
                continue
            path = self.directory / entry["name"]
            self.assertTrue(path.is_file(), entry["name"])
            self.assertEqual(digest(path.read_bytes()), entry["sha256"])
            self.assertEqual(path.stat().st_mode & 0o222, 0, entry["name"])

    def test_PB03_a_second_run_uploads_nothing(self):
        folder, raw = self.release()
        publish_files.publish(self.target, folder, self.host)
        before = len(self.host.puts)
        publish_files.publish(self.target, folder, self.host)
        self.assertEqual(len(self.host.puts), before)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)

    def test_PB03_resumes_between_upload_and_rename(self):
        folder, raw = self.release()
        apk = "Reduction-v1.0.164.apk"
        self.host.fail_command = lambda command: "chmod 444" in command
        with self.assertRaises(PublishRefused):
            publish_files.publish(self.target, folder, self.host)
        self.assertTrue((self.directory / ("." + apk + ".upload")).is_file())
        self.assertFalse((self.directory / apk).exists())
        self.assertFalse((self.directory / MANIFEST).exists())
        self.host.fail_command = None
        publish_files.publish(self.target, folder, self.host)
        self.assertEqual([name for name, _ in self.host.puts].count(apk), 1)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)

    def test_PB04_switches_the_manifest_after_files_are_ready(self):
        previous = b'{"previous": true}'
        seed_previous(self.host, previous)
        folder, raw = self.release(previous=previous)
        publish_files.publish(self.target, folder, self.host)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)
        self.assertEqual((self.private / "manifest.previous.json").read_bytes(), previous)
        self.assertEqual(list(self.directory.glob(".*.upload")), [])
        self.assertEqual(list(self.directory.glob(".manifest.json.*.tmp")), [])

    def test_PB05_digest_mismatch_removes_the_temporary_file_and_keeps_the_manifest(self):
        previous = b'{"previous": true}'
        seed_previous(self.host, previous)
        folder, raw = self.release(previous=previous)
        self.host.corrupt = {"Reduction-v1.0.164.apk"}
        with self.assertRaisesRegex(PublishRefused, r"PB05: .*SHA-256"):
            publish_files.publish(self.target, folder, self.host)
        self.assertFalse((self.directory / "Reduction-v1.0.164.apk").exists())
        self.assertFalse((self.directory / ".Reduction-v1.0.164.apk.upload").exists())
        self.assertEqual((self.directory / MANIFEST).read_bytes(), previous)

    def test_PB06_readback_heads_the_manifest_and_every_file(self):
        folder, raw = self.release()
        publish_files.publish(self.target, folder, self.host)
        entries = json.loads((folder / "seal.json").read_bytes())["publication"]["artifacts"]
        expected = {entry["name"] for entry in entries}
        self.assertEqual(expected, {name for name in self.host.heads if name is not None
                                    and name != publish_files.ABSENT})

    def test_PB06_wrong_head_length_after_the_switch_reports_rollback(self):
        previous = b'{"previous": true}'
        seed_previous(self.host, previous)
        folder, raw = self.release(previous=previous)
        self.host.wrong_lengths = {"Reduction-v1.0.164.apk": 1}
        with self.assertRaisesRegex(PublishRefused, r"PB06: .*rollback is available"):
            publish_files.publish(self.target, folder, self.host)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)

    def test_PB07_readback_retry_keeps_the_switched_manifest(self):
        previous = b'{"previous": true}'
        seed_previous(self.host, previous)
        folder, raw = self.release(previous=previous)
        self.host.fail_get_call = 2
        with self.assertRaisesRegex(PublishRefused, r"PB06: .*rollback is available"):
            publish_files.publish(self.target, folder, self.host)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)
        before = len(self.host.puts)
        self.host.fail_get_call = None
        publish_files.publish(self.target, folder, self.host)
        self.assertEqual(len(self.host.puts), before)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), raw)

    def test_PB08_rollback_restores_the_previous_manifest(self):
        first, first_raw = self.release(version="1.0.164", code=164)
        publish_files.publish(self.target, first, self.host)
        second, second_raw = self.release(version="1.0.165", code=165, previous=first_raw)
        publish_files.publish(self.target, second, self.host)
        self.assertEqual((self.directory / MANIFEST).read_bytes(), second_raw)
        restored = publish_files.rollback(self.target, self.host)
        self.assertEqual(restored["manifest"], digest(first_raw))
        self.assertEqual((self.directory / MANIFEST).read_bytes(), first_raw)
        with self.assertRaisesRegex(PublishRefused, r"PB08: .*No previous manifest"):
            publish_files.rollback(self.target, self.host)



class ServedNamesTest(unittest.TestCase):
    """The publisher accepts exactly the names the host's one rule serves."""

    def test_names_the_host_serves_are_accepted_and_others_are_not(self):
        for name in ("Reduction-v1.0.164.apk", "patch-221-222.bin", "Reduction-Windows-x64-v1.0.164.zip",
                     "release-1.0.164.json", "downloads-contract.json", "manifest.json", publish_files.ABSENT):
            self.assertTrue(publish_files._allowed(name), name)
        for name in ("Reduction-v1.0.apk", "Reduction-v1.0.164-rc1.apk", "Reduction-v0.0.0-abcd.apk",
                     "patch-a-b.bin", "release-latest.json", "notes.txt", ".manifest.json.tmp", "a/manifest.json"):
            self.assertFalse(publish_files._allowed(name), name)

    def test_the_wide_route_reuses_the_publisher_artefacts_and_only_leaves_out_the_manifest(self):
        import public_migration
        prefix, suffix = "^/Reduction/(beta/)?(", ")$"
        self.assertTrue(public_migration.WIDE_PATTERN.startswith(prefix))
        self.assertTrue(public_migration.WIDE_PATTERN.endswith(suffix))
        served = set(publish_files.SERVED.pattern.split("|"))
        wide = set(public_migration.WIDE_PATTERN[len(prefix):-len(suffix)].split("|"))
        self.assertEqual(served - wide, {publish_files.MANIFEST_PATTERN})
        self.assertEqual(wide, served - {publish_files.MANIFEST_PATTERN})
        for name in ("Reduction-v1.0.164.apk", "patch-221-222.bin", "Reduction-Windows-x64-v1.0.164.zip",
                     "release-1.0.164.json", "downloads-contract.json"):
            self.assertTrue(publish_files.SERVED.fullmatch(name), name)
            for channel in ("", "beta/"):
                self.assertIsNotNone(re.fullmatch(public_migration.WIDE_PATTERN, "/Reduction/" + channel + name), name)
        self.assertTrue(publish_files.SERVED.fullmatch("manifest.json"))
        for channel in ("", "beta/"):
            self.assertIsNone(re.fullmatch(public_migration.WIDE_PATTERN, "/Reduction/" + channel + "manifest.json"))


class SeparateManifestDirectoryTest(unittest.TestCase):
    """The update host serves manifest.json from one directory and the files from another."""

    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.files = self.root / "legacy.published/Reduction/beta"
        self.pointer = self.root / "legacy/beta"
        self.private = self.root / "legacy.staging/beta"
        url = "https://example.test/Reduction/beta/manifest.json"
        self.host = LocalHost(self.files, url, manifest_directory=self.pointer)
        self.target = Target("beta", url, str(self.files), str(self.private), str(self.pointer))

    def test_pb04_the_manifest_is_switched_where_the_host_serves_it_and_files_go_beside_the_others(self):
        (self.pointer / MANIFEST).write_bytes(b'{"old":true}\n')
        folder, raw = make_release(self.root, self.host, previous=(self.pointer / MANIFEST).read_bytes())
        seed_contract(self.host, folder)
        verified = publish_files.publish(self.target, folder, self.host)
        self.assertEqual((self.pointer / MANIFEST).read_bytes(), raw)
        self.assertFalse((self.files / MANIFEST).exists(), "no manifest may appear where nobody reads it")
        self.assertTrue((self.files / "Reduction-v1.0.164.apk").is_file())
        self.assertFalse((self.pointer / "Reduction-v1.0.164.apk").exists())
        self.assertEqual(verified["manifest"], publish_files.fingerprint(raw))
        self.assertEqual([p.name for p in self.pointer.iterdir() if p.name.startswith(".manifest")], [])

    def test_pb08_rollback_restores_the_manifest_where_the_host_serves_it(self):
        old = b'{"old":true}\n'
        (self.pointer / MANIFEST).write_bytes(old)
        folder, raw = make_release(self.root, self.host, previous=old)
        seed_contract(self.host, folder)
        publish_files.publish(self.target, folder, self.host)
        publish_files.rollback(self.target, self.host)
        self.assertEqual((self.pointer / MANIFEST).read_bytes(), old)
        self.assertFalse((self.files / MANIFEST).exists())

if __name__ == "__main__":
    unittest.main()
