"""Python adapter to CARD's packaged HTML parser; no regex fallback or network access."""
import json
import os
from pathlib import Path
import shutil
import subprocess


def runtime_root():
    root = Path(__file__).resolve().parents[2]
    return root.parent if root.name in ("app", "device", "platform") else root


def _inspect(source, *, format="html", reject_marked=False, standalone=False):
    root = runtime_root()
    source_layout = Path(__file__).resolve().parents[2].name == "app"
    assets = (Path(os.environ.get("REDUCTION_WEB_ASSETS") or root / "build/generated/webAssets")
              if source_layout else root / "shared/web/assets")
    cli = assets / "plugins/card/privacy-cli.mjs"
    bundled = root / "node/node.exe"
    node = os.environ.get("REDUCTION_NODE") or (str(bundled) if bundled.is_file() else shutil.which("node"))
    if not node or not cli.is_file():
        raise ValueError("缺少 CARD 隐私校验运行库（Node 或 privacy-cli.mjs）")
    request = dict(source=source, format=format, rejectMarked=reject_marked, standalone=standalone)
    result = subprocess.run([node, str(cli)], input=json.dumps(request, ensure_ascii=False),
                            encoding="utf-8", capture_output=True, timeout=60)
    try:
        response = json.loads(result.stdout)
    except (ValueError, TypeError) as error:
        raise ValueError("CARD 隐私校验运行库未返回有效结果") from error
    if result.returncode or "error" in response:
        raise ValueError(response.get("error", "CARD 隐私校验失败"))
    if not isinstance(response.get("public"), str) or not isinstance(response.get("ranges"), list):
        raise ValueError("CARD 隐私校验结果无效")
    return response


def inspect_html(source):
    return _inspect(source)


def validate_html(source):
    return inspect_html(source)


def has_private_html(source):
    return inspect_html(source)["hasPrivate"]


def project_html(source, reject_marked=False):
    return _inspect(source, reject_marked=reject_marked)["public"]


def inspect_markdown(source):
    return _inspect(source, format="markdown")


def inspect_public_source(source, format="html"):
    return _inspect(source, format=format, standalone=True)


def project_markdown(source, reject_marked=False):
    return _inspect(source, format="markdown", reject_marked=reject_marked)["public"]


def source_slice(source, start, end):
    """The shared parser's offsets are UTF-16, also when Python uses Unicode code points."""
    return source.encode("utf-16-le")[start * 2:end * 2].decode("utf-16-le")
