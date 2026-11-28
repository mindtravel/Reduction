"""Apply only exact download paths from the existing sealed release and native approval."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import sys

CONFIG = Path("/etc/caddy/Caddyfile")
LOCK = Path("/run/reduction-account-route.lock")
TOOLS = ("publish-routes.py", "release_protocol.py", "public_routes.py", "proxy_config.py", "public_projection.py", "public_migration.py")


def read_input(path):
    path = Path(path).absolute()
    info = path.lstat()
    if (path.resolve() != path or not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
            or info.st_mode & 0o022):
        raise ValueError("Expected an owned immutable release input")
    return path.read_bytes()


def review(seal, approval, transaction, *, unapproved_preview=False):
    route = seal.get("routeUpdate", {})
    if not isinstance(route, dict) or set(route.get("tools", {})) != set(TOOLS):
        raise ValueError("Historical release route declarations are read-only")
    here = Path(__file__).resolve().parent
    paths = {name: here / name for name in TOOLS}
    if not paths["proxy_config.py"].is_file():
        paths["proxy_config.py"] = here.parent / "deploy/proxy_config.py"
    if route.get("helper") != str(Path(__file__).resolve()):
        raise ValueError("Running release route helper differs from its approval")
    def tools_unchanged():
        for name, path in paths.items():
            if hashlib.sha256(read_input(path)).hexdigest() != route["tools"][name]:
                raise ValueError("Frozen release route tool changed: " + name)
    tools_unchanged()
    sys.path.insert(0, str(here))
    sys.path.insert(0, str(paths["proxy_config.py"].parent))
    from types import SimpleNamespace
    from release_protocol import approved_release, validated_route_update
    from public_routes import ReleaseRoutes
    from proxy_config import ConfigTransaction
    if not unapproved_preview:
        approved_release(seal, approval, transaction)
    if "publication" not in seal or "metadataRoute" in seal:
        raise ValueError("Historical release route declarations are read-only")
    net = SimpleNamespace(channel=seal["channel"], manifest_url=seal["url"], directory=seal["directory"])
    if "downloadProtocol" in seal:
        net.public_root = seal["publicRoot"]  # Remote execution uses the reviewed root, not its shell environment.
    validated_route_update(net, seal, configured={"helper": str(Path(__file__).resolve()),
                                                "configSha256": route["configSha256"]})
    policy = ReleaseRoutes(seal, seal["publication"])
    if "migration" in seal:
        from public_migration import validate_plan
        validate_plan(seal)
    frozen = json.dumps([seal, approval], sort_keys=True)
    def guard():
        tools_unchanged()
        if json.dumps([seal, approval], sort_keys=True) != frozen:
            raise ValueError("Release route input changed during validation")
        if not unapproved_preview:
            approved_release(seal, approval, transaction)
        if "migration" in seal:
            from public_migration import verify_runtime
            verify_runtime(seal)
    return net, policy, ConfigTransaction, guard


def response(result, seal, transaction, paths):
    return dict(result, channel=seal["channel"], version=seal["version"], transaction=transaction,
                manifestSha256=seal["manifest"], paths=paths)


def preflight_routes(seal, approval, transaction, evidence, *, backend=None, initialize=False, preview=False):
    """Read-only readiness check; apply must still verify the uploaded artifact bytes."""
    net, policy, transaction_type, guard = review(seal, approval, transaction, unapproved_preview=preview)
    if "downloadProtocol" in seal:
        from public_projection import initialize_projection
        input_guard = guard
        def guard():
            input_guard()
            initialize_projection(seal, CONFIG, validate_only=True)
        guard()
    result = transaction_type(CONFIG, LOCK, backend).run(
        seal["routeUpdate"]["configSha256"], policy.render, policy.verify, evidence,
        validate_only=True, guard=guard)
    guard()
    if initialize:
        if preview:
            raise ValueError("An unapproved preview cannot initialize a public projection")
        initialize_projection(seal, CONFIG)
        if "migration" in seal:
            from public_migration import materialize
            materialize(seal)
        result = transaction_type(CONFIG, LOCK, backend).run(
            seal["routeUpdate"]["configSha256"], policy.render, policy.verify, evidence, guard=guard)
    return response(result, seal, transaction, policy.paths)


def apply_routes(seal_path, approval_path, manifest_path, directory, transaction, evidence,
                 *, validate_only=False, backend=None):
    fixed = {Path(path): read_input(path) for path in (seal_path, approval_path, manifest_path)}
    seal = json.loads(fixed[Path(seal_path)])
    approval = json.loads(fixed[Path(approval_path)])
    net, policy, transaction_type, programs_unchanged = review(seal, approval, transaction)
    from release_protocol import parse_android_update_manifest, validated_publication
    directory = Path(directory).absolute()
    expected_directory = seal["directory"]
    if "downloadProtocol" in seal:
        from public_projection import declaration, initialize_projection
        expected_directory = declaration(seal)[2]
        initialize_projection(seal, CONFIG, validate_only=True)
    if str(directory) != expected_directory or directory.resolve() != directory or not directory.is_dir():
        raise ValueError("Release artifact directory differs from its approval")
    raw = fixed[Path(manifest_path)]
    manifest = parse_android_update_manifest(raw)
    if (hashlib.sha256(raw).hexdigest() != seal["manifest"] or manifest["versionName"] != seal["version"]
            or manifest["versionCode"] != seal["code"] or manifest["sha256"] != seal["android"]):
        raise ValueError("Release manifest differs from its seal")
    publication = validated_publication(net, directory, raw, manifest, seal)
    def guard():
        programs_unchanged()
        if "downloadProtocol" in seal:
            initialize_projection(seal, CONFIG, validate_only=True)
        if any(read_input(path) != content for path, content in fixed.items()):
            raise ValueError("Release route input changed during validation")
        validated_publication(net, directory, raw, manifest, seal)
    result = transaction_type(CONFIG, LOCK, backend).run(
        seal["routeUpdate"]["configSha256"], policy.render, policy.verify, evidence,
        validate_only=validate_only, guard=guard)
    return response(result, seal, transaction, policy.paths)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seal", type=Path)
    parser.add_argument("--approval", type=Path)
    parser.add_argument("--manifest", type=Path)
    parser.add_argument("--directory", type=Path)
    parser.add_argument("--transaction")
    parser.add_argument("--evidence", required=True, type=Path)
    parser.add_argument("--validate-only", action="store_true")
    parser.add_argument("--preflight", action="store_true", help="Validate the original approved request; never reload")
    parser.add_argument("--preview", action="store_true", help="Read-only sealed plan preview before approval")
    parser.add_argument("--initialize", action="store_true", help="Initialize only the approved empty public projection")
    args = parser.parse_args()
    os.umask(0o077)
    if not args.preview and not args.transaction:
        parser.error("An approved operation requires its original transaction")
    if sum((args.preflight, args.preview, args.initialize)) > 1:
        parser.error("Choose one preflight operation")
    if args.preflight or args.preview or args.initialize:
        if any((args.seal, args.approval, args.manifest, args.directory, args.validate_only)):
            parser.error("Preflight accepts only the original sealed request on stdin")
        raw = sys.stdin.buffer.read(16 * 1024 * 1024 + 1)
        if len(raw) > 16 * 1024 * 1024:
            parser.error("Preflight request is too large")
        request = json.loads(raw)
        if args.preview:
            result = preflight_routes(request, None, None, args.evidence, preview=True)
            print(json.dumps(result, sort_keys=True))
            return
        if not isinstance(request, dict) or request.keys() != {"seal", "approval"}:
            parser.error("Expected the original seal and approval")
        result = preflight_routes(request["seal"], request["approval"], args.transaction, args.evidence,
                                  initialize=args.initialize)
    else:
        if not all((args.seal, args.approval, args.manifest, args.directory)):
            parser.error("Apply requires the actual sealed files")
        result = apply_routes(args.seal, args.approval, args.manifest, args.directory, args.transaction,
                              args.evidence, validate_only=args.validate_only)
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
