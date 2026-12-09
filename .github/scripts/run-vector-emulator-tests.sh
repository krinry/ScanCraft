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
exit "$result"
