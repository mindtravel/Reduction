"""Verify and add the account routes, or extend the existing GET/HEAD allowlist for one approved stable release."""
import argparse
import copy
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import urllib.request


site = "ai.7-sunday.com"
config = Path("/etc/caddy/Caddyfile")
local = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def check(value, message):
    if not value:
        raise RuntimeError(message)


def adapted(path):
    return json.loads(subprocess.check_output(["/usr/bin/caddy", "adapt", "--adapter", "caddyfile", "--config", str(path)],
                                              stderr=subprocess.DEVNULL, timeout=20))


def active():
    with local.open("http://127.0.0.1:2019/config/", timeout=8) as response:
        return json.load(response)


def add_sidecar(old, path):
    anchor = ("\n" + site + " {\n").encode()
    check(old.count(anchor) == 1, "Ambiguous release site")
    matcher = b"@reductionAccountReleaseSidecar"
    start = b"    " + matcher + b" {\n        method GET HEAD\n        path "
    end = b"\n    }\n    handle " + matcher + b" {\n        root * /var/www\n        file_server\n    }\n"
    target = path.encode()
    if matcher not in old:
        check(target not in old, "Release path already belongs to another route")
        return old.replace(anchor, anchor + start + target + end, 1)
    # Only update the exact GET/HEAD static route created by this helper. A customized
    # matcher or handler needs review before we can extend its public access.
    lines = old.splitlines(keepends=True)
    directives = [(i, line.split()) for i, line in enumerate(lines) if line.strip() and not line.lstrip().startswith(b"#")]
    declarations = [i for i, (_, words) in enumerate(directives) if words == [matcher, b"{"]]
    check(len(declarations) == 1 and sum(matcher in words for _, words in directives) == 2, "Unrecognized release metadata route")
    block = directives[declarations[0]:declarations[0] + 8]
    words = [tokens for _, tokens in block]
    check(len(words) == 8 and words[1] == [b"method", b"GET", b"HEAD"] and words[2][:1] == [b"path"] and
          words[3:] == [[b"}"], [b"handle", matcher, b"{"], [b"root", b"*", b"/var/www"], [b"file_server"], [b"}"]],
          "Unexpected release metadata matcher or handler")
    paths = words[2][1:]
    check(paths and len(paths) == len(set(paths)) and
          all(re.fullmatch(rb"/Reduction/release-[0-9]+[.][0-9]+[.][0-9]+[.]json", item) for item in paths),
          "Unexpected release metadata paths")
    if target in paths:
        return old
    check(target not in old, "Release path already belongs to another route")
    line = block[2][0]
    value = lines[line].rstrip()
    lines[line] = value + b" " + target + lines[line][len(value):]
    return b"".join(lines)


def equivalent(data, draft, allowed):
    retained = copy.deepcopy(data)
    groups, removed = {}, []
    def walk(obj, inside=False):
        if isinstance(obj, list):
            for item in obj:
                walk(item, inside)
        elif isinstance(obj, dict):
            inside = inside or any(row.get("host") == [site] for row in obj.get("match", []))
            if inside and allowed and "routes" in obj:
                keep = []
                for rule in obj["routes"]:
                    match = rule.get("match")
                    if match and len(match) == 1 and "path" in match[0]:
                        paths = match[0]["path"]
                        added = [path for path in paths if path in allowed]
                        if added:
                            removed.extend(added)
                            retained_paths = [path for path in paths if path not in allowed]
                            if not retained_paths:
                                continue
                            match[0]["path"] = retained_paths
                    keep.append(rule)
                obj["routes"] = keep
            if "group" in obj:
                obj["group"] = groups.setdefault(obj["group"], len(groups))
            if obj.get("handler") == "file_server" and "hide" in obj:
                obj["hide"] = [str(config) if s == str(draft) else s for s in obj["hide"]]
            for key in sorted(obj):
                walk(obj[key], inside)
    walk(retained)
    return retained, sorted(removed)


def replace(expected, replacement):
    info = config.lstat()
    check(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022, "Unexpected Caddyfile permissions")
    fd, tmp = tempfile.mkstemp(prefix=".account-", dir=str(config.parent))
    try:
        with os.fdopen(fd, "wb") as output:
            os.fchown(output.fileno(), info.st_uid, info.st_gid)
            os.fchmod(output.fileno(), stat.S_IMODE(info.st_mode))
            output.write(replacement)
            output.flush()
            os.fsync(output.fileno())
        for attr in os.listxattr(str(config)):
            os.setxattr(tmp, attr, os.getxattr(str(config), attr))
        check(config.read_bytes() == expected, "Concurrent Caddyfile edit")
        os.replace(tmp, str(config))
        directory = os.open(str(config.parent), os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)


def publish(expected_hash, evidence, version, dry_run):
    if version:
        check(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version), "Invalid release version")
        sidecar = "/Reduction/release-" + version + ".json"
        expected_paths = [sidecar]
    else:
        with local.open("http://127.0.0.1:18794/Reduction/account/healthz", timeout=5) as response:
            check(response.status == 200, "Account health failed")
        expected_paths = ["/Reduction/account", "/Reduction/account/*"]
        fragment = Path(__file__).with_name("Caddyfile.fragment").read_bytes().strip(b"\r\n") + b"\n"
    old = config.read_bytes()
    current_hash = hashlib.sha256(old).hexdigest()
    if current_hash != expected_hash:
        # A previous invocation may already have applied this exact edit and lost its reply.
        # Recognize it only from that invocation's preflight bytes, and only as a read-only retry.
        before = evidence / "Caddyfile.before"
        check(version and before.is_file() and not before.is_symlink(), "Caddyfile differs from preflight")
        original = before.read_bytes()
        check(hashlib.sha256(original).hexdigest() == expected_hash and add_sidecar(original, sidecar) == old,
              "Caddyfile differs from preflight")
    previous = adapted(config)
    check(active() == previous, "Disk and live configuration differ")
    if version:
        new = add_sidecar(old, sidecar)
        if new == old:
            check(equivalent(previous, config, expected_paths)[1] == expected_paths, "Release route differs on this site")
            print(json.dumps({"status": "already-configured", "paths": expected_paths, "sha256": current_hash}))
            return
    else:
        anchor = ("\n" + site + " {\n").encode()
        check(old.count(anchor) == 1 and all(s.encode() not in old for s in expected_paths), "Ambiguous site or existing routes")
        new = old.replace(anchor, anchor + fragment, 1)
    evidence.mkdir(mode=0o700, exist_ok=bool(version))
    draft = evidence / "Caddyfile.proposed"
    info = evidence.lstat()
    check(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o077,
          "Expected a private route evidence directory")
    for path, data in ((evidence / "Caddyfile.before", old), (draft, new)):
        if path.exists() or path.is_symlink():
            check(path.is_file() and not path.is_symlink() and path.read_bytes() == data, "Route evidence changed")
        else:
            with path.open("xb") as out:
                out.write(data)
    subprocess.run(["/usr/bin/caddy", "validate", "--adapter", "caddyfile", "--config", str(draft)],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
    proposed = adapted(draft)
    kept, added = equivalent(proposed, draft, expected_paths)
    check(added == expected_paths and kept == equivalent(previous, config, [])[0], "Routes outside the intended change would change")
    if dry_run:
        print(json.dumps({"status":"validated-only", "paths":added, "beforeSha256":expected_hash}))
        return
    check(active() == previous, "Live Caddy config changed concurrently")
    replace(old, new)
    try:
        subprocess.run(["systemctl", "reload", "caddy"], check=True, timeout=25)
        check(active() == adapted(config), "Caddy did not load the reviewed file")
    except Exception:
        if config.read_bytes() == new and active() in (previous, adapted(config)):
            replace(new, old)
            subprocess.run(["systemctl", "reload", "caddy"], check=True, timeout=25)
        raise
    result = dict(beforeSha256=expected_hash, afterSha256=hashlib.sha256(new).hexdigest(), routes=added)
    (evidence / "published.json").write_text(json.dumps(result) + "\n")
    print(json.dumps(result))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-sha256", required=True)
    parser.add_argument("--evidence", required=True, type=Path)
    parser.add_argument("--sidecar-version", help="Add the approved stable version's exact Windows metadata path; keep previous paths")
    parser.add_argument("--validate-only", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    with open("/run/reduction-account-route.lock", "a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        publish(args.expected_sha256, args.evidence, args.sidecar_version, args.validate_only)
