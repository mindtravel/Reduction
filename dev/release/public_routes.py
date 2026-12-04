"""Release policy for exact file routes; configuration I/O lives in proxy_config."""
import copy
import json
from pathlib import PurePosixPath
import re
import shlex
from urllib.parse import urlsplit

from release_protocol import require
try:
    from dev.deploy.proxy_config import comparable
except ModuleNotFoundError:
    from proxy_config import comparable


class _ExactRoutes:
    def __init__(self, seal, publication, *, root=None, entries=None, suffix="", require_manifest=True, file_root=None):
        require(publication.get("schema") == 1 and publication.get("channel") == seal.get("channel") and
                publication.get("version") == seal.get("version") and publication.get("url") == seal.get("url"),
                "Route publication differs from its seal")
        url = urlsplit(publication["url"])
        require(url.scheme == "https" and url.hostname and re.fullmatch(r"[A-Za-z0-9.-]+", url.hostname),
                "Invalid public route site")
        self.site, self.site_label = url.hostname, url.netloc
        self.prefix = url.path.removesuffix("/manifest.json")
        self.root = root or seal["directory"]
        self.file_root = file_root
        root = PurePosixPath(self.root)
        require(root.is_absolute() and str(root) == self.root and ".." not in root.parts and
                not any(c in self.root for c in "\r\n\0{}"), "Invalid public file root")
        require(publication["channel"] in ("stable", "beta", "trial"), "Invalid public route channel")
        if publication["channel"] == "stable":
            require(not self.prefix.endswith("/beta") and not self.prefix.endswith("/trial"),
                    "Release route channel prefix differs")
        else:
            require(self.prefix.endswith("/" + publication["channel"]),
                    "Release route channel prefix differs")
        self.matcher = "@reductionPublic" + publication["channel"].capitalize() + suffix
        entries = publication.get("artifacts") if entries is None else entries
        require(isinstance(entries, list) and entries, "Empty public release artifact list")
        self.paths = []
        for entry in entries:
            require(isinstance(entry, dict) and entry.keys() == {"kind", "name", "sha256", "size", "path"} and
                    entry["kind"] in ("manifest", "android", "patch", "web-assets", "windows", "windows-metadata", "download-contract") and
                    re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", entry["name"]) and
                    entry["path"] == self.prefix + "/" + entry["name"] and
                    re.fullmatch(r"[a-f0-9]{64}", entry["sha256"]) and
                    type(entry["size"]) is int and entry["size"] > 0, "Invalid exact public artifact")
            self.paths.append(entry["path"])
        require(len(self.paths) == len(set(self.paths)), "Duplicate public release path")
        require(not require_manifest or sum(entry["kind"] == "manifest" and entry["name"] == "manifest.json" for entry in entries) == 1,
                "Missing channel manifest route")

    def _block(self, old, deny):
        newline = b"\r\n" if b"\r\n" in old else b"\n"
        candidates = [(newline + label.encode() + b" {" + newline) for label in
                      (self.site_label, "https://" + self.site_label)]
        require(sum(old.count(anchor) for anchor in candidates) == 1, "Ambiguous public release site")
        anchor = next(anchor for anchor in candidates if anchor in old)
        matcher = self.matcher + ("Write" if deny else "")
        lines = [matcher + " {", ("    not method " if deny else "    method ") + "GET HEAD",
                 "    path " + " ".join(self.paths), "}", "handle " + matcher + " {"]
        if deny:
            lines += ['    header Allow "GET, HEAD"', '    respond "Method not allowed" 405', "}"]
        else:
            if self.prefix:
                lines.append("    uri strip_prefix " + self.prefix)
            lines += ["    root * " + json.dumps(self.root), '    header Cache-Control "no-cache"',
                      "    file_server", "}"]
        if self.file_root and not deny:
            lines[3:3] = ["    file {", "        root " + json.dumps(self.file_root),
                          "        try_files {path}", "    }"]
        expected = [shlex.split(line, comments=True) for line in lines]
        all_lines = old.splitlines(keepends=True)
        directives = [(i, shlex.split(line.decode(), comments=True)) for i, line in enumerate(all_lines)
                      if line.strip() and not line.lstrip().startswith(b"#")]
        declarations = [i for i, (_, words) in enumerate(directives) if words == [matcher, "{"]]
        if not declarations:
            require(not any(matcher in words for _, words in directives), "Unrecognized public release matcher")
            block = b"".join(b"    " + line.encode() + newline for line in lines)
            return old.replace(anchor, anchor + block, 1)
        require(len(declarations) == 1 and sum(matcher in words for _, words in directives) == 2,
                "Unrecognized public release matcher")
        block = directives[declarations[0]:declarations[0] + len(lines)]
        actual = [words for _, words in block]
        require(len(actual) == len(expected) and actual[:2] == expected[:2] and
                actual[2][:1] == ["path"] and actual[3:] == expected[3:],
                "Changed public release methods or file handler")
        previous = actual[2][1:]
        prefix = self.prefix + "/"
        require(previous and len(previous) == len(set(previous)) and all(
            item.startswith(prefix) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", item[len(prefix):])
            for item in previous), "Unexpected public release paths")
        added = [value for value in self.paths if value not in previous]
        if not added:
            return old
        number = block[2][0]
        value = all_lines[number].rstrip(b"\r\n")
        all_lines[number] = value + b" " + " ".join(added).encode() + all_lines[number][len(value):]
        return b"".join(all_lines)

    def render(self, old):
        return self._block(self._block(old, False), True)

    def _owned_handler(self, rule, source, deny):
        match = rule.get("match")
        expected_match = {"path", "not"} if deny else {"path", "method"}
        if self.file_root and not deny:
            expected_match.add("file")
        if not (isinstance(match, list) and len(match) == 1 and set(match[0]) == expected_match and
                set(rule) <= {"match", "handle", "group", "terminal"}):
            return False
        if deny:
            if match[0]["not"] != [{"method": ["GET", "HEAD"]}]:
                return False
        elif match[0]["method"] != ["GET", "HEAD"]:
            return False
        if self.file_root and not deny and match[0].get("file") != {
                "root":self.file_root, "try_files":["{http.request.uri.path}"]}:
            return False
        counts = {"vars": 0, "rewrite": 0, "file_server": 0, "headers": 0, "static_response": 0}
        def handlers(items):
            if not isinstance(items, list) or not items:
                return False
            for item in items:
                if not isinstance(item, dict):
                    return False
                kind = item.get("handler")
                if kind == "subroute":
                    if set(item) != {"handler", "routes"} or not item["routes"]:
                        return False
                    for nested in item["routes"]:
                        if set(nested) != {"handle"} or not handlers(nested["handle"]):
                            return False
                elif kind == "vars":
                    if item != {"handler": "vars", "root": self.root}:
                        return False
                    counts[kind] += 1
                elif kind == "rewrite":
                    if item != {"handler": "rewrite", "strip_path_prefix": self.prefix}:
                        return False
                    counts[kind] += 1
                elif kind == "file_server":
                    if set(item) - {"handler", "hide"} or item.get("hide", []) not in ([], [str(source)]):
                        return False
                    counts[kind] += 1
                elif kind == "headers":
                    key, value = ("Allow", "GET, HEAD") if deny else ("Cache-Control", "no-cache")
                    if item != {"handler": "headers", "response": {"set": {key: [value]}}}:
                        return False
                    counts[kind] += 1
                elif kind == "static_response":
                    if item != {"handler": "static_response", "body": "Method not allowed", "status_code": 405}:
                        return False
                    counts[kind] += 1
                else:
                    return False
            return True
        expected = dict(vars=0, rewrite=0, file_server=0, headers=1, static_response=1) if deny else dict(
            vars=1, rewrite=1 if self.prefix else 0, file_server=1, headers=1, static_response=0)
        return handlers(rule.get("handle")) and counts == expected

    def _without_reviewed_paths(self, value, source, *, normalize=True):
        value = copy.deepcopy(value)
        observed = {"read": [], "deny": []}
        allowed = set(self.paths)
        def visit(item, inside=False):
            if isinstance(item, list):
                for child in item:
                    visit(child, inside)
            elif isinstance(item, dict):
                inside = inside or any(row.get("host") == [self.site] for row in item.get("match", []))
                if inside and isinstance(item.get("routes"), list):
                    kept = []
                    for rule in item["routes"]:
                        kind = "read" if self._owned_handler(rule, source, False) else (
                            "deny" if self._owned_handler(rule, source, True) else None)
                        if kind:
                            paths = rule["match"][0]["path"]
                            selected = [p for p in paths if p in allowed]
                            observed[kind].extend(selected)
                            remaining = [p for p in paths if p not in allowed]
                            if selected and not remaining:
                                continue
                            if selected:
                                rule["match"][0]["path"] = remaining
                        kept.append(rule)
                    item["routes"] = kept
                for key in sorted(item):
                    visit(item[key], inside)
        visit(value)
        return (comparable(value, source) if normalize else value), observed

    def verify(self, previous, proposed, previous_path, proposed_path):
        kept_before, _ = self._without_reviewed_paths(previous, previous_path)
        kept_after, present = self._without_reviewed_paths(proposed, proposed_path)
        require(all(sorted(present[kind]) == sorted(self.paths) for kind in ("read", "deny")),
                "Exact GET/HEAD artifact routes are missing or duplicated")
        require(kept_before == kept_after, "Routes outside the approved artifact list would change")
        return dict(paths=sorted(self.paths), methods=["GET", "HEAD"], otherMethods=405,
                    root=self.root, site=self.site)


class ReleaseRoutes:
    def __init__(self, seal, publication):
        from public_migration import route_paths, validate_plan
        self.seal = seal
        self.migration = validate_plan(seal) if "migration" in seal else None
        self.paths = route_paths(seal)
        self.private = "downloadProtocol" in seal
        if self.private:
            from public_projection import declaration
            legacy, public, directory = declaration(seal)
            pointer = [row for row in publication["artifacts"] if row["kind"] == "manifest"]
            assets = {seal["channel"]:{row["path"]:row for row in publication["artifacts"] if row["kind"] != "manifest"}}
            urls = {seal["channel"]:seal["url"]}
            if self.migration:
                for row in self.migration["retained"]:
                    selected = {k:row[k] for k in ("kind","name","sha256","size","path")}
                    by_path = assets.setdefault(row["channel"], {})
                    require(row["path"] not in by_path or by_path[row["path"]] == selected,
                            "Candidate conflicts with historical exact paths")
                    by_path[row["path"]] = selected
                    urls[row["channel"]] = row["url"]
            self.groups = [_ExactRoutes(seal, publication, entries=pointer, suffix="Manifest")]
            for channel, rows in assets.items():
                group_seal = dict(seal, channel=channel, url=urls[channel],
                                  directory=legacy + ("/" + channel if channel in ("beta", "trial") else ""))
                group_publication = dict(schema=1, channel=channel, version=seal["version"],
                                         url=urls[channel], artifacts=list(rows.values()))
                projected = str(PurePosixPath(public)/urlsplit(urls[channel]).path.lstrip("/")).removesuffix("/manifest.json")
                self.groups.append(_ExactRoutes(group_seal, group_publication, root=projected,
                    entries=list(rows.values()), require_manifest=False, file_root=public))
            self.root = directory
        else:
            self.groups = [_ExactRoutes(seal, publication)]
            self.root = self.groups[0].root
        self.site = self.groups[0].site
        prefix = self.groups[0].prefix.removesuffix("/" + seal["channel"]) \
            if seal["channel"] in ("beta", "trial") else self.groups[0].prefix
        self.denied = [prefix + "/.release-*", prefix + "/beta/.release-*"]
        if seal["channel"] == "trial":
            self.denied.append(prefix + "/trial/.release-*")
        self.private_block = "\n".join([
            "    @reductionPrivateDownloads {", "        path " + " ".join(self.denied), "    }",
            "    handle @reductionPrivateDownloads {", '        respond "Not found" 404', "    }", ""]).encode()

    def render(self, old):
        if self.migration:
            from public_migration import retire
            old = retire(old, self.seal)
        if self.private:
            require(self.migration or b"reductionPublishedDownloads" not in old,
                    "A former broad download policy requires explicit migration of its approved historical inventory")
            if b"@reductionPrivateDownloads" in old:
                require(old.count(self.private_block) == 1, "Changed private staging protection")
            else:
                anchor = next((b"\n" + name.encode() + b" {\n" for name in
                               (self.groups[0].site_label, "https://" + self.groups[0].site_label)
                               if b"\n" + name.encode() + b" {\n" in old), None)
                require(anchor is not None, "Missing release site")
                old = old.replace(anchor, anchor + self.private_block, 1)
        for group in self.groups:
            old = group.render(old)
        return old

    def _without(self, value, source):
        if self.migration:
            from public_migration import strip_legacy
            value = strip_legacy(value, source, self.seal)
        observed = []
        for group in self.groups:
            value, present = group._without_reviewed_paths(value, source, normalize=False)
            observed.append(present)
        count = 0
        def visit(item, inside=False):
            nonlocal count
            if isinstance(item, list):
                for child in item:
                    visit(child, inside)
            elif isinstance(item, dict):
                inside = inside or any(row.get("host") == [self.site] for row in item.get("match", []))
                if inside and isinstance(item.get("routes"), list) and self.private:
                    kept=[]
                    for rule in item["routes"]:
                        if (rule.get("match") == [{"path":self.denied}] and
                            rule.get("handle") == [{"handler":"subroute","routes":[{"handle":[
                                {"handler":"static_response","body":"Not found","status_code":404}]}]}]
                            and set(rule) <= {"match","handle","group","terminal"}):
                            count += 1
                        else:
                            kept.append(rule)
                    item["routes"]=kept
                for key in sorted(item):
                    visit(item[key], inside)
        visit(value)
        return comparable(value,source), observed,count

    def verify(self, previous, proposed, previous_path, proposed_path):
        kept_before, _, old_private = self._without(previous, previous_path)
        kept_after, observations, new_private = self._without(proposed, proposed_path)
        for group, present in zip(self.groups, observations):
            require(all(sorted(present[kind]) == sorted(group.paths) for kind in ("read", "deny")),
                    "Exact GET/HEAD artifact routes are missing or duplicated")
        require(not self.private or old_private <= 1 and new_private == 1, "Private staging protection is missing")
        require(kept_before == kept_after, "Routes outside the approved artifact list would change")
        return dict(paths=sorted(self.paths), methods=["GET","HEAD"], otherMethods=405, root=self.root, site=self.site)
