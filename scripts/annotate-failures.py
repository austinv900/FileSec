#!/usr/bin/env python3
"""Turns failed tests in JUnit XML reports into GitHub annotations. Usage: annotate-failures.py <dir>..."""
import pathlib
import sys
import xml.etree.ElementTree as ET

total = failed = 0
for root in sys.argv[1:]:
    for path in pathlib.Path(root).rglob("*.xml"):
        try:
            cases = ET.parse(path).getroot().iter("testcase")
        except ET.ParseError:
            continue
        for case in cases:
            total += 1
            for problem in [*case.findall("failure"), *case.findall("error")]:
                failed += 1
                text = (problem.text or problem.get("message") or "")[:1500]
                text = text.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
                print(f"::error title={case.get('classname', '').split('.')[-1]}.{case.get('name')}::{text}")
print(f"::notice title=Tests::{total} run, {failed} failed")
