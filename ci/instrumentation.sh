#!/usr/bin/env bash
set -euo pipefail
# These are the APKs built/tested by Dagger, not a second build on the runner.
ci_apk_directory="${1:-dist}"
ci_instrumentation_log="${2:-instrumentation.txt}"
adb install -r "$ci_apk_directory/ai-pipelines-debug.apk"
adb install -r "$ci_apk_directory/ai-pipelines-androidTest.apk"
adb shell am instrument -w -r io.github.barakplasma.aipipelines.test/androidx.test.runner.AndroidJUnitRunner | tee "$ci_instrumentation_log"
# adb can exit zero even when tests fail. Require AndroidJUnitRunner's success summary.
python3 - "$ci_instrumentation_log" <<'PY'
import pathlib, re, sys
text = pathlib.Path(sys.argv[1]).read_text()
if not re.search(r'OK \([1-9][0-9]* tests?\)', text) or 'FAILURES!!!' in text or 'INSTRUMENTATION_FAILED' in text:
    raise SystemExit('Instrumentation failed; inspect instrumentation.txt')
PY
