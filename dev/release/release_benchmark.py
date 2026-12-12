"""Private release benchmark. Builds in an isolated state; never publishes or installs."""
import argparse, hashlib, json, os, sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from internal_build import build_internal
from release_timing import Timing, TimingError

FULL_MEASUREMENT_PHASES = ("source.archive", "source.unpack", "source.materialize", "gradle",
                           "android.desktop.verify", "frontend.verify", "windows.build")

def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()

def canonical(path):
    return Path(os.path.realpath(path)).resolve()

def overlaps(left, right):
    return left == right or left in right.parents or right in left.parents

def validate_isolation(repo, state, evidence):
    live = canonical(Path.home() / ".local/state/reduction/channels")
    repo, state, evidence = canonical(repo), canonical(state), canonical(evidence)
    if overlaps(state, live) or overlaps(state, repo):
        raise TimingError("state overlaps the active release state or repository")
    if overlaps(evidence, live) or overlaps(evidence, repo) or overlaps(evidence, state):
        raise TimingError("evidence overlaps live state, repository, or benchmark state")
    if evidence.exists():
        raise TimingError("evidence directory already exists")
    return repo, state, evidence

def run_benchmark(repo, state, evidence, *, builder=build_internal, allow_cache_hit=False, expected_candidate=None):
    repo, state, evidence = validate_isolation(repo, state, evidence)
    recipe = hashlib.sha256(json.dumps({
        "benchmark": digest(__file__),
        "internal_build": digest(Path(__file__).with_name("internal_build.py")),
        "timing": digest(Path(__file__).with_name("release_timing.py")),
    }, sort_keys=True).encode()).hexdigest()
    timing = Timing(evidence, recipe=recipe)
    outcome, error, status = None, None, "failed"
    try:
        with timing.phase("internal", parent=None):
            outcome = builder(repo, state, timing)
        candidate = outcome.get("candidate") if isinstance(outcome, dict) else None
        source = outcome.get("sourceVersion") if isinstance(outcome, dict) else None
        executed = [row["name"] for row in timing.phases if row["name"] != "internal"]
        cache_hit = not executed
        missing = [name for name in FULL_MEASUREMENT_PHASES if name not in executed]
        if expected_candidate and candidate != expected_candidate:
            raise TimingError("benchmark returned a different candidate")
        timing.candidate, timing.source = candidate, source
        if not isinstance(outcome, dict) or ("status" in outcome and outcome.get("status") != "passed"):
            status = "failed"
        elif cache_hit:
            status = "passed" if allow_cache_hit else "cache-hit"
        elif missing:
            status = "incomplete"
        else:
            status = "passed"
    except BaseException as failure:
        error = type(failure).__name__ + ": " + str(failure)
        status = "failed"
    finally:
        try:
            executed = [row["name"] for row in timing.phases if row["name"] != "internal"]
            missing = [name for name in FULL_MEASUREMENT_PHASES if name not in executed]
            receipt = timing.seal(required=["internal"], status=status,
                                  identity={"candidate": timing.candidate, "source": timing.source,
                                            "recipe": recipe, "cacheHit": not executed,
                                            "executedPhases": executed, "missingPhases": missing,
                                            "validForFullRebuild": status == "passed" and bool(executed)
                                            and not missing})
        finally:
            timing.close()
    if error:
        raise TimingError(error)
    return receipt

def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--candidate")
    parser.add_argument("--allow-cache-hit", action="store_true")
    args = parser.parse_args(argv)
    try:
        receipt = run_benchmark(args.repo, args.state, args.evidence,
                                allow_cache_hit=args.allow_cache_hit,
                                expected_candidate=args.candidate)
    except TimingError as error:
        print(json.dumps({"status": "failed", "error": str(error)}))
        return 1
    print(json.dumps({"status": receipt["status"], "runId": receipt["runId"],
                      "cacheHit": receipt["identity"]["cacheHit"], "evidence": str(args.evidence)}))
    return 0 if receipt["status"] == "passed" else 3

if __name__ == "__main__":
    sys.exit(main())
