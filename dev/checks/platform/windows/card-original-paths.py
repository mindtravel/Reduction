"""Exercise the packaged CARD worker with ordinary and long Windows attachment paths."""
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from zipfile import ZipFile


def ask(worker, action, attachments, **fields):
    request = {"action": action, "attachments": attachments, **fields}
    env = dict(os.environ)
    bundled_pandoc = worker.resolve().parents[2] / "pandoc/pandoc.exe"
    if bundled_pandoc.is_file():
        env["REDUCTION_CARD_PANDOC"] = str(bundled_pandoc)
    return subprocess.run([sys.executable, "-I", "-B", "-X", "utf8", str(worker)],
                          input=json.dumps(request), capture_output=True, encoding="utf-8", env=env, timeout=30)


def check(worker, root):
    # Keep extended paths for fixture creation and cleanup only. The worker receives normal paths.
    full = str(root.resolve())
    parent = ("\\\\?\\UNC\\" + full[2:] if full.startswith("\\\\") else "\\\\?\\" + full) if os.name == "nt" else full
    with TemporaryDirectory(prefix="original-paths-", dir=parent) as owned:
        check_originals(worker, root / Path(owned).name, Path(owned))


def check_originals(worker, root, owned):
    nested = root
    while len(str(nested / "original.txt")) < 280:
        nested /= "materialized-originals"
    items = []
    for folder, label in ((root, "first"), (nested, "second")):
        path = folder / "original.txt"
        setup = owned / path.relative_to(root)
        setup.parent.mkdir(parents=True, exist_ok=True)
        setup.write_bytes(label.encode())
        items.append({"path": str(path), "metadata": {"id": label, "name": path.name}})

    for item in items:
        key = item["metadata"]["id"]
        result = ask(worker, "read", items, id=key)
        assert result.returncode == 0 and json.loads(result.stdout) == key, result.stderr
    for invalid in ([items[0], items[0]], [{**items[1], "path": str(nested / "absent.txt")}]):
        result = ask(worker, "list", invalid)
        assert result.returncode != 0 and "附件缺失或重复" in result.stderr, result.stderr
    print("PASS CARD reads both originals with the same basename by ID and rejects missing files and duplicate IDs")

    csv = root / "data.csv"
    csv_setup = owned / "data.csv"
    csv_setup.write_bytes('编号,备注,空\r\n001,"第一行\r\n第二行 ""引号""",\r\n'.encode("utf-8-sig"))
    csv_item = {"path": str(csv), "metadata": {"id": "csv-bom", "name": csv.name}}
    result = ask(worker, "read", [csv_item], id="csv-bom")
    assert result.returncode == 0, result.stderr
    assert json.loads(result.stdout) == [["编号", "备注", "空"], ["001", '第一行\r\n第二行 "引号"', ""]], result.stdout
    print("PASS CARD CSV reader preserves BOM-free headers, leading zeros, quoted CRLF, quotes and empty columns")

    document = root / "sample.docx"
    with ZipFile(owned / "sample.docx", "w") as archive:
        archive.writestr("[Content_Types].xml", '<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
        archive.writestr("_rels/.rels", '<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="document" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
        archive.writestr("word/document.xml", '<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>DOCX_READER_SENTINEL 第一段</w:t></w:r></w:p></w:body></w:document>')
    result = ask(worker, "read", [{"path":str(document),"metadata":{"id":"docx","name":document.name}}], id="docx")
    assert result.returncode == 0 and "DOCX_READER_SENTINEL 第一段" in json.loads(result.stdout), result.stdout + result.stderr
    print("PASS CARD reads a generated DOCX through the packaged document converter")

    rejected = root / "must-not-export"
    result = ask(worker, "export", [{**csv_item, "path":str(root / "missing.csv")}],
                 format="html", name="missing", exports=str(rejected), text="<html><body>public</body></html>")
    assert result.returncode != 0 and "附件缺失或重复" in result.stderr and not (owned / rejected.relative_to(root)).exists(), result.stderr
    result = ask(worker, "export", [], format="html", name="private", exports=str(rejected),
                 text="<html><body><card-private><p>PRIVATE_READER_SENTINEL</p></card-private></body></html>")
    assert result.returncode != 0 and "隐私标记" in result.stderr and not (owned / rejected.relative_to(root)).exists(), result.stderr
    print("PASS CARD export refuses missing originals and unprojected privacy before creating output files")


if __name__ == "__main__":
    check(Path(sys.argv[1]), Path(sys.argv[2]))
