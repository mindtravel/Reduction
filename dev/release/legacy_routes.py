"""Pure interpretation of historical sidecar policy. No CLI, file mutation or authorization."""
import copy
import hashlib
from pathlib import Path
import re

site = "ai.7-sunday.com"
config = Path("/etc/caddy/Caddyfile")

def check(value, message):
    if not value:
        raise RuntimeError(message)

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



def inspect_configuration(expected_hash, current, model, version, *, original=None, source=config):
    """Describe a historical already-applied sidecar. Never opens files or invokes a tool."""
    check(re.fullmatch(r"[0-9]+[.][0-9]+[.][0-9]+", version), "Invalid historical version")
    path = "/Reduction/release-" + version + ".json"
    if hashlib.sha256(current).hexdigest() != expected_hash:
        check(original is not None and hashlib.sha256(original).hexdigest() == expected_hash
              and add_sidecar(original, path) == current, "Caddyfile differs from preflight")
    check(add_sidecar(current, path) == current, "Historical configuration is read-only")
    check(equivalent(model, source, [path])[1] == [path], "Historical release route differs")
    return dict(status="already-configured", readOnly=True, paths=[path],
                sha256=hashlib.sha256(current).hexdigest())
