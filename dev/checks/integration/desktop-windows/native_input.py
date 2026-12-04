"""Read the internal release producer's authenticated source inventory without requiring a Git checkout."""
import hashlib
import json
from pathlib import Path, PurePosixPath
import tarfile


def archive_identity(checkpoint, root, build_inputs, sha):
    from sys import path as search_path
    checkpoint = Path(checkpoint).resolve(strict=True)
    header = checkpoint / "stage.json" if checkpoint.is_dir() else checkpoint
    stage = json.loads(header.read_bytes())
    tar = header.parent / "source.tar"
    if sha(tar) != stage.get("sourceTarSha256"):
        raise ValueError("Source archive differs from the release checkpoint")

    records = {}
    with tarfile.open(tar, "r:*") as archive:
        for entry in archive:
            rel = PurePosixPath(entry.name)
            if (not entry.isfile() or entry.name != rel.as_posix() or rel.is_absolute() or
                    ".." in rel.parts or ":" in entry.name or "\\" in entry.name or entry.name in records):
                raise ValueError(f"Invalid source archive entry: {entry.name}")
            with archive.extractfile(entry) as source:
                h = hashlib.sha256()
                for block in iter(lambda: source.read(1024 * 1024), b""):
                    h.update(block)
            candidate_file = root.joinpath(*rel.parts)
            if not candidate_file.resolve().is_relative_to(root) or sha(candidate_file) != h.hexdigest():
                raise ValueError(f"Extracted source differs from the checkpoint: {entry.name}")
            records[entry.name] = [h.hexdigest(), entry.mode]
    encoded = json.dumps(records, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
    candidate = hashlib.sha256(encoded).hexdigest()
    if not records or candidate != stage.get("candidate"):
        raise ValueError("Internal candidate does not match the source archive inventory")
    inventory = header.parent / "inputs.json"
    if inventory.exists() and json.loads(inventory.read_bytes()) != records:
        raise ValueError("Internal inputs.json differs from the archived inventory")

    # Internal builds may restore ignored speech models from their pinned release recipe.
    # Only the official materializer's known outputs can be absent from the source archive.
    generated = sorted(set(build_inputs) - records.keys())
    if generated:
        producer = root / "dev/release"
        if "dev/release/source_archive.py" not in records:
            raise ValueError("Missing archived release source inventory definition")
        search_path.insert(0, str(producer))
        try:
            from source_archive import MODEL_INPUTS
        finally:
            search_path.pop(0)
        unknown = set(generated) - MODEL_INPUTS
        if unknown:
            raise ValueError(f"Unsealed build/test source outside the archive: {sorted(unknown)}")
    git = stage.get("sourceGit")
    if git is not None:
        if (not isinstance(git, dict) or not isinstance(git.get("dirty"), bool) or
                not isinstance(git.get("commit"), str) or len(git["commit"]) not in (40, 64) or
                any(c not in "0123456789abcdef" for c in git["commit"])):
            raise ValueError("Invalid Git provenance in the source receipt")
    return git, {"kind": "internal-source-archive", "candidate": candidate, "sourceTarSha256": sha(tar),
                 "branch": stage.get("branch"), "materializedInputs": {k: build_inputs[k] for k in generated}}
