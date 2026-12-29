import datetime as dt
import os
import re

import functions_framework
from google.cloud import firestore
from google.cloud.firestore_v1.base_query import FieldFilter

installs = firestore.Client().collection("installs")


def count(query):
    return int(query.count().get()[0][0].value)


@functions_framework.http
def app(request):
    now = dt.datetime.now(dt.timezone.utc)
    if request.method == "GET":
        key = os.environ.get("STATS_KEY")
        if not key or request.headers.get("X-Key") != key:
            return "", 403

        def active(days):
            since = now - dt.timedelta(days=days)
            return count(installs.where(filter=FieldFilter("seen", ">=", since)))

        return {"installs": count(installs), "active_1d": active(1), "active_30d": active(30)}

    if request.method != "POST" or (request.content_length or 0) > 500:
        return "", 400
    data = request.get_json(silent=True)
    if not isinstance(data, dict) or not re.fullmatch(r"[0-9a-f-]{36}", str(data.get("id", ""))):
        return "", 400
    installs.document(data["id"]).set(
        {"seen": now, "v": str(data.get("v", ""))[:16], "sdk": str(data.get("sdk", ""))[:4]}
    )
    return "", 204
