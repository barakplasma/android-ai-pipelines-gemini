# AI Pipelines

A small on-phone text workflow runner for **Android 16 / API 36+**. Make as many **pipelines** as you like. Share text or an image to **AI Pipelines** from any app, pick a pipeline, and it runs that chain of AI steps: on-device ML Kit, plus any OpenAI-compatible remote model. Share the final output onwards to any app.

No notification access, no notification posting, no accounts, no analytics. Permissions are network access (ML Kit model downloads and your own endpoints) and the AICore binding that Google's GenAI SDK declares.

```mermaid
flowchart LR
    I[Shared image] --> V[Step 1: image to text<br/>Text Recognition · Indra OCR · Labels · Barcodes · Objects · Faces<br/>Image Description · Nano prompt · Remote vision]
    V --> C
    S[Shared text] --> C{{Enabled steps, in your order}}
    C --> L[On-device ML Kit node<br/>Translate · Summarize · Prompt · Rewrite<br/>Proofread · Entities · Language ID · Smart Reply]
    C --> O[Remote node<br/>OpenAI-compatible API]
    L --> N[Next step gets this output]
    O --> N
    N --> F[Share final output → any app]
```

See the [feature spec](docs/features.md) for the available inputs, steps, and outputs.

## Install

Every merge to `main` that passes CI publishes a GitHub release `v1.1.<build number>` with `ai-pipelines-debug.apk` and `SHA256SUMS` (ignore `ai-pipelines-androidTest.apk`; it's for tests). Download it from [Releases](https://github.com/barakplasma/android-ai-pipelines/releases), signed in to GitHub because the repo is private, and open it on your phone.

### Auto-updates with Obtainium

[Obtainium](https://github.com/ImranR98/Obtainium) installs every new release for you.

1. **Once, in this repo** (makes every build signed with the same key, which Android requires for updates):
   ```sh
   keytool -genkeypair -keystore ai-pipelines.jks -alias ai-pipelines -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=AI Pipelines"
   gh secret set ANDROID_KEYSTORE_BASE64 --repo barakplasma/android-ai-pipelines < <(base64 -w0 ai-pipelines.jks)
   gh secret set ANDROID_KEYSTORE_PASSWORD --repo barakplasma/android-ai-pipelines   # the password you chose
   gh secret set ANDROID_KEY_PASSWORD --repo barakplasma/android-ai-pipelines        # same password unless you set a separate key password
   gh secret set ANDROID_KEY_ALIAS --repo barakplasma/android-ai-pipelines --body ai-pipelines
   ```
   Keep `ai-pipelines.jks` and its password somewhere safe (a password manager), and never commit it. If it's lost, the next install needs an uninstall first, which clears the app's settings. Without these secrets CI signs with a random key, and updates fail with "App not installed".
2. **A GitHub token for Obtainium:** GitHub → Settings → Developer settings → Fine-grained tokens → *Generate*. Choose only the repository `barakplasma/android-ai-pipelines` and the permission **Contents: Read-only**.
3. **In Obtainium:**
   - Settings → *Source-specific* → GitHub → paste the token.
   - Then **Add app** → `https://github.com/barakplasma/android-ai-pipelines`.
   - Under *Filter APKs by regular expression*, enter `ai-pipelines-debug\.apk`.
   - Leave version detection on: the release tag `v1.0.N` matches the app's version `1.0.N`.
   - Tap **Add**, then **Install**.

If you installed a build from before the signing secrets existed, uninstall it once and reinstall from Obtainium. After that, updates install over each other and keep your pipelines.

## Pipelines, testing and sharing

- The home screen lists your pipelines. **+ New pipeline** creates one; open a pipeline to rename, edit or delete it. Use the pipeline’s **More** menu to duplicate or export it.
- Sharing text to **AI Pipelines** shows a picker when you have more than one pipeline. With a single pipeline it runs straight away.
- Each pipeline has a saved **test text** and a **▶ Run** button, so you can tune steps and rerun as often as you like without sharing again.
- **Copy final output** and **Share final output** are at the top of the results. Open **Show step results** to inspect individual steps.

## Steps

**+ Add step** adds any kind, as many times as you like. Each step is a row: **drag ≡** (or long-press the row) to reorder, tick to enable, tap to edit its settings, ✕ to remove. Steps form a **chain**: each enabled step gets the previous step's output. Every intermediate result has Copy/Share. A failure stops the chain.

| Step | Runs | Settings |
|---|---|---|
| ML Kit Translate | On-device | Target language; source is auto-detected. Downloads ~30 MB per language on first use, over any network. |
| ML Kit Summarize | On-device (Gemini Nano) | Output language en/ja/ko, 1–3 bullets. The input must already be in that language, so put a Translate step first. |
| ML Kit Prompt (Gemini Nano) | On-device | Your prompt. |
| ML Kit Rewrite | On-device (Gemini Nano) | Style: rephrase, shorten, elaborate, friendly, professional, emojify. Language en/ja/ko/de/fr/it/es. |
| ML Kit Proofread | On-device (Gemini Nano) | Grammar/spelling fix. Language en/ja/ko/de/fr/it/es. |
| ML Kit Entity Extraction | On-device | Lists addresses, dates, phones, emails, URLs, money, IBANs, ISBNs, payment cards, flight/tracking numbers. Language auto-detected; ~5 MB model per language. |
| ML Kit Language ID | On-device | Outputs the detected language, for example `Hebrew (he)`. |
| ML Kit Smart Reply | On-device | Up to 3 reply suggestions, treating the input as an incoming message. English only. |
| OpenAI-compatible API | Remote | Base URL, optional API key, model, `/chat/completions` or `/responses`, your prompt. Use one as a remote alternative to any on-device node. As step 1 with an image, the image goes with the prompt (pick a vision model). |

### Image steps

Share an image to **AI Pipelines** (or tap **Choose image…** on a pipeline) and step 1 turns it into text; every later step is the usual text chain. Image-only steps must be the first enabled step, and a text-only step 1 explains why it can't take an image. Any text shared along with the image fills `{text}` in a Prompt or remote step. Images are EXIF-rotated and scaled to at most 2048 px.

| Step | Runs | Output |
|---|---|---|
| ML Kit Text Recognition | On-device (Play services model) | The text in the image. Script: Latin, Chinese, Devanagari, Japanese or Korean. |
| Indra OCR | On-device (ONNX Runtime, Hugging Face download) | Structured Markdown, Plain text, or JSON across 80+ languages with auto-orientation, reading order, and optional table parsing (~43 MB one-time download; `datalab-openrail-m`). |
| ML Kit Image Labeling | On-device (Play services model) | Labels with confidence, one per line, for example `Dog (92%)`. |
| ML Kit Barcode Scanning | On-device (Play services model) | Each barcode's or QR code's raw value, one per line. |
| ML Kit Object Detection | On-device (built in) | Up to 5 prominent objects with a coarse category and position. |
| ML Kit Face Detection | On-device (Play services model) | Face count, plus smile and eyes-open likelihood. No identification. |
| ML Kit Image Description | On-device (Gemini Nano) | A short English description. |
| ML Kit Prompt (Gemini Nano) | On-device | As step 1 with an image, Nano gets the image with your prompt (on phones that support image input). **Image prompt** fills a template. |
| OpenAI-compatible API | Remote | As step 1 with an image, the image is sent with the prompt as a `data:` URL (`image_url` / `input_image`). |

Enable **0. Document Scanner** in a pipeline and put an image-capable step such as Text Recognition first. Tap **Scan and run** to capture or import document pages, then review them in the scanner. The pipeline runs from the beginning for each JPEG in scan order. **Share final output** joins the results with numbered page separators for a multipage document. If a page fails, the other pages still run and the combined output marks the failed page. Images shared from another app use the supplied image directly. Scanning uses Google Play services.

Pose detection, segmentation and digital ink are outside the supported image-to-text steps.

Language pickers list every language. Each node shows which languages Google's SDK supports (Summarize: English, Japanese, Korean; Rewrite/Proofread: English, Japanese, Korean, German, French, Italian, Spanish; Smart Reply: English). Picking another language is allowed; the step then fails with a message naming the supported ones, so you can put a Translate step or a remote node in front instead.

Prompts use `{text}` as the input placeholder; without it the input is appended. **Translation prompt** / **Summary prompt** fill in editable templates.

**Output format** (Nano prompt and OpenAI-compatible nodes): *Plain text*, or one of three built-in structured types that return JSON in a fixed shape, so later steps and other apps can rely on it:

| Type | JSON | Tell the prompt… |
|---|---|---|
| Named fields | `{"fields":[{"name":"amount","value":"42"}]}` (1–30 fields) | which fields to extract |
| Classification | `{"label":"spam","confidence":0.9,"reason":"…"}` (confidence 0–1) | which labels to choose from |
| Bullet list | `{"items":["…","…"]}` (1–10 items) | what to list |

Gemini Nano uses [ML Kit Structured Output](https://developers.google.com/ml-kit/genai/prompt/android/structured-output) (alpha) on `@Generable` Kotlin classes compiled into the app. Devices without it show ⚠ on the step. Remote nodes send the same shape as OpenAI structured output (`response_format` / `text.format`, `strict: true`), which the server enforces. Custom schemas aren't supported, because ML Kit only accepts schemas compiled into the app.

## Model downloads

- **ML Kit models screen:** tap **Models** on the home screen. It lists every downloadable model (about 58 translation languages at ~30 MB each, 15 Entity Extraction languages at ~5 MB each, and the Gemini Nano features) with a checkbox each, and marks what is already on your phone. **Download everything not yet downloaded** fetches all of it (a confirmation first shows the total size, roughly 1.7 GB if you take every language); **Download selected** fetches only what you ticked, and each group has *All missing* / *None* shortcuts. A failed download doesn't stop the rest, and **Stop downloading** cancels the queue. Keep the screen open while it runs.
- **Pipelines still fetch what they need.** Each step shows ✓ ready, ⬇ not downloaded yet, or ⚠ unavailable (unsupported device or language, or a remote step missing its URL/model). The pipeline downloads required models as it runs. **Settings** also offers **Download models for all pipelines**.
- **Mobile data:** the app asks before downloading over mobile data: *Download now* or *Not now*, with **Remember my choice**. The **Mobile data for model downloads** setting (Ask each time / Always allow / Never) shows and resets that choice. Before each step runs, the app checks again, and if the step still needs a download (for example, a newly detected source language) it follows the same setting.
- Language ID and Smart Reply are built into the app and need no download. Translation is about 30 MB per language. Gemini Nano features (Summarize, Prompt, Rewrite, Proofread, Image Description) are downloaded by Google AICore, which decides their size, and only exist on supported phones. Image models (Text Recognition per script, Image Labeling, Barcode Scanning, Face Detection) are a few MB each and are downloaded by Google Play services; they're listed under **Image models** on the models screen. Object Detection is built in.

## Endpoints

The base URL is the API root, for example `http://192.168.1.10:11434/v1` (Ollama), `http://my-vllm.default.svc.cluster.local:8000/v1` or `https://api.openai.com/v1`. Plain `http://` is allowed for LAN/self-hosted servers and shows a warning, because the key and text travel unencrypted.

## Limits

- Summarize, Nano prompts, Rewrite and Proofread need a supported Gemini Nano/AICore device, and the app must be in the foreground (Google's rule). Android 16 alone is not enough: a Pixel 7a, for example, has no Gemini Nano, and those steps show ⚠ "Gemini Nano isn't available on this phone". Use an OpenAI-compatible step for those jobs instead. Translate, Entity Extraction, Language ID and Smart Reply work on any Android 16 phone.
- Settings, including API keys, are in app-private storage with backup and device transfer disabled. They are not additionally encrypted.
- Input is text or one image, and output is always text. Only step 1 sees the image. Audio and video aren't supported yet, and a picked test image isn't saved with the pipeline.

## Phase 2

- Audio input (speech-to-text as step 1), then maybe video.
- After JSON schema: a curl-style HTTP request node (method, URL, headers, body template with `{text}`), so a pipeline can call webhooks or APIs.
- **Companion for [Tasker](https://tasker.joaoapps.com/) and [Automate](https://llamalab.com/automate/):** let their flows use ML Kit and the remote-AI node as a building block (text in, pipeline output out). **Intents first**; broadcasts only if intents aren't enough. A Tasker action plugin (the Locale/Tasker plugin API, which returns output variables) is worth evaluating too.
  - **Receive:** an exported receiver for an ordered broadcast (Automate's *Broadcast send ordered* block) naming a pipeline and carrying text extras. The output is returned as the broadcast's result data/extras.
  - **Send:** after a run, the app sends a broadcast with the output (pipeline name, text, status) that Automate's *Broadcast receive* block can catch.
  - **Intents:** an activity intent (pipeline + text extras) usable with *Start activity for result*. The output comes back via `setResult`.
  - Constraints: a broadcast receiver gets about 10 seconds, and Gemini Nano features only run while the app is in the foreground. Long pipelines, or those with GenAI steps, would answer via the intent route or the follow-up "send" broadcast rather than the ordered result. An opt-in setting, and a permission or allow-list, would gate which apps may trigger pipelines.

## Build

Every push runs unit tests, lint, the APK build and instrumentation tests on an Android 16 emulator (Dagger). A manual workflow runs the same tests on a real Pixel 10 via Google's Device Run (`gcloud beta device-run`), including real Gemini Nano inference. See [ci/README.md](ci/README.md).


### Build a pipeline from a description

Use **Build with AI** on Home and choose Gemini Nano or your configured Remote AI provider. Review the draft before saving. For agent-generated files, use the [pipeline-builder skill](.agents/skills/pipeline-builder/SKILL.md), then import the JSON from Settings.
