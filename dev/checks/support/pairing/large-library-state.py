"""Read only the six synthetic fixture cards, transfer progress, and sequence receipts."""
import json
from pathlib import Path
import sqlite3
import sys

db_file = Path(sys.argv[1]).resolve(strict=True)
snapshot = sys.argv[2:] == ["--snapshot"]
assert db_file.name == "personal.sqlite3"
if snapshot:
    assert db_file.parent.name.startswith("phone-db-") and db_file.parent.parent.name.startswith("reduction-sync-test-")
else:
    assert db_file.parent.name == "data" and db_file.parent.parent.name.startswith(("reduction-sync-test-", "reduction-dot-test-"))
with sqlite3.connect(db_file.as_uri() + ("?mode=rw" if snapshot else "?mode=ro"), uri=True, timeout=10) as db:
    rows = db.execute("""SELECT c.title,c.id,a.id,a.filename,a.hash,o.size FROM card_names c
        JOIN attachments a ON a.owner_kind='card' AND a.owner_id=c.id
        JOIN originals o ON o.hash=a.hash WHERE c.title LIKE 'large-transfer-%' ORDER BY c.title""")
    cards = [dict(title=r[0], card=r[1], attachment=r[2], file=r[3], hash=r[4], bytes=r[5]) for r in rows]
    receipts = dict(db.execute("""SELECT id,body FROM content_parts WHERE kind='device'
        AND id IN ('sync.received','sync.ack') AND part=0"""))
    staged = dict(db.execute("""SELECT scope,sum(next) FROM transfer_objects
        WHERE next>0 GROUP BY scope"""))
print(json.dumps(dict(cards=cards,receipts=receipts,staged=staged)))
