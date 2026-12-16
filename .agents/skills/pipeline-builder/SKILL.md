---
name: pipeline-builder
description: Generate importable Android AI Pipelines JSON from a description, including remote AI setup when requested.
---

# Build an AI Pipelines file

1. Determine the incoming media, the requested transformations, and the final result. Select the fewest steps that do the job.
2. Write one version 1 JSON export with a descriptive pipeline name. Use explicit kinds from the table and add only settings the pipeline needs.
3. Check the input and step order below. Validate the JSON and write it to a `.json` file. Give the user the file and tell them to use **Settings → Import**.
4. For a request made inside the app, return the JSON object only. The app handles the filename, preview, and saving.

## Export format

```json
{
  "app": "ai-pipelines",
  "version": 1,
  "pipelines": [{
    "id": "draft",
    "name": "Scan and share English",
    "scanDocument": true,
    "steps": [
      {"kind": "OCR", "language": "en"},
      {"kind": "TRANSLATE", "language": "en"}
    ]
  }]
}
```

The app assigns a fresh ID on import. Optional pipeline fields are `testText` and `scanDocument`. Steps default to enabled, language `en`, and plain text output.

| Step kind | Input and settings | Output |
|---|---|---|
| TRANSLATE | Text, target `language` such as `en`, `fr`, or `he` | Translated text |
| SUMMARIZE | Text, input `language` en/ja/ko, `bullets` 1–3 | Bullets |
| REWRITE, PROOFREAD | Text, language en/ja/ko/de/fr/it/es. REWRITE `style` is REPHRASE, SHORTEN, ELABORATE, FRIENDLY, PROFESSIONAL, or EMOJIFY | Edited text |
| LANGUAGE_ID, ENTITIES, SMART_REPLY | Text. SMART_REPLY expects English | Language, entities, or suggested replies |
| OCR | Image, script `language` en/zh/hi/ja/ko | Recognized text |
| INDRA_OCR | Image, optional `indraFormat` (`MARKDOWN`, `PLAIN_TEXT`, or `JSON`, default `MARKDOWN`), optional `indraTables` boolean (default `true`) | Structured text, layout, and tables (80+ languages, on-device ONNX) |
| IMAGE_LABELS, BARCODES, OBJECTS, FACES, DESCRIBE_IMAGE | Image | Text describing detections or image content |
| TRANSCRIBE | Audio and spoken locale such as `en-US`, `fr-FR`, or `es-ES` | Transcript |
| PROMPT, OPENAI | Text or first-step image, with a `prompt`. The placeholder is `{text}`. Optional `output` is NONE, FIELDS, CLASSIFICATION, or BULLETS | Text or JSON encoded as text |
| SPEAK | Text and voice `language` | WAV audio |
| SAVE_FILE | Text or WAV | File selected by the user |

Image-only and audio input steps must be first. The scanner requires an image-capable first step and runs each page independently. SPEAK must be last or followed by SAVE_FILE. SAVE_FILE must be last.

## Remote authentication

By default leave `baseUrl` and `apiKey` out of OPENAI steps. The step uses the app's saved Remote AI settings. A `model` can override the saved model. Use `responsesApi: true` only for a server using the Responses endpoint. A custom `baseUrl` is the API root, typically ending in `/v1`, and requires its own `model` and any necessary `apiKey`.

For an explicitly requested credential-bearing file outside the app, use only the credential the user authorizes, preferably from an existing local environment variable. Put it on the custom OPENAI step for its intended endpoint. Write the file outside version control with owner-only permissions. Never print the secret, add it to a committed example, or upload the file. Inside the app, leave credentials and endpoint URLs out of generated JSON. The user configures Remote AI in Settings.
