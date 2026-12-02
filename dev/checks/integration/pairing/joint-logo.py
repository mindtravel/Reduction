"""Compare real phone and desktop logo crops and export a joint design review image."""
import json
import os
import sys
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFont, ImageStat


def read_samples(directory):
    report = json.loads((directory / "report.json").read_text(encoding="utf-8-sig"))
    if report["status"] != "passed":
        raise ValueError(f"Missing successful screenshot run in {directory}")
    return {row["label"]: row for row in report["samples"]}


def image_for(directory, row, key):
    name = row[key]
    if Path(name).name != name:
        raise ValueError("Unexpected image filename")
    with Image.open(directory / name) as source:
        source = source.convert("RGBA")
        result = Image.new("RGB", source.size, "#f4f5f7")
        result.paste(source, mask=source.getchannel("A"))
        return result.resize((128, 128), Image.Resampling.LANCZOS)


def difference(left, right):
    return sum(ImageStat.Stat(ImageChops.difference(left, right)).mean) / 3


def main(android, windows, dest):
    phone_rows, desktop_rows = read_samples(android), read_samples(windows)
    order = {"paper": ("handwritten_letter", "手写信笺"), "white_minimal": ("white_minimal", "白色主题"), "black_minimal": ("black_minimal", "黑色主题")}
    sheet = Image.new("RGB", (820, 545), "#f4f5f7")
    draw = ImageDraw.Draw(sheet)
    font_path = Path(os.environ["WINDIR"]) / "Fonts" / "msyh.ttc"
    if font_path.is_file():
        font = ImageFont.truetype(str(font_path), 21)
        headings = ["手机左上角", "电脑左上角", "手机图标", "手机桌宠"]
    else:
        font = ImageFont.load_default(size=18)
        headings = ["Phone header", "PC header", "App icon", "Floating pet"]
    for column, heading in enumerate(headings):
        draw.text((155 + column * 165, 32), heading, font=font, fill="#252831")
    phone, desktop = {}, {}
    for i, (label, (skin, title)) in enumerate(order.items()):
        mobile, pc = phone_rows[label], desktop_rows[label]
        if mobile["skin"] != skin or pc["skin"] != skin:
            raise ValueError(f"Different selected skins in {label}")
        phone[label] = image_for(android, mobile, "logo")
        desktop[label] = image_for(windows, pc, "logo")
        y = 72 + 154 * i
        draw.text((24, y + 50), title if font_path.is_file() else skin, font=font, fill="#252831")
        marks = [phone[label], desktop[label], image_for(android, mobile, "icon"), image_for(android, mobile, "pet")]
        for column, mark in enumerate(marks):
            sheet.paste(mark, (145 + column * 165, y))
    sheet.save(dest / "joint-logo.png")
    distances = {a: {b: round(difference(phone[a], desktop[b]), 2) for b in order} for a in order}
    matched = all(min(row, key=row.get) == skin and row[skin] < min(v for k, v in row.items() if k != skin)
                  for skin, row in distances.items())
    receipt = {"status": "passed" if matched else "failed", "image": "joint-logo.png",
               "comparison": "Mean RGB distance between resized phone and Windows top-bar logo crops",
               "phoneSkinToWindowsSkin": distances}
    (dest / "report.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
    if not matched:
        raise ValueError("A phone logo more closely resembles another desktop skin; inspect joint-logo.png")


if __name__ == "__main__":
    main(*(Path(arg) for arg in sys.argv[1:]))
