# Usage counter (Google Cloud Starter Tier)

Uses a named free-tier Firestore Enterprise database (`reelgrab-stats-db`, with client rules set to deny all reads/writes) and a Cloud Run service deployed with `--no-build` and `--max=1`.

`GET` requests require the private `X-Key` header. Cloud Run stores only the SHA-256 hash (`STATS_KEY_HASH`) instead of the plaintext key, and returns:

```json
{"installs": 0, "active_1d": 0, "active_30d": 0, "opens": 0}
```

Read your numbers with:

```sh
curl -H "X-Key: YOUR_STATS_KEY" SERVICE_URL
```

Numbers are approximate (anyone can send fake pings). Cloud Run request logs record IP addresses.
