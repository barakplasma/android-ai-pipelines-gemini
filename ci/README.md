# CI and device testing

```mermaid
flowchart LR
    PR[Push / PR] --> D[Dagger: unit tests, lint, APKs]
    D --> E[Android 16 emulator via KVM<br/>AppTest: share picker, Run, Translate, drag]
    M[Manual: Actions → Real-device tests] --> FTL[Device Run<br/>gcloud beta device-run]
    FTL --> P10[Pixel 10 frankel-36<br/>+ GenAiDeviceTest: Gemini Nano nodes]
```

## Every push / PR: Dagger + emulator

```sh
python3 -m venv .venv && . .venv/bin/activate
pip install -r ci/requirements.txt
dagger run --progress plain python ci/pipeline.py --output dist              # full: needs Linux x86_64 + KVM
dagger run --progress plain python ci/pipeline.py --output dist --build-only # unit tests, lint, APKs only
```

The container pins JDK 17, Android SDK/API 36, checksum-verified command line tools and the Gradle wrapper. The full run boots an Android 16 `google_apis_playstore` x86_64 emulator so Play services can download the unbundled OCR model, installs `ai-pipelines-debug.apk` and `ai-pipelines-androidTest.apk`, and runs AndroidJUnitRunner. `ci/instrumentation.sh` checks the runner's success summary, because adb can exit 0 when tests fail. GitHub's Ubuntu runners provide KVM; managed sandboxes usually don't, so use `--build-only` there.

Outputs: `dist/*.apk`, `dist/SHA256SUMS`, `dist/reports/`, `dist/build.log`, `dist/instrumentation.txt`, `dist/emulator.log`, `dist/logcat.txt`, and exit-code files. Reports are uploaded even on failure. Pushes to main publish a `debug-<commit>` prerelease; PRs never publish.

Emulators have no Gemini Nano: `GenAiDeviceTest` skips itself there (it counts as an assumption skip, not a pass).

GitHub Actions restores Gradle wrapper distributions and Maven dependencies into the Dagger build with `actions/cache`. The key includes the runner platform, Gradle build files, and wrapper configuration. On a new key, the pipeline exports those download directories for future jobs. Build outputs, signing files, and the Android SDK are outside this cache. Local runs continue to use the Dagger engine's Gradle cache volume.

## Real devices: Device Run (manual)

Run **Actions → Real-device tests (Device Run) → Run workflow**. It builds both APKs and runs every instrumentation test on an Android 16 emulator (`mediumphone-arm-36`, about $0.017/min) by default. Type `frankel-36` (a real Pixel 10, about $0.083/min) or any other ID into the `devices` box to use real hardware. Tick `list_only` to print every available device ID for free. Neither the emulator nor Google's Pixel 10 has Gemini Nano, so `GenAiDeviceTest` skips on both; the job passes with a warning, and those nodes can only be tested on your own supported phone using Google's Developer Device Platform (`gcloud beta device-run`, Preview; the successor to `gcloud firebase test`, see the [migration guide](https://docs.cloud.google.com/developer-device-platform/migrate/migration-skill.md.txt)). It is billed to your GCP project. Results land in `gs://<PROJECT_ID>-devicerun/automation/sessions/<session>/`.

One-time setup. Auth uses **Workload Identity Federation (OIDC)**: GitHub never stores a Google key. Each run gets a short-lived GitHub OIDC token, Google exchanges it for temporary credentials of one service account, and only this repository may do that.

```sh
PROJECT_ID=your-project
PROJECT_NUMBER=$(gcloud projects describe "$PROJECT_ID" --format='value(projectNumber)')
REPO=barakplasma/android-ai-pipelines

gcloud iam workload-identity-pools create github --project="$PROJECT_ID" --location=global --display-name="GitHub Actions"
gcloud iam workload-identity-pools providers create-oidc notification-translation --project="$PROJECT_ID" \
  --location=global --workload-identity-pool=github --issuer-uri=https://token.actions.githubusercontent.com \
  --attribute-mapping=google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.ref=assertion.ref \
  --attribute-condition="assertion.repository=='$REPO'"

gcloud iam service-accounts create device-run-ci --project="$PROJECT_ID" --display-name="AI Pipelines Device Run CI"
SA=device-run-ci@$PROJECT_ID.iam.gserviceaccount.com
gcloud iam service-accounts add-iam-policy-binding "$SA" --project="$PROJECT_ID" --role=roles/iam.workloadIdentityUser \
  --member="principalSet://iam.googleapis.com/projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/github/attribute.repository/$REPO"

gh variable set GCP_PROJECT_ID --repo "$REPO" --body "$PROJECT_ID"
gh variable set GCP_SERVICE_ACCOUNT --repo "$REPO" --body "$SA"
gh variable set GCP_WORKLOAD_IDENTITY_PROVIDER --repo "$REPO" \
  --body "projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/github/providers/notification-translation"
```

Then give `$SA` the role(s) Google documents for submitting Device Run sessions, plus write access to the results bucket (`gs://<PROJECT_ID>-devicerun`). Enable the Device Run API too; the first run's error names it if it's missing. To allow runs only from `main`, add `&& assertion.ref=='refs/heads/main'` to the attribute condition. If an old `GCP_SA_KEY` secret exists, delete it and its key (`gcloud iam service-accounts keys delete`).

**If you rename the repository,** the keyless sign-in stops working until Google is told the new name, because the provider and the service-account binding are pinned to the repository name:

```sh
PROJECT_ID=personal-398106; PROJECT_NUMBER=$(gcloud projects describe "$PROJECT_ID" --format='value(projectNumber)')
SA=device-run-ci@$PROJECT_ID.iam.gserviceaccount.com; OLD=barakplasma/old-name; REPO=barakplasma/new-name
M(){ echo "principalSet://iam.googleapis.com/projects/$PROJECT_NUMBER/locations/global/workloadIdentityPools/github/attribute.repository/$1"; }
gcloud iam workload-identity-pools providers update-oidc notification-translation --project="$PROJECT_ID" --location=global \
  --workload-identity-pool=github --attribute-condition="assertion.repository=='$REPO'"
gcloud iam service-accounts add-iam-policy-binding "$SA" --project="$PROJECT_ID" --role=roles/iam.workloadIdentityUser --member="$(M $REPO)" --condition=None >/dev/null
gcloud iam service-accounts remove-iam-policy-binding "$SA" --project="$PROJECT_ID" --role=roles/iam.workloadIdentityUser --member="$(M $OLD)" >/dev/null
```

(The provider's ID `notification-translation` is just a label; it can stay.) Repository variables and secrets move with a renamed repo.

Device availability changes: check with `gcloud beta device-run devices list --filter="platform:android"`.
