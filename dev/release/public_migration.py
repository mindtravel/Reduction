"""Retire the recognized historical wide download rule using one current sealed approval.

Directory inspection detects missing evidence; it never creates publication authority.
Original historical JSON bytes are embedded read-only in the current migration plan.
"""
import base64
import copy
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import tempfile
from types import SimpleNamespace
from urllib.parse import urlsplit

from release_protocol import SERVED_ARTIFACT_PATTERNS

LEGACY_FRAGMENT_SHA256 = "5dea6fb958a057696a55bf87fb3daa9c54f6a0a65026390b0ebeea511015e420"
BEGIN = b"    # BEGIN Reduction published downloads\n"
END = b"    # END Reduction published downloads\n"
# The wide route matches the publisher's artefact names; manifest.json is served separately.
WIDE_PATTERN = r"^/Reduction/(beta/)?(" + "|".join(SERVED_ARTIFACT_PATTERNS) + r")$"
PRIVATE_PATTERN = r"^/Reduction/(beta/)?[.]release-"
ARTIFACT_KEYS = {"kind", "name", "sha256", "size", "path"}
MAX_PLAN = 6 * 1024 * 1024


def require(value, message):
    if not value:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode()


def pack(data):
    return {"sha256": digest(data), "base64": base64.b64encode(data).decode("ascii")}


def unpack(value):
    require(isinstance(value, dict) and value.keys() == {"sha256", "base64"}, "Invalid historical byte evidence")
    data = base64.b64decode(value["base64"], validate=True)
    require(digest(data) == value["sha256"], "Historical byte evidence changed")
    return data


def read_regular(path):
    path = Path(path).absolute()
    require(path.resolve() == path and path.is_file() and not path.is_symlink(), "Missing or linked historical evidence: " + str(path))
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(descriptor, "rb") as stream:
        before = os.fstat(stream.fileno())
        data = stream.read()
        after = os.fstat(stream.fileno())
    require((before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
            (after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns), "Historical evidence changed while reading")
    return data


def file_identity(path):
    path = Path(path).absolute()
    require(path.resolve() == path and path.is_file() and not path.is_symlink(),
            "Missing or linked historical file: " + str(path))
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as stream:
        before = os.fstat(stream.fileno())
        result = hashlib.file_digest(stream, "sha256").hexdigest()
        after = os.fstat(stream.fileno())
    require((before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
            (after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns), "Historical file changed while reading")
    return {"sha256": result, "size": before.st_size}


def _history(record, current):
    from release_protocol import (approved_release, assets, check_windows_package, parse_manifest,
                                  parse_windows_release, windows_release_name)
    from public_projection import declaration
    expected_keys = {"seal", "approval", "verified", "manifest", "metadata", "files"}
    require(isinstance(record, dict) and record.keys() == expected_keys, "Incomplete historical evidence")
    old = json.loads(unpack(record["seal"]))
    approval = json.loads(unpack(record["approval"]))
    verified = json.loads(unpack(record["verified"]))
    raw = unpack(record["manifest"])
    manifest = parse_manifest(raw)
    approved_release(old, approval, approval.get("transaction"))
    require(digest(raw) == old["manifest"] and old["android"] == manifest["sha256"] and
            old["version"] == manifest["versionName"] and old["code"] == manifest["versionCode"],
            "Historical manifest differs from its original seal")
    required = {"manifest": old["manifest"], "version": old["version"], "code": old["code"],
                "channel": old["channel"], "url": old["url"]}
    require(all(verified.get(k) == v for k, v in required.items()) and
            type(verified.get("code")) is int and
            ("candidate" not in verified or verified["candidate"] == old["candidate"]),
            "Missing original verified publication receipt")
    legacy, public, _ = declaration(current)
    parsed = urlsplit(old["url"])
    current_url = urlsplit(current["url"])
    prefix = "/Reduction/" + ("beta/" if old["channel"] == "beta" else "")
    require(old["channel"] in ("stable", "beta") and old["host"] == current["host"] and
            parsed.scheme == "https" and parsed.netloc == current_url.netloc and
            parsed.path == prefix + "manifest.json" and not parsed.query and not parsed.fragment and
            old["directory"] == legacy + ("/beta" if old["channel"] == "beta" else ""),
            "Historical release belongs to another host, channel or legacy root")
    if "downloadProtocol" in old:
        old_legacy, old_public, source_root = declaration(old)
        require(old_legacy == legacy and old_public == public, "Historical projection belongs to another root")
    else:
        source_root = old["directory"]
    net = SimpleNamespace(channel=old["channel"], manifest_url=old["url"], directory=old["directory"])
    hashes = dict(assets(manifest))
    kinds = {manifest["apk"]: "android"}
    if manifest.get("patch"):
        kinds[manifest["patch"]["apk"]] = "patch"
    if manifest.get("assetsZip"):
        kinds[manifest["assetsZip"]] = "web-assets"
    known_sizes = {}
    if old.get("platforms") == ["android"]:
        require(old["channel"] == "stable" and "windows" not in old and record["metadata"] is None,
                "Invalid historical Android-only release")
    elif "windows" in manifest:
        windows = check_windows_package(manifest, manifest["windows"])
        require(old.get("windows") == windows["sha256"] and record["metadata"] is None,
                "Historical Windows package changed")
        hashes[windows["zip"]] = windows["sha256"]; known_sizes[windows["zip"]] = windows["size"]
    else:
        metadata = unpack(record["metadata"])
        require(digest(metadata) == old.get("windowsMetadata"), "Historical Windows metadata changed")
        release = parse_windows_release(net, metadata, manifest, raw)
        require(release["sourceVersion"] == old["source"] and release["windows"]["sha256"] == old["windows"],
                "Historical Windows source differs")
        windows = release["windows"]
        hashes[windows["zip"]] = windows["sha256"]; known_sizes[windows["zip"]] = windows["size"]
        name = windows_release_name(manifest)
        hashes[name] = digest(metadata); known_sizes[name] = len(metadata); kinds[name] = "windows-metadata"
    if "windows" in old:
        kinds[windows["zip"]] = "windows"
    files = record["files"]
    require(isinstance(files, list) and len(files) == len(hashes), "Historical artifact inventory is incomplete")
    by_name = {row["name"]: row for row in files}
    require(len(by_name) == len(files) and set(by_name) == set(hashes), "Unknown or duplicate historical artifact")
    for name, row in by_name.items():
        require(row.keys() == ARTIFACT_KEYS and row["sha256"] == hashes[name] and row["kind"] == kinds[name] and
                row["path"] == prefix + name and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", name) and
                type(row["size"]) is int and row["size"] > 0 and
                (name not in known_sizes or row["size"] == known_sizes[name]), "Historical artifact identity changed")
    if "publication" in old:
        approved_files = {row["name"]:row for row in old["publication"]["artifacts"]
                          if row["kind"] not in ("manifest", "download-contract")}
        require(approved_files == by_name, "Historical inventory differs from original approved paths")
    return [dict(row, channel=old["channel"], url=old["url"],
                 source=str(PurePosixPath(source_root)/row["name"]), provenance=[record["seal"]["sha256"]])
            for row in files]


def _retained(histories, seal):
    from public_projection import declaration, descriptor_bytes, DESCRIPTOR_NAME
    require(isinstance(histories, list) and histories, "Migration requires explicit trusted historical seals")
    require(len({row["seal"]["sha256"] for row in histories}) == len(histories), "Duplicate historical seal")
    entries = {}
    for history in histories:
        for row in _history(history, seal):
            prior = entries.get(row["path"])
            if prior:
                require(all(prior[k] == row[k] for k in ARTIFACT_KEYS), "Conflicting original approvals for one historical URL")
                prior["provenance"].extend(row["provenance"])
            else:
                entries[row["path"]] = row
    legacy, public, _ = declaration(seal)
    body = descriptor_bytes(public)
    origin = urlsplit(seal["url"])
    for channel in ("stable", "beta"):
        prefix = "/Reduction/" + ("beta/" if channel == "beta" else "")
        path = prefix + DESCRIPTOR_NAME
        entries[path] = dict(kind="download-contract", name=DESCRIPTOR_NAME, sha256=digest(body), size=len(body),
            path=path, channel=channel, url=origin._replace(path=prefix+"manifest.json").geturl(),
            source=str(PurePosixPath(public)/path.lstrip("/")), provenance=["sealed-download-protocol"])
    current = {row["path"]: row for row in seal["publication"]["artifacts"]}
    for path, entry in entries.items():
        if path in current:
            require(all(current[path][k] == entry[k] for k in ARTIFACT_KEYS), "Candidate conflicts with an approved historical URL")
    return sorted(entries.values(), key=lambda row:row["path"])


def legacy_block(fragment, public_root):
    require(digest(fragment) == LEGACY_FRAGMENT_SHA256, "Unknown historical download fragment; supply reviewed evidence")
    text = fragment.decode("utf-8")
    placeholder = '"{$REDUCTION_RELEASE_PUBLIC_ROOT:/var/www/Reduction.published}"'
    require(text.count(placeholder) == 2, "Unknown historical fragment roots")
    text = text.replace(placeholder, json.dumps(public_root))
    return BEGIN + ("    # Public projection " + json.dumps(public_root) + "\n").encode() + b"".join(
        b"    " + line.encode() + b"\n" for line in text.splitlines()) + END


def validate_plan(seal):
    from public_projection import declaration
    plan = seal.get("migration")
    require(isinstance(plan, dict) and plan.keys() == {
        "schema", "requestSha256", "config", "fragment", "blockSha256", "publicRoot",
        "history", "retained", "planSha256"}, "Invalid sealed migration plan")
    require(plan["schema"] == 1 and type(plan["schema"]) is int and len(canonical(plan)) <= MAX_PLAN and
            re.fullmatch(r"[a-f0-9]{64}", plan["requestSha256"]), "Invalid migration plan identity")
    require(digest(canonical({k:v for k,v in plan.items() if k != "planSha256"})) == plan["planSha256"],
            "Sealed migration plan changed")
    _, public, _ = declaration(seal)
    require(urlsplit(seal["url"]).path == "/Reduction/" + ("beta/" if seal["channel"] == "beta" else "") + "manifest.json",
            "Historical wide policy belongs to the original Reduction URL prefix")
    require(plan["publicRoot"] == public and plan["config"]["sha256"] == seal["routeUpdate"]["configSha256"],
            "Migration root or reviewed configuration changed")
    config, fragment = unpack(plan["config"]), unpack(plan["fragment"])
    block = legacy_block(fragment, public)
    require(digest(block) == plan["blockSha256"] and config.count(block) == 1, "Historical download block is absent or ambiguous")
    position = config.index(block)
    headers = list(re.finditer(rb"(?m)^(\S[^\n{}]*) \{\r?$", config[:position]))
    site = urlsplit(seal["url"]).netloc
    require(headers and headers[-1][1].decode() in (site, "https://"+site), "Historical block belongs to another site")
    require(plan["retained"] == _retained(plan["history"], seal), "Retained inventory differs from trusted historical evidence")
    return plan


def prepare_plan(request_path, seal):
    from release_protocol import validated_publication
    request_raw = read_regular(request_path)
    request = json.loads(request_raw)
    require(isinstance(request, dict) and request.keys() == {"schema", "config", "fragment", "historical"} and
            request["schema"] == 1 and isinstance(request["historical"], list) and request["historical"],
            "Expected config, fragment and explicit historical sealed directories")
    histories = []
    for directory in request["historical"]:
        folder = Path(directory).absolute()
        values = {key:pack(read_regular(folder/name)) for key,name in
                  (("seal","seal.json"),("approval","approved.json"),("verified","verified.json"),("manifest","manifest.json"))}
        old, manifest = json.loads(unpack(values["seal"])), json.loads(unpack(values["manifest"]))
        net = SimpleNamespace(channel=old["channel"], host=old["host"], directory=old["directory"], manifest_url=old["url"])
        if "publicRoot" in old:
            net.public_root = old["publicRoot"]
        metadata = folder / ("release-" + manifest["versionName"] + ".json")
        values["metadata"] = pack(read_regular(metadata)) if "windowsMetadata" in old else None
        publication = validated_publication(net, folder, unpack(values["manifest"]), manifest, old)
        values["files"] = [row for row in publication["artifacts"] if row["kind"] not in ("manifest","download-contract")]
        _history(values, seal)
        # Re-read every original record, not merely its parsed object, before sealing the copy.
        for key,name in (("seal","seal.json"),("approval","approved.json"),("verified","verified.json"),("manifest","manifest.json")):
            require(read_regular(folder/name) == unpack(values[key]), "Historical input drifted during preparation")
        if values["metadata"] is not None:
            require(read_regular(metadata) == unpack(values["metadata"]), "Historical metadata drifted during preparation")
        require(validated_publication(net, folder, unpack(values["manifest"]), manifest, old) == publication,
                "Historical artifacts drifted during preparation")
        histories.append(values)
    config, fragment = read_regular(request["config"]), read_regular(request["fragment"])
    block = legacy_block(fragment, seal["publicRoot"])
    plan = dict(schema=1, requestSha256=digest(request_raw), config=pack(config), fragment=pack(fragment),
                blockSha256=digest(block), publicRoot=seal["publicRoot"], history=histories,
                retained=_retained(histories, seal))
    plan["planSha256"] = digest(canonical(plan))
    candidate = dict(seal, migration=plan)
    validate_plan(candidate)
    require(read_regular(request_path) == request_raw and read_regular(request["config"]) == config and
            read_regular(request["fragment"]) == fragment, "Migration input changed during preparation")
    return plan


def route_paths(seal):
    retained = validate_plan(seal)["retained"] if "migration" in seal else []
    return list(dict.fromkeys([row["path"] for row in seal["publication"]["artifacts"]] +
                              [row["path"] for row in retained]))


def retire(old, seal):
    plan = validate_plan(seal)
    block = legacy_block(unpack(plan["fragment"]), plan["publicRoot"])
    if block in old:
        require(digest(old) == plan["config"]["sha256"] and old.count(block) == 1, "Old configuration drifted before retirement")
        return old.replace(block, b"", 1)
    return old  # ConfigTransaction only accepts this as the same transaction's exact replay.


def strip_legacy(value, source, seal):
    plan = validate_plan(seal)
    block = legacy_block(unpack(plan["fragment"]), plan["publicRoot"])
    raw = Path(source).read_bytes()
    if block not in raw:
        return value
    require(digest(raw) == plan["config"]["sha256"], "Historical configuration evidence changed")
    value = copy.deepcopy(value)
    site = urlsplit(seal["url"]).hostname
    counts = {"reductionPrivateDownloads":0,"reductionPublishedDownloads":0}
    def leaves(handlers):
        output=[]
        for handler in handlers:
            if handler.get("handler") == "subroute":
                require(set(handler) == {"handler","routes"}, "Unknown historical subroute")
                for row in handler["routes"]:
                    require(set(row) == {"handle"}, "Unknown historical nested match")
                    output += leaves(row["handle"])
            else:
                output.append(handler)
        return output
    def check_rule(rule, name):
        require(set(rule) <= {"match","handle","group","terminal"}, "Unknown historical route semantics")
        if name == "reductionPrivateDownloads":
            expected={"path":["/Reduction/.release-*","/Reduction/beta/.release-*"],
                      "path_regexp":{"name":name,"pattern":PRIVATE_PATTERN}}
            require(rule["match"] == [expected] and leaves(rule["handle"]) ==
                    [{"handler":"static_response","body":"Not found","status_code":404}], "Changed old private protection")
        else:
            expected={"file":{"root":plan["publicRoot"],"try_files":["{http.request.uri.path}"]},
                      "path_regexp":{"name":name,"pattern":WIDE_PATTERN}}
            require(rule["match"] == [expected] and len(rule["handle"]) == 1 and
                    set(rule["handle"][0]) == {"handler","routes"} and rule["handle"][0]["handler"] == "subroute",
                    "Changed historical public matcher")
            routes=rule["handle"][0]["routes"]
            require(len(routes)==2 and routes[0].get("match")==[{"method":["GET","HEAD"]}] and
                    set(routes[0]) <= {"match","handle","group"} and set(routes[1]) <= {"handle","group"},
                    "Changed historical read/write methods")
            read=leaves(routes[0]["handle"]);deny=leaves(routes[1]["handle"])
            expected_read=[{"handler":"vars","root":plan["publicRoot"]},
                {"handler":"headers","response":{"set":{"Cache-Control":["no-cache"]}}},
                {"handler":"file_server","hide":[str(source)]}]
            expected_deny=[{"handler":"headers","response":{"set":{"Allow":["GET, HEAD"]}}},
                {"handler":"static_response","body":"Method not allowed","status_code":405}]
            require(sorted(map(canonical,read))==sorted(map(canonical,expected_read)) and
                    sorted(map(canonical,deny))==sorted(map(canonical,expected_deny)), "Changed historical file handler")
    def walk(item, inside=False):
        if isinstance(item,list):
            for row in item:walk(row,inside)
        elif isinstance(item,dict):
            inside = inside or any(row.get("host")==[site] for row in item.get("match",[]))
            if inside and isinstance(item.get("routes"),list):
                kept=[]
                for row in item["routes"]:
                    match=row.get("match",[])
                    name=match[0].get("path_regexp",{}).get("name") if len(match)==1 else None
                    if name in counts:
                        check_rule(row,name);counts[name]+=1
                    else:kept.append(row)
                item["routes"]=kept
            for child in item.values():walk(child,inside)
    walk(value)
    require(all(count==1 for count in counts.values()), "Incomplete historical rule retirement")
    return value


def verify_runtime(seal):
    from public_projection import declaration, descriptor_bytes
    plan=validate_plan(seal)
    _,public,_=declaration(seal)
    root=Path(public)
    require(root.is_dir() and root.resolve()==root, "Missing or linked historical projection")
    approved={row["path"]:row for row in plan["retained"]}
    approved.update({row["path"]:row for row in seal["publication"]["artifacts"]})
    for directory in (root/"Reduction",root/"Reduction/beta"):
        if not directory.exists():continue
        require(directory.is_dir() and directory.resolve()==directory, "Linked historical channel")
        for path in directory.iterdir():
            public_path="/"+path.relative_to(root).as_posix()
            if not re.fullmatch(WIDE_PATTERN,public_path):continue
            require(public_path in approved, "Missing trusted historical evidence for visible file: "+public_path)
            row=approved[public_path]
            require(file_identity(path)=={"sha256":row["sha256"],"size":row["size"]},
                    "Visible historical file drifted: "+public_path)
    for row in plan["retained"]:
        source=Path(row["source"]);target=root/row["path"].lstrip("/")
        if row["kind"] == "download-contract":
            require(row["sha256"]==digest(descriptor_bytes(public)), "Historical descriptor differs")
        else:
            require(file_identity(source)=={"sha256":row["sha256"],"size":row["size"]},
                    "Historical source file drifted: "+row["path"])
        if target.exists() or target.is_symlink():
            require(file_identity(target)=={"sha256":row["sha256"],"size":row["size"]},
                    "Historical target file drifted: "+row["path"])
    return {"retainedPaths":[row["path"] for row in plan["retained"]],
            "historicalSealHashes":[row["seal"]["sha256"] for row in plan["history"]],
            "planSha256":plan["planSha256"]}


def materialize(seal):
    from public_projection import declaration, descriptor_bytes
    verify_runtime(seal)
    _,public,_=declaration(seal)
    root=Path(public)
    for row in seal["migration"]["retained"]:
        target=root/row["path"].lstrip("/")
        require(target.parent.resolve()==target.parent, "Linked retained public directory")
        target.parent.mkdir(mode=0o755,parents=True,exist_ok=True);target.parent.chmod(0o755)
        if target.exists():continue
        with tempfile.NamedTemporaryFile(dir=target.parent,prefix=".migration-",delete=False) as stream:
            temporary=Path(stream.name)
            try:
                if row["kind"]=="download-contract":
                    stream.write(descriptor_bytes(public))
                else:
                    source=Path(row["source"])
                    require(source.resolve()==source, "Linked historical input")
                    with os.fdopen(os.open(source,os.O_RDONLY|os.O_NOFOLLOW),"rb") as incoming:
                        while chunk:=incoming.read(1024*1024):
                            stream.write(chunk)
                stream.flush();os.fchmod(stream.fileno(),0o644);os.fsync(stream.fileno())
            except BaseException:
                temporary.unlink(missing_ok=True)
                raise
        try:
            require(file_identity(temporary)=={"sha256":row["sha256"],"size":row["size"]},
                    "Historical input drifted during materialization")
            try:os.link(temporary,target)
            except FileExistsError:pass
            require(file_identity(target)=={"sha256":row["sha256"],"size":row["size"]}, "Concurrent retained file conflict")
            descriptor=os.open(target.parent,os.O_RDONLY|os.O_DIRECTORY)
            try:os.fsync(descriptor)
            finally:os.close(descriptor)
        finally:
            temporary.unlink(missing_ok=True)
    return verify_runtime(seal)
