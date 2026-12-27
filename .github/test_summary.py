"""Publishes the instrumented test results as a notice; fails if no tests ran."""
import glob, sys
import xml.etree.ElementTree as ET

cases = []
for f in glob.glob("app/build/outputs/androidTest-results/**/*.xml", recursive=True):
    try:
        root = ET.parse(f).getroot()
    except Exception:
        continue
    for tc in root.iter("testcase"):
        failed = tc.find("failure") is not None or tc.find("error") is not None
        cases.append(f"{tc.get('name')} {'FAILED' if failed else 'passed'} ({float(tc.get('time') or 0):.1f} s)")
if not cases:
    print("::error title=device tests::no test results found")
    sys.exit(1)
print("::notice title=device tests::" + "%0A".join(cases))
