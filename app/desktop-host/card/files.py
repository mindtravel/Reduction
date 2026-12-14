"""Desktop CARD worker. The host resolves card identities and authorizes input paths."""
import base64
import csv
import hashlib
import io
import json
import mimetypes
import os
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path
from urllib.parse import quote, unquote, urlparse
from zipfile import ZipFile
from xml.etree import ElementTree as ET

# Python -I deliberately excludes the script directory from sys.path. Load only
# the named sibling from this verified worker bundle, never from the working directory.
_privacy = runpy.run_path(str(Path(__file__).resolve().with_name("card_privacy.py")))
has_private_html = _privacy["has_private_html"]
web_assets = _privacy["web_assets"]


def export_routes():
    root = Path(__file__).resolve().parents[2]
    source_layout = root.name == "app"
    if root.name in ("app", "device", "platform"):
        root = root.parent
    catalog = root / ("plugin/standard/cards/format/resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json"
                      if source_layout else "card/export-routes.json")
    rows = json.loads(catalog.read_text(encoding="utf-8"))["formats"]
    return {row["id"]: row for row in rows if "windows" in row["hosts"]}


def dump(value):
    return json.dumps(value, ensure_ascii=False)


def run(args, **kw):
    result = subprocess.run(args, capture_output=True, timeout=120, **kw)
    if result.returncode:
        raise ValueError(result.stderr.decode(errors="replace")[-1000:] or "转换失败")
    return result.stdout


def slide_export_runtime():
    module = web_assets() / "js/features/cards/slide-editing.js"
    bundled = Path(__file__).resolve().parents[2] / "node/node.exe"
    node = os.environ.get("REDUCTION_NODE") or (str(bundled) if bundled.is_file() else shutil.which("node"))
    if not node or not module.is_file():
        raise ValueError("缺少演示导出运行库（Node 或 slide-editing.js）")
    return node, module.as_uri()


def apply_slide_changes(html, changes):
    node, module = slide_export_runtime()
    script = ("import {readFileSync} from 'node:fs';"
              "import {applySlideChanges} from " + json.dumps(module) + ";"
              "const request = JSON.parse(readFileSync(0, 'utf8'));"
              "process.stdout.write(applySlideChanges(request.html, request.changes));")
    return run([node, "--input-type=module", "-e", script],
               input=dump({"html": html, "changes": changes}).encode()).decode()


def text_decode(data):
    if data.startswith((b"\xfe\xff", b"\xff\xfe")):
        return data.decode("utf-16")
    for encoding in ("utf-8-sig", "gb18030"):
        try:
            return data.decode(encoding)
        except UnicodeError:
            pass
    raise ValueError("无法确定文本编码，原件已保留")


def original_path(value):
    """Use the host's materialized file, including on Windows with legacy path limits."""
    path = Path(value)
    if os.name != "nt" or not path.is_absolute():
        return path
    name = os.path.normpath(path)
    # MAX_PATH includes the terminator and is counted in UTF-16 code units.
    if name.startswith(("\\\\?\\", "\\\\.\\")) or len(name.encode("utf-16-le", "surrogatepass")) < 260 * 2:
        return path
    if name.startswith("\\\\"):
        name = "UNC\\" + name[2:]
    return Path("\\\\?\\" + name)


def info(path, name, identity):
    path = original_path(path)
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return dict(id=identity, name=name, size=path.stat().st_size, sha256=digest,
                type=mimetypes.guess_type(name)[0] or "application/octet-stream")


def inventory(req):
    files = {}
    for item in req["attachments"]:
        meta = item["metadata"]
        path = original_path(item["path"])
        key = meta["id"]
        if key in files or not path.is_file():
            raise ValueError("附件缺失或重复：" + meta["name"])
        files[key] = (path, meta)
    return files


def reader_directory():
    explicit = os.environ.get("REDUCTION_CARD_READERS_DIR")
    if explicit:
        return Path(explicit)
    tools = os.environ.get("REDUCTION_TOOLS_DIR")
    installed = (Path(tools) if tools else Path.home() / ".local/lib/reduction") / "card-readers"
    if tools or installed.exists():
        return installed
    # A previous installer put these packages alongside this profile's data.
    data = os.environ.get("REDUCTION_DATA_DIR")
    previous = (Path(data) if data else Path.home() / ".local/share/reduction") / "card-readers"
    return previous if previous.is_dir() else installed


def legacy_document(path):
    prefix = reader_directory()
    command = ["bwrap", "--unshare-all", "--die-with-parent", "--ro-bind", "/usr", "/usr",
               "--symlink", "usr/lib", "/lib", "--symlink", "usr/lib64", "/lib64",
               "--ro-bind", "/etc", "/etc", "--dev", "/dev", "--tmpfs", "/tmp",
               "--tmpfs", "/usr/share", "--ro-bind", str(prefix / "usr/share/catdoc"), "/usr/share/catdoc",
               "--ro-bind", str(prefix / "usr/bin/catdoc"), "/catdoc",
               "--ro-bind", str(path.resolve()), "/input.doc", "/catdoc", "-w", "-d", "utf-8", "/input.doc"]
    return run(command).decode()


def spreadsheet(path):
    import posixpath
    with ZipFile(path) as archive:
        def xml(name):
            return ET.fromstring(archive.read(name))
        shared = []
        if "xl/sharedStrings.xml" in archive.namelist():
            shared = ["".join(n.text or "" for n in item.iterfind(".//{*}t"))
                      for item in xml("xl/sharedStrings.xml")]
        targets = {r.get("Id"): r.get("Target") for r in xml("xl/_rels/workbook.xml.rels")}
        sheets = []
        for sheet in xml("xl/workbook.xml").findall(".//{*}sheet"):
            rid = next(v for k, v in sheet.attrib.items() if k.endswith("}id"))
            location = posixpath.normpath(posixpath.join("xl", targets[rid])).lstrip("/")
            rows = []
            for row in xml(location).iterfind(".//{*}row"):
                cells = {}
                for cell in row.findall("{*}c"):
                    value = cell.findtext("{*}v", "")
                    if cell.get("t") == "inlineStr":
                        value = "".join(n.text or "" for n in cell.iterfind(".//{*}t"))
                    elif cell.get("t") == "s":
                        value = shared[int(value)]
                    cells[cell.get("r")] = value
                rows.append(cells)
            sheets.append({"sheet": sheet.get("name"), "rows": rows})
        return sheets


def read_file(path, meta):
    ext = Path(meta["name"]).suffix.lower().lstrip(".")
    if ext == "doc":
        return legacy_document(path)
    if ext == "xls":
        sys.path.insert(0, str(reader_directory() / "usr/lib/python3/dist-packages"))
        import xlrd
        with xlrd.open_workbook(path, on_demand=True) as book:
            return [{"sheet": sheet.name, "rows": [sheet.row_values(i) for i in range(sheet.nrows)]}
                    for sheet in book.sheets()]
    if ext == "xlsx":
        return spreadsheet(path)
    if ext == "docx":
        return run([os.environ.get("REDUCTION_CARD_PANDOC", "pandoc"), "-f", "docx", "-t", "gfm", str(path)]).decode()
    if ext in ("csv", "tsv"):
        content = text_decode(path.read_bytes())
        delimiter = "\t" if ext == "tsv" else ","
        try:
            delimiter = csv.Sniffer().sniff(content[:8192], delimiters=",;\t").delimiter
        except csv.Error:
            pass
        return list(csv.reader(io.StringIO(content, newline=""), delimiter=delimiter))
    if ext == "pdf":
        import pymupdf as fitz
        with fitz.open(path) as document:
            if document.needs_pass:
                raise ValueError("PDF 受密码保护")
            return [{"page": i + 1, "text": p.get_text()} for i, p in enumerate(document)]
    if ext in ("md", "markdown", "txt", "html", "htm", "json", "xml", "log", "yaml", "yml"):
        return text_decode(path.read_bytes())
    return {"original": meta, "status": "保留原件"}


def rewrite_pdf_links(path, relative_paths):
    """Make attachment annotations use the same relative paths as the packaged originals.

    The renderer already writes archive-relative hrefs, but Chromium resolves them against
    the staging page before writing the PDF. Rewrite only annotations that point at one of
    the known archive entries, leaving external links untouched.
    """
    targets = [item for item in relative_paths if item]
    if not targets:
        return
    path = Path(path)
    import pymupdf as fitz
    document = fitz.open(path)
    replacements = []
    for page in document:
        for link in page.get_links():
            destination = link.get("uri") or link.get("file")
            if not destination:
                continue
            parsed = urlparse(destination)
            candidate = unquote(parsed.path if parsed.scheme else destination).replace("\\", "/")
            match = next((target for target in targets
                          if candidate == target or candidate.endswith("/" + target)), None)
            if match:
                replacements.append((page, link, match))
    if not replacements:
        document.close()
        return
    for page, link, target in replacements:
        page.delete_link(link)
        page.insert_link({"kind": fitz.LINK_URI, "from": link["from"], "uri": quote(target, safe="/")})
    temporary = path.with_name(path.name + ".links")
    try:
        document.save(str(temporary), garbage=3, deflate=True)
    finally:
        document.close()
    os.replace(temporary, path)


def export(req, files, route):
    fmt = req["format"]
    body = req["text"]
    if not (req["action"] == "preview" and req.get("author") is True):
        if has_private_html(body):
            raise ValueError("公开导出必须先由宿主处理隐私标记")
    exports = Path(req["exports"])
    exports.mkdir(parents=True, exist_ok=True)
    title = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", req["name"])[:100] or "card"
    with tempfile.TemporaryDirectory(dir=exports, prefix=".partial-") as tmp:
        dest = Path(tmp)
        is_html = bool(re.match(r"\s*(?:<!doctype\s+html|<html\b)", body, re.I))
        if not is_html:
            raise ValueError("导出需要 CARD 文档")
        if route["pipeline"] == "markdown":
            to_markdown = runpy.run_path(str(Path(__file__).resolve().with_name("markdown_export.py")))["convert"]
            artifact = dest / "output.md"
            assets = {asset["id"]: asset for asset in req["markdownAssets"]}
            artifact.write_bytes(to_markdown(body, assets, run))
        elif route["pipeline"] == "html":
            slide = req.get("slide") or {}
            key = slide.get("id")
            if key not in files:
                raise ValueError("缺少演示附件")
            source = text_decode(files[key][0].read_bytes())
            rewritten = apply_slide_changes(source, slide.get("changes", []))
            artifact = dest / "output.html"
            artifact.write_text(rewritten, encoding="utf-8")
        else:
            task = {"name": req["name"], "html": body, "files": {k: [str(p), m] for k, (p, m) in files.items()},
                    "dir": tmp, "format": fmt, "pipeline": route["pipeline"], "view": route["view"],
                    "modules": req["modules"]}
            run([os.environ.get("REDUCTION_NODE", "node"), str(Path(__file__).with_name("render") / "export.mjs")], input=dump(task).encode())
            artifact = dest / ("output." + fmt)
            if route["mime"].startswith("image/") and not artifact.exists():
                from PIL import Image
                parts = sorted(dest.glob("part-*.png"))
                if not parts:
                    raise ValueError("渲染器没有生成 PNG")
                sizes = []
                for part in parts:
                    with Image.open(part) as tile:
                        sizes.append(tile.size)
                width = sizes[0][0]
                if any(w != width for w, h in sizes):
                    raise ValueError("分段图片宽度不一致")
                with Image.new("RGB", (width, sum(h for w, h in sizes))) as joined:
                    y = 0
                    for part in parts:
                        with Image.open(part) as tile:
                            joined.paste(tile, (0, y))
                            y += tile.height
                    if fmt == "jpg":
                        joined.save(artifact, quality=96, subsampling=0)
                    else:
                        joined.save(artifact)
        if fmt == "pdf":
            rewrite_pdf_links(artifact, [meta.get("archive") for _, meta in files.values()])
        final = exports / (title + "-" + uuid.uuid4().hex[:12] + artifact.suffix)
        artifact.rename(final)
        return str(final)


def main(req):
    if req["action"] in ("export", "preview"):
        route = export_routes().get(req["format"])
        if not route or route["pipeline"] not in ("visual", "markdown", "html"):
            raise ValueError("没有对应的桌面渲染器：" + str(req["format"]))
        if any(key in req and req[key] != route.get(key) for key in ("pipeline", "view")):
            raise ValueError("导出路由与格式不匹配")
        return export(req, inventory(req) if route["pipeline"] in ("visual", "html") else {}, route)
    files = inventory(req)
    if req["action"] == "list":
        return [meta for _, meta in files.values()]
    if req["action"] == "read":
        if req["id"] not in files:
            raise ValueError("卡片没有这个附件")
        return read_file(*files[req["id"]])
    raise ValueError("未知操作")


if __name__ == "__main__":
    try:
        print(dump(main(json.load(sys.stdin))))
    except Exception as error:
        sys.exit(str(error))
