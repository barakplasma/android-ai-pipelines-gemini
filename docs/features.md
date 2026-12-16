# Android AI Pipelines feature spec

This document describes the app’s pipeline inputs, processing steps, and outputs.

## Problem statement

People often want to turn a message, screenshot, or paper document into text they can use in another app. Repeating the same sequence of transcription, translation, extraction, and formatting takes time. Users also need to know which steps run on their phone, which send input to a server, and what each step gives them back.

## Solution

AI Pipelines is an Android 16+ app for saving and running ordered sequences of AI steps. It accepts input from the Android share sheet or from within the app. Each enabled step passes its output to the next. The user can copy or share individual results and share the final text.

| Input | What the user does | What runs |
| --- | --- | --- |
| Text from another app | Share text to **AI Pipelines** and pick a pipeline if there is more than one | The enabled steps run automatically |
| Text typed in AI Pipelines | Enter saved test text and tap **Run** | The same chain can run repeatedly |
| Photo or screenshot from another app | Share one image to **AI Pipelines** and pick an image-capable pipeline | The first enabled step receives the image and optional shared text. The run starts automatically, even if Document Scanner is enabled |
| Audio file from another app | Put **Speech Recognition** first, choose the spoken language, then share an audio file to **AI Pipelines** | The chosen pipeline runs automatically and passes the transcript to later steps |
| Microphone inside the app | Start with **Speech Recognition**, tap **Record audio**, then **Stop recording** and **Run** | The recording stays in temporary app storage and can be reused until removed |
| Photo selected inside the app | Tap **Choose image…** and then **Run** | The first enabled step receives the selected image |
| Paper document or gallery import | Enable **0. Document Scanner**, place an image-capable step first, and tap **Scan and run** | The scanner returns JPEGs. Each page runs through the full chain independently, in scan order |

Example pipelines include `Translate → Summarize` for shared text, `Text Recognition → Translate` for a screenshot, and `Document Scanner → Text Recognition → Entity Extraction` for paper documents. Each scanned page in the last example gets its own extraction result.

## User stories

1. As a reader, I want to share text into a saved pipeline so that I can translate or summarize it from the app where I found it.
2. As a pipeline author, I want to name, duplicate, edit, reorder, disable, and remove steps so that I can tune a chain without rebuilding it.
3. As a pipeline author, I want saved test text and a Run button so that I can compare changes using the same input.
4. As a screenshot reader, I want to share a screenshot directly into Text Recognition so that I can extract and translate text without another manual step.
5. As a document reader, I want to scan or import a set of pages and review them so that I can submit a legible document to OCR.
6. As a document reader, I want the same pipeline to run from the beginning for every page so that one page's output cannot become the next page's input.
7. As a document reader, I want numbered page separators and markers for failed pages so that I can tell which results belong to which pages.
8. As a user reviewing a run, I want to copy or share intermediate results so that I can use what a step produced even if a later step fails.
9. As a user sharing a result, I want to send the final text to another app so that it can become a note, message, or input to another pipeline.
10. As a user with limited data, I want to download selected models over Wi-Fi and control mobile-data downloads so that I can prepare for offline use.
11. As a user with an unsupported phone, I want to see which Gemini Nano features are unavailable so that I can choose a compatible step.
12. As a remote model user, I want a reusable endpoint, key, and model with per-step overrides so that I can configure multiple pipelines easily.
13. As a pipeline author, I want fixed JSON output shapes for prompts so that later steps and apps can consume consistent data.
14. As a user moving to another device, I want to export and import pipelines and optionally settings so that I can keep my workflows. API keys should be excluded by default.

## Implementation decisions and feature reference

### Node inputs and outputs

The input column lists what each node consumes during a run and the settings that shape its result. Only the first enabled processing step can receive an image or audio file. Processing steps pass text, including JSON. Text to speech produces WAV audio, so only Save to file can follow it.

| Node | Input and settings | Output | Execution |
| --- | --- | --- | --- |
| Document Scanner (step 0) | Camera capture or photos imported through the scanner | Ordered JPEG pages. Each page starts a separate run at step 1 | Google Play services |
| Translate | Text in an automatically detected source language and a chosen target language | Translated text | On-device ML Kit |
| Summarize | Text already in the selected language (English, Japanese, or Korean) and a requested bullet count | A summary of one to three bullets in that language | On-device Gemini Nano |
| Prompt | Text and a prompt template. At step 1 on compatible hardware, it also accepts one image with optional text | Plain text or one of the structured outputs below | On-device Gemini Nano |
| Rewrite | Text, its supported language, and a style such as shorten or professional | Rewritten text | On-device Gemini Nano |
| Proofread | Text and its supported language | Proofread text | On-device Gemini Nano |
| Entity Extraction | Text with an automatically detected language | Recognized values such as dates, addresses, phone numbers, URLs, payment details, and tracking numbers | On-device ML Kit |
| Language ID | Text | A detected language name and code, such as `Hebrew (he)` | On-device ML Kit, built in |
| Smart Reply | An English incoming message | Up to three suggested replies | On-device ML Kit, built in |
| Text Recognition (OCR) | One image and a selected script (Latin, Chinese, Devanagari, Japanese, or Korean) | Recognized text. The step fails if it finds no text | On-device ML Kit, Play services download |
| Indra OCR | One image, output format (Markdown, Plain text, or JSON), and optional table parsing | Structured text with auto-orientation, reading order, and tables across 80+ languages. Fails if no text is found | On-device ONNX Runtime, Hugging Face download (`datalab-openrail-m`) |
| Image Labeling | One image | Labels and confidence percentages, one per line, or `No labels found.` | On-device ML Kit, Play services download |
| Barcode Scanning | One image | Raw barcode and QR values, one per line, or `No barcodes or QR codes found.` | On-device ML Kit, Play services download |
| Object Detection | One image | Up to five objects with position, size, and a coarse category when available, or `No objects found.` | On-device ML Kit, built in |
| Face Detection | One image | Face count and one line per face with available smile and eye-open percentages, or `No faces found.` | On-device ML Kit, Play services download |
| Speech Recognition | An in-app recording or one shared audio file (MP3, WAV, FLAC, M4A, or OGG) and the spoken language | Transcript in the original language | On-device Gemini Nano (Advanced mode, [supported devices](https://developers.google.com/ml-kit/genai/speech-recognition/android#supported-devices)) |
| Text to speech | Text and a selected language | Speech starts as soon as this step receives text. A WAV is available afterward for replay or sharing. Scans produce one audio file per successful page | Installed offline Android voice |
| Save to file | Final text or WAV audio | A UTF-8 text file or WAV saved to a destination chosen in Android’s file picker. For multi-page audio, choose which pages to save | Android Storage Access Framework |
| Image Description | One image | A short English description | On-device Gemini Nano |
| OpenAI-compatible API | Text and a prompt template, plus a configured endpoint and model. At step 1 with a vision-capable model, it also accepts one image with optional text | Plain text or one of the structured outputs below | Configured remote endpoint |

**Structured outputs for Prompt and OpenAI-compatible API**

- **Named fields** returns a `fields` array of 1–30 objects, each with a string `name` and `value`.
- **Classification** returns a string `label`, a numeric `confidence` between 0 and 1, and a string `reason`.
- **Bullet list** returns an `items` array of 1–10 strings.

Rewrite and Proofread support English, Japanese, Korean, German, French, Italian, and Spanish. Nano features require compatible hardware and AICore. A supported Android version alone does not grant access to Nano features.

**Face Detection has a narrow use case.** Its count and eye-open estimates could support a basic photo check. Its text output supplies no bounding boxes, crops, or identities. The percentages describe model estimates for visible expressions, so a downstream step has limited information to act on. Keep its current behavior documented and treat any removal or replacement as a product decision.

### Execution and configuration

- The first enabled step receives the image. Image-only steps must come first. Later steps receive text, including JSON encoded as text. An incompatible first step produces an explanation before processing.
- Input images are rotated using EXIF orientation and scaled to a maximum of 2048 pixels on the longest side. Picked and scanned images are temporary run inputs.
- Document Scanner is an optional input source using Google Play services. A single successful page returns its text directly. Multipage output uses numbered headings such as `--- Page 2 ---`. Each failed page stops its own chain. When another page succeeds, the combined output marks that failure and preserves page order.
- Prompt and remote steps substitute input for `{text}`, or append it when the placeholder is absent. Output choices are plain text, named fields, classification, and a bullet list. Structured support depends on the device or the configured endpoint.
- The **Remote AI** settings provide a reusable base URL, key, and model, with optional OpenRouter sign-in. A step with its own base URL uses its own credentials. The remote step supports Chat Completions and Responses. An image run sends the image to that endpoint along with the prompt.
- The Models screen lists downloads, readiness, and unsupported features. A user can download selected models or everything available and control whether model downloads use mobile data.
- Pipelines and settings are stored on the phone. Export can include a single pipeline or all pipelines and settings. Exporting API keys requires an explicit choice. Keys stored by the app are app-private and have no additional encryption.
- The UI uses Material 3, with system light and dark mode and Material You dynamic color.

## Testing decisions

- Verify user-visible behavior through the share, run, and result screens. Existing Android instrumentation covers shared-text routing, repeatable runs, model readiness, step reorder, image validation, and independent OCR and language detection across two pages.
- Use the existing unit-test boundaries for input validation, page ordering, saved pipelines, imports and exports, remote defaults, and request formats. These contracts can be checked without a device or model download.
- Exercise the scanner handoff on a Play services emulator. The Boxd smoke test confirmed camera and gallery pages return to the app, gallery text runs through OCR and Language ID, and failed camera pages do not stop successful pages. Physical phone capture remains unverified.
- Test Gemini Nano features on a supported phone. Emulator runs skip Gemini Nano when the SDK reports it unavailable.

## Out of scope

Direct PDF input, sharing several files in one Android share, video input, image output, user-defined JSON schemas, and automatic triggers from tools such as Tasker are outside the current product. The scanner can process multiple JPEGs in a single run.

## Further notes

See the [README](../README.md) for installation and [CI and device testing](../ci/README.md) for verification commands.
