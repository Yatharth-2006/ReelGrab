import datetime as dt
import hashlib
import hmac
import os
import re

import functions_framework
from google.cloud import firestore
from google.cloud.firestore_v1.base_query import FieldFilter

db = firestore.Client(database=os.environ.get("FIRESTORE_DB", "reelgrab-stats-db"))
installs = db.collection("installs")
totals = db.collection("meta").document("totals")


def count(query):
    return int(query.count().get()[0][0].value)


def authorized(provided):
    if not provided:
        return False
    expected_hash = os.environ.get("STATS_KEY_HASH", "").strip().lower()
    if expected_hash:
        digest = hashlib.sha256(provided.encode("utf-8")).hexdigest()
        return hmac.compare_digest(digest, expected_hash)
    expected = os.environ.get("STATS_KEY", "")
    return bool(expected) and hmac.compare_digest(provided, expected)


@functions_framework.http
def app(request):
    now = dt.datetime.now(dt.timezone.utc)
    if request.method == "GET":
        if not authorized(request.headers.get("X-Key", "")):
            return "", 403

        def active(days):
            since = now - dt.timedelta(days=days)
            return count(installs.where(filter=FieldFilter("seen", ">=", since)))

        snap = totals.get()
        opens = int((snap.to_dict() or {}).get("opens", 0)) if snap.exists else 0
        return {
            "installs": count(installs),
            "active_1d": active(1),
            "active_30d": active(30),
            "opens": opens,
        }

    if request.method != "POST" or (request.content_length or 0) > 500:
        return "", 400
    data = request.get_json(silent=True)
    if not isinstance(data, dict) or not re.fullmatch(r"[0-9a-f-]{36}", str(data.get("id", ""))):
        return "", 400
    installs.document(data["id"]).set(
        {
            "seen": now,
            "v": str(data.get("v", ""))[:16],
            "sdk": str(data.get("sdk", ""))[:4],
            "opens": firestore.Increment(1),
        },
        merge=True,
    )
    totals.set({"opens": firestore.Increment(1)}, merge=True)
    return "", 204
