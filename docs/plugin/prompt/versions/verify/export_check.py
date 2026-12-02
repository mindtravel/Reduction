#!/usr/bin/env python3
"""Export the source-copy fixture through the same public snapshot and writers as the desktop tool.

Run from a checkout with :desktop:installDist, the CARD browser bundle and a JDK 17.
Use --output-dir to choose where to keep the samples. No live server or clipboard is used.
"""
import argparse
import hashlib
import html
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[5]
SOURCE = (
    'function main() {\n'
    '\tconst a = "<tag> & \'quote\' `tick`";\n'
    '\tif (a) {\n'
    '\t\treturn `line1\n'
    'line2`; // 中文与 emoji 🙂\n'
    '\t}\n'
    '}\n'
)
NOTE = "附件内容\n".encode("utf-8")
CARD = f'''<!doctype html><html><body>
<h1>源码导出检查</h1>
<p>第一段  公开 <span data-card-privacy="note">私密备注</span> 尾巴</p>
<pre data-card-source="src/demo.js" data-language="js">{html.escape(SOURCE)}</pre>
<p><a data-attachment="media:ATTACHMENT_ID">附件</a></p>
</body></html>'''

# Kotlin's public desktop test API is JVM-native. Launch this fixture in source-file mode.
HOST = r'''
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.mindtravel.reduction.desktop.CardFiles;
import com.mindtravel.reduction.desktop.DesktopCardLibrary;
import com.mindtravel.reduction.runtime.config.AppSettings;
import org.json.*;

class SourceCopyExport {
    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]);
        var cards = DesktopCardLibrary.open(work.resolve("library").toFile());
        var attachment = cards.stageAttachment("note.txt", "text/plain", Files.readAllBytes(work.resolve("note.txt")));
        String body = Files.readString(work.resolve("source.html")).replace("ATTACHMENT_ID", attachment);
        String title = "源码导出检查";
        if (!cards.save(title, body, null)) throw new IllegalStateException("Could not save fixture");
        Path exports = work.resolve("exports");
        var tool = new CardFiles(cards, exports.toFile()).tool(new AppSettings());
        var paths = new JSONObject();
        for (String format : List.of("png", "pdf", "zip")) {
            var request = new JSONObject().put("action", "export").put("format", format).put("card", title);
            String result = tool.execute(request.toString());
            Path artifact = Path.of(new JSONArray("[" + result + "]").getString(0)).toRealPath();
            if (!artifact.getParent().equals(exports.toRealPath())) throw new IllegalStateException("Unexpected export path");
            paths.put(format, artifact.toString());
        }
        Files.writeString(work.resolve("results.json"), paths.toString(), StandardCharsets.UTF_8);
    }
}
'''


def run_host(work):
    (work / "source.html").write_text(CARD, encoding="utf-8")
    (work / "note.txt").write_bytes(NOTE)
    source_file = work / "SourceCopyExport.java"
    source_file.write_text(HOST, encoding="utf-8")
    library = Path(os.environ.get("REDUCTION_TEST_LIBRARY", ROOT / "device/windows/build/install/reduction/lib")).resolve()
    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if os.environ.get("JAVA_HOME") else "java"
    env = dict(os.environ, REDUCTION_ROOT=str(ROOT), REDUCTION_CONFIG_DIR=str(work / "config"),
               REDUCTION_DATA_DIR=str(work / "data"), REDUCTION_TOOLS_DIR=str(work / "tools"))
    subprocess.run([str(java), "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Duser.home=" + str(work),
                    "-Djava.io.tmpdir=" + str(work), "-cp", str(library / "*"), str(source_file), str(work)],
                   cwd=ROOT, env=env, check=True, timeout=240)
    return {fmt: Path(name) for fmt, name in json.loads((work / "results.json").read_text()).items()}


def check_png(path):
    data = path.read_bytes()
    if not data.startswith(b"\x89PNG\r\n\x1a\n") or data[12:16] != b"IHDR":
        raise ValueError("not a PNG: " + str(path))
    width, height = struct.unpack(">II", data[16:24])
    if not width or not height:
        raise ValueError("empty PNG")
    return {"bytes": len(data), "width": width, "height": height, "signature": "PNG"}


def check_pdf(path):
    data = path.read_bytes()
    pages = len(re.findall(rb"/Type\s*/Page\b", data))
    if not data.startswith(b"%PDF-") or pages < 1:
        raise ValueError("not a paginated PDF: " + str(path))
    return {"bytes": len(data), "pages": pages, "signature": data[:8].decode("ascii")}


def check_zip(path):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        body = archive.read("card.html").decode("utf-8")
        manifest = json.loads(archive.read("manifest.json"))
        if len(manifest) != 1 or manifest[0]["name"] != "note.txt":
            raise ValueError("Unexpected original manifest")
        if archive.read(manifest[0]["path"]) != NOTE or manifest[0]["sha256"] != hashlib.sha256(NOTE).hexdigest():
            raise ValueError("Original changed in the ZIP")
    has_source = SOURCE in html.unescape(body)
    has_private = "私密备注" in body
    has_header = 'data-card-source="src/demo.js"' in body
    if not has_source or not has_header or has_private:
        raise ValueError("Exported source or public projection differs")
    return {"bytes": path.stat().st_size, "entries": names, "hasSource": has_source, "hasPrivate": has_private,
            "hasSourceHeader": has_header, "manifest": manifest}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path)
    output = parser.parse_args().output_dir
    destination = output.resolve() if output else Path(tempfile.mkdtemp(prefix="reduction-source-copy-samples-"))
    with tempfile.TemporaryDirectory(prefix="reduction-export-") as tmp:
        outputs = run_host(Path(tmp))
        checks = {"png": check_png(outputs["png"]), "pdf": check_pdf(outputs["pdf"]), "zip": check_zip(outputs["zip"])}
        destination.mkdir(parents=True, exist_ok=True)
        report = {}
        for fmt, check in checks.items():
            sample = destination / f"source-copy-{fmt}.{fmt}"
            shutil.copyfile(outputs[fmt], sample)
            report[fmt] = {"path": str(sample), "check": check}
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
