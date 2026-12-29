# Usage counter (Google Cloud)

Set a budget alert first. From this folder:

    gcloud firestore databases create --location=us-central1
    gcloud run deploy reelgrab-stats --source . --function app --base-image python312 \
      --region us-central1 --allow-unauthenticated --max-instances 1 \
      --set-env-vars STATS_KEY=CHOOSE_A_LONG_SECRET

Paste the service URL into `PING_URL` in `src/Analytics.kt`. Read your numbers with:

    curl -H "X-Key: CHOOSE_A_LONG_SECRET" SERVICE_URL

Numbers are approximate: anyone can send fake pings. Cloud Run request logs include IP addresses.
