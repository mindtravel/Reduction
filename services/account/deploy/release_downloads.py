"""Install the fixed public download route while preserving the rest of the Caddy site."""
import argparse
import copy
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, build_opener

FRAGMENT = Path(__file__).with_name("Caddyfile.downloads")
BEGIN = "    # BEGIN Reduction published downloads\n"
END = "    # END Reduction published downloads\n"
MATCHER = "reductionPublishedDownloads"
MATCHERS = {MATCHER, "reductionPrivateDownloads"}


def require(value, message):
    if not value:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unlink_if_present(path):
    try:
        path.unlink()
    except FileNotFoundError:
        pass


def initialize_public_root(public_root, legacy_root, config):
    public, legacy = Path(public_root), Path(legacy_root)
    private = Path(str(legacy) + ".staging")
    require(legacy.is_dir() and str(legacy.resolve()) == str(legacy), "Expected a regular legacy directory")
    require(public.is_absolute() and str(public.resolve()) == str(public) and
            public != legacy and legacy not in public.parents and public not in legacy.parents and
            public != private and private not in public.parents and public not in private.parents,
            "Public projection must be separate from the legacy directory")
    for ancestor in public.parents:
        require(ancestor.stat().st_mode & 0o001, "Public projection parent must allow reader traversal: " + str(ancestor))
    marker = public / ".release-downloads-root.json"
    identity = {"schema": 1, "legacyRoot": str(legacy), "publicRoot": str(public), "config": str(Path(config).resolve())}
    if public.exists():
        require(public.is_dir() and not public.is_symlink(), "Expected a regular public projection")
        if any(public.iterdir()):
            require(marker.is_file() and not marker.is_symlink() and json.loads(marker.read_text()) == identity,
                    "Refusing an unowned or mixed public directory")
    else:
        public.mkdir(mode=0o755)
    require(public.stat().st_dev == legacy.stat().st_dev, "Public and legacy directories must share a filesystem")
    public.chmod(0o755)
    if not marker.exists():
        marker.write_text(json.dumps(identity, sort_keys=True) + "\n")
        marker.chmod(0o600)
    descriptor = {"protocol": "reduction-public-downloads-v1", "methods": ["GET", "HEAD"],
                  "range": True, "rootSha256": digest(str(public).encode())}
    body = (json.dumps(descriptor, sort_keys=True) + "\n").encode()
    for relative in ("Reduction", "Reduction/beta"):
        directory = public / relative
        require(not directory.is_symlink(), "Public channel cannot be a symbolic link")
        directory.mkdir(mode=0o755, exist_ok=True)
        directory.chmod(0o755)
        destination = directory / "downloads-contract.json"
        if destination.exists() or destination.is_symlink():
            require(destination.is_file() and not destination.is_symlink() and destination.read_bytes() == body,
                    "Public download contract changed")
        else:
            destination.write_bytes(body)
            destination.chmod(0o644)


def proposed_config(original, site, public_root):
    require(re.fullmatch(r"(?:https?://)?[A-Za-z0-9][A-Za-z0-9.-]*(?::[0-9]+)?", site), "Invalid Caddy site")
    root = PurePosixPath(public_root)
    require(root.is_absolute() and str(root) == public_root and str(root) != "/" and
            ".." not in root.parts and not any(char in public_root for char in "\r\n\0"), "Expected a dedicated absolute public root")
    text = original.decode("utf-8")
    anchor = site + " {\n"
    require(text.count(anchor) == 1, "Expected exactly one matching site block")
    fragment = FRAGMENT.read_text(encoding="utf-8")
    placeholder = '"{$REDUCTION_RELEASE_PUBLIC_ROOT:/var/www/Reduction.published}"'
    require(fragment.count(placeholder) == 2, "Download fragment has an unexpected root declaration")
    fragment = fragment.replace(placeholder, json.dumps(public_root))
    binding = "    # Public projection " + json.dumps(public_root) + "\n"
    block = BEGIN + binding + "".join("    " + line + "\n" for line in fragment.splitlines()) + END
    if BEGIN in text or END in text:
        require(text.count(BEGIN) == text.count(END) == 1, "Ambiguous existing download block")
        start, finish = text.index(BEGIN), text.index(END) + len(END)
        require(start < finish, "Invalid download block boundaries")
        require(binding in text[start:finish], "Existing public projection cannot be redirected")
        headers = list(re.finditer(r"(?m)^(\S[^\n{}]*) \{\r?$", text[:start]))
        require(headers and headers[-1].group(1) == site, "Existing download block belongs to another site")
        text = text[:start] + block + text[finish:]
    else:
        require(all(name not in text for name in MATCHERS), "An unmanaged download route already exists")
        text = text.replace(anchor, anchor + block, 1)
    return text.encode("utf-8")


def adapted(caddy, path, final_path=None):
    result = subprocess.run([caddy, "adapt", "--adapter", "caddyfile", "--config", str(path)],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    config = json.loads(result.stdout)
    if final_path is not None:
        # Caddy automatically hides its input Caddyfile. The prepared temporary
        # file will become the final path when activated; preserve every other hide.
        def replace_input(value):
            if isinstance(value, list):
                for item in value:
                    replace_input(item)
            elif isinstance(value, dict):
                if isinstance(value.get("hide"), list):
                    value["hide"] = [str(final_path) if item == str(path) else item for item in value["hide"]]
                for item in value.values():
                    replace_input(item)
        replace_input(config)
    return config


def unrelated_routes(config):
    result = copy.deepcopy(config)
    removed = 0
    def walk(value):
        nonlocal removed
        if isinstance(value, list):
            for item in value[:]:
                match = item.get("match") if isinstance(item, dict) else None
                if (match and len(match) == 1 and
                        match[0].get("path_regexp", {}).get("name") in MATCHERS):
                    value.remove(item)
                    removed += 1
                else:
                    walk(item)
        elif isinstance(value, dict):
            for item in value.values():
                walk(item)
    walk(result)
    groups = {}
    def normalize(value):
        if isinstance(value, list):
            for item in value:
                normalize(item)
        elif isinstance(value, dict):
            if "group" in value:
                name = value["group"]
                value["group"] = groups.setdefault(name, "group" + str(len(groups)))
            for item in value.values():
                normalize(item)
    normalize(result)
    return result, removed


def active(admin):
    parsed = urlsplit(admin)
    require(parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "::1", "localhost") and
            not parsed.username and not parsed.query and not parsed.fragment and parsed.path in ("", "/"),
            "Caddy admin endpoint must be local")
    with build_opener(ProxyHandler({})).open(admin.rstrip("/") + "/config/", timeout=5) as response:
        return json.load(response)


def replace_config(path, data):
    metadata = path.stat()
    with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".download-routes-", delete=False) as output:
        temporary = Path(output.name)
        try:
            os.fchmod(output.fileno(), metadata.st_mode & 0o777)
            if metadata.st_uid != os.getuid() or metadata.st_gid != os.getgid():
                os.fchown(output.fileno(), metadata.st_uid, metadata.st_gid)
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        except BaseException:
            unlink_if_present(temporary)
            raise
    try:
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        unlink_if_present(temporary)


def install(args):
    require(args.config.is_file() and not args.config.is_symlink(), "Expected a regular Caddyfile")
    args.config = args.config.resolve()
    original = args.config.read_bytes()
    require(re.fullmatch(r"[a-f0-9]{64}", args.expected_sha256) and digest(original) == args.expected_sha256,
            "Caddyfile changed since review")
    proposed = proposed_config(original, args.site, args.public_root)
    before = adapted(args.caddy, args.config)
    with tempfile.NamedTemporaryFile(dir=args.config.parent, suffix=".Caddyfile") as output:
        output.write(proposed)
        output.flush()
        draft = Path(output.name)
        subprocess.run([args.caddy, "validate", "--adapter", "caddyfile", "--config", str(draft)],
                       check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        after = adapted(args.caddy, draft, args.config)
    kept_before, old_count = unrelated_routes(before)
    kept_after, new_count = unrelated_routes(after)
    require(old_count <= len(MATCHERS) and new_count == len(MATCHERS) and kept_before == kept_after,
            "Configuration outside the download route would change")
    args.evidence.mkdir(mode=0o700, parents=True, exist_ok=True)
    evidence = Path(tempfile.mkdtemp(prefix="download-routes-", dir=args.evidence))
    (evidence / "Caddyfile.before").write_bytes(original)
    (evidence / "Caddyfile.proposed").write_bytes(proposed)
    (evidence / "before.json").write_text(json.dumps(before, indent=2) + "\n")
    (evidence / "proposed.json").write_text(json.dumps(after, indent=2) + "\n")
    result = {"status": "validated", "beforeSha256": digest(original),
              "afterSha256": digest(proposed), "publicRoot": args.public_root, "evidence": str(evidence)}
    if args.apply:
        require(active(args.admin) == before, "Disk and active Caddy configuration differ")
        require(args.config.read_bytes() == original, "Caddyfile changed during validation")
        initialize_public_root(args.public_root, args.legacy_root, args.config)
        if proposed == original:
            result["status"] = "unchanged"
        else:
            address = args.admin[len("http://"):].rstrip("/")
            def reload():
                subprocess.run([args.caddy, "reload", "--adapter", "caddyfile", "--config",
                                str(args.config), "--address", address], check=True,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            try:
                replace_config(args.config, proposed)
                reload()
                observed = active(args.admin)
                (evidence / "observed.json").write_text(json.dumps(observed, indent=2) + "\n")
                require(observed == after, "Caddy did not activate the prepared download route")
            except BaseException:
                try:
                    running = active(args.admin)
                except OSError:
                    running = None
                result["status"] = "failed"
                result["rollback"] = "requires-review"
                if args.config.read_bytes() == proposed and running in (before, after):
                    replace_config(args.config, original)
                    reload()
                    require(active(args.admin) == before, "Caddy rollback was not confirmed")
                    result["rollback"] = "confirmed"
                (evidence / "receipt.json").write_text(json.dumps(result, indent=2) + "\n")
                raise
            result["status"] = "applied"
    (evidence / "receipt.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=Path("/etc/caddy/Caddyfile"))
    parser.add_argument("--site", default="ai.7-sunday.com")
    parser.add_argument("--legacy-root", default="/var/www/Reduction")
    parser.add_argument("--public-root", default="/var/www/Reduction.published")
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--caddy", default="/usr/bin/caddy")
    parser.add_argument("--admin", default="http://127.0.0.1:2019")
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    with (args.config.parent / ".reduction-download-routes.lock").open("a+b") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        print(json.dumps(install(args)))


if __name__ == "__main__":
    main()
