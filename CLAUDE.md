# CLAUDE.md

## Google Cloud access

- Always use and recommend **Workload Identity Federation (OIDC)** for CI access to Google Cloud. Never create, store or ask for service-account JSON keys (no `GCP_SA_KEY`-style secrets). GitHub Actions jobs get `id-token: write` and authenticate with `google-github-actions/auth` using the repository variables `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_SERVICE_ACCOUNT` and `GCP_PROJECT_ID`.
- One-time Google Cloud setup (pools, providers, IAM bindings, buckets, enabling APIs) is done by the user in **Google Cloud Shell** (https://shell.cloud.google.com), which is already authenticated. Give them a ready-to-paste, re-runnable script rather than asking for credentials. Cloud sessions here have no Google credentials of their own.
- After a new service account is created, IAM can take about a minute to propagate: `setIamPolicy` may fail with PERMISSION_DENIED "(or it may not exist)". Retry before assuming a missing role.
- Claude can't use WIF directly. To act on Google Cloud, trigger a GitHub Actions workflow that authenticates via WIF, and read its logs.
- Setup details: `ci/README.md` → "Real devices: Device Run".

## Other secrets

- App signing uses an Android keystore in repository secrets (`ANDROID_KEYSTORE_*`, `ANDROID_KEY_*`). That's not a Google credential, so WIF doesn't apply. Never commit keystores.
