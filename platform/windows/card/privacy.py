"""Local CARD projection. The writer explicitly chooses separate public and author-only files."""
import argparse
import html
import json
import os
import runpy
from pathlib import Path

_privacy = runpy.run_path(str(Path(__file__).resolve().with_name("card_privacy.py")))
inspect_public_source, source_slice = _privacy["inspect_public_source"], _privacy["source_slice"]


def project(source, format="html"):
    result = inspect_public_source(source, format)
    audit = []
    through = -1
    for span in result["ranges"]:
        if span["start"] < through:
            continue
        audit.append(dict(line=source_slice(source, 0, span["start"]).count("\n") + 1,
                          original=html.unescape(source_slice(source, span["opening"], span["closing"]))))
        through = span["end"]
    return result["public"], audit


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("public", type=Path)
    parser.add_argument("audit", type=Path)
    parser.add_argument("--format", choices=("html", "markdown"), help="Defaults to the source extension")
    args = parser.parse_args()
    format = args.format or ("markdown" if args.source.suffix.lower() in (".md", ".markdown") else "html")
    public, audit = project(args.source.read_bytes().decode("utf-8"), format)
    if args.public.resolve() == args.audit.resolve() or args.public.exists() or args.audit.exists():
        parser.error("choose two different new output files")
    with open(os.open(args.audit, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf8") as stream:
        json.dump(audit, stream, ensure_ascii=False, indent=2)
    with args.public.open("x", encoding="utf8", newline="") as stream:
        stream.write(public)


if __name__ == "__main__":
    main()
