"""Read actual media addresses from a CARD or rendered Markdown fragment."""
from html.parser import HTMLParser
import json
import sys


class ArticleAttachments(HTMLParser):
    # The browser treats these subtrees as inert or text. Self-closing syntax on
    # a non-void HTML element does not change that element's lifetime.
    inert = {"template", "script", "style", "title", "textarea", "noscript",
             "iframe", "noembed", "noframes", "plaintext", "xmp", "select"}

    def __init__(self):
        super().__init__()
        self.ignored = []
        self.addresses = {}

    def handle_starttag(self, tag, attrs):
        if self.ignored:
            if tag == "template" and self.ignored[-1] == "template":
                self.ignored.append(tag)
            return
        if tag in self.inert:
            self.ignored.append(tag)
            return
        if tag not in {"img", "audio", "video", "source", "a"}:
            return
        # HTML keeps the first occurrence of a duplicate attribute.
        values = dict(reversed(attrs))
        address = values.get("data-asset") or values.get("data-attachment") or values.get("href" if tag == "a" else "src") or ""
        if address:
            self.addresses[address] = True

    def handle_endtag(self, tag):
        if self.ignored and tag == self.ignored[-1] and tag != "plaintext":
            self.ignored.pop()

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)


parser = ArticleAttachments()
parser.feed(sys.stdin.buffer.read().decode("utf-8"))
parser.close()
print(json.dumps(list(parser.addresses)))
