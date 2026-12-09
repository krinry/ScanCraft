#!/usr/bin/env bash
set +e
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.package=com.krinry.scancraft --stacktrace 2>&1 | tee "$RUNNER_TEMP/instrumented.log"
result=${PIPESTATUS[0]}
if [ "$result" -ne 0 ]; then
  python3 - "$RUNNER_TEMP/instrumented.log" <<'PY'
import glob
import sys
import xml.etree.ElementTree as ET
parts = []
for filename in glob.glob('app/build/outputs/androidTest-results/connected/**/*.xml', recursive=True):
    root = ET.parse(filename).getroot()
    for test in root.iter('testcase'):
        for failure in test.findall('failure'):
            parts.append(f'{test.get("classname")}.{test.get("name")}: {failure.get("message")}\n{failure.text or ""}')
if not parts:
    log = open(sys.argv[1]).read()
    i = log.find('FAILURE: Build failed')
    parts = [log[i:i+3500] if i >= 0 else log[-3500:]]
for part in parts:
    print('::error::' + part[:3500].replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A'))
PY
fi
if [ "$result" -eq 0 ]; then
  python3 - <<'PYCODE'
import glob
import xml.etree.ElementTree as ET
files = glob.glob('app/build/outputs/androidTest-results/connected/**/*.xml', recursive=True)
tests = [test for filename in files for test in ET.parse(filename).getroot().iter('testcase')]
classes = {test.get('classname') for test in tests}
required = {
    'com.krinry.scancraft.cv.VectorEngineInstrumentedTest',
    'com.krinry.scancraft.pdf.export.PdfStudioExporterInstrumentedTest',
}
if not required.issubset(classes):
    raise SystemExit(f'Expected instrumented tests did not run. Found: {classes}')
print(f'::notice title=Instrumented tests::{len(tests)} tests executed: {", ".join(sorted(classes))}')
PYCODE
  result=$?
fi
exit "$result"
