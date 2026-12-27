"""Turns test failures, compile errors and device crashes into GitHub annotations."""
import glob, os, re
import xml.etree.ElementTree as ET

def esc(s):
    return s.replace("%", "%25").replace("\r", "").replace("\n", "%0A")

def annotate(title, text):
    print(f"::error title={title}::{esc(text.strip()[:3500])}")

n = 0
for f in glob.glob("app/build/outputs/androidTest-results/**/*.xml", recursive=True):
    try:
        root = ET.parse(f).getroot()
    except Exception:
        continue
    for tc in root.iter("testcase"):
        for fl in tc.findall("failure") + tc.findall("error"):
            annotate(f"test {tc.get('name')}", (fl.get("message") or "") + "\n" + (fl.text or ""))
            n += 1

if os.path.exists("logcat.txt"):
    lines = [l for l in open("logcat.txt", errors="replace").read().splitlines() if " AndroidRuntime" in l]
    if lines:
        annotate("app crash on device", "\n".join(lines[:60]))
        n += 1

if os.path.exists("gradle.log"):
    log = open("gradle.log", errors="replace").read().splitlines()
    errs = [l for l in log if l.startswith("e: ") or "error:" in l or "AAPT" in l]
    wrong = []
    for i, l in enumerate(log):
        if "What went wrong" in l:
            wrong = log[i:i + 25]
            break
    if errs:
        annotate("compile errors", "\n".join(errs[:40]))
        n += 1
    if wrong:
        annotate("gradle", "\n".join(wrong))
        n += 1
    if n == 0:
        annotate("gradle log tail", "\n".join(log[-60:]))
        n += 1

if n == 0:
    annotate("no report", "The step failed before Gradle produced any output.")
