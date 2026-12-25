#!/usr/bin/env python3
"""Adversarial verification for the nightly reporter. Sabotages each guarantee separately.

Collector runs as a subprocess inside a synthetic git repo, so REPO_ROOT resolution, globbing and git log
are all real. Poster runs in-process against a fake Slack on loopback, so the threading contract is really
exercised rather than asserted about.

Run it with no arguments and no setup: `python3 .github/scripts/tests/verify.py`. See README.md here for
the four disciplines these checks are written under, and for how to prove a check red before it is green.
"""

from __future__ import annotations

import ast
import fnmatch
import hashlib
import importlib.util
import io
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import threading
from contextlib import redirect_stdout
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover - the message is the point
    # A traceback with no verdict is the one outcome this harness rules out: zero FAIL lines reads exactly
    # like zero failures. CI has PyYAML on the image and asserts it in the job; a bench that does not says so
    # here, in one line, with the way to fix it.
    print("This harness needs PyYAML to read the workflow files: python3 -m pip install pyyaml")
    raise SystemExit(2)

HERE = Path(__file__).resolve().parent

# Pointing COLLECTOR or POSTER at an older revision is how a check is proved red before it is proved green,
# so these overrides are load-bearing rather than incidental. The default resolves from this file so a fresh
# clone needs nothing set: tests -> scripts -> .github -> repository root.
# Not `os.environ.get("NIGHTLY_SDK", HERE.parents[2])`: a default argument is evaluated eagerly, so the
# fallback would raise IndexError for a copy of this file sitting fewer than three directories deep even
# when the override is set, which is the one situation the override exists for.
_sdk = os.environ.get("NIGHTLY_SDK")
SDK = Path(_sdk) if _sdk else HERE.parents[2]
COLLECTOR = Path(os.environ.get("NIGHTLY_COLLECTOR", SDK / ".github/scripts/nightly_report.py"))
POSTER = Path(os.environ.get("NIGHTLY_POSTER", SDK / ".github/scripts/nightly_slack.py"))
PACK = Path(os.environ.get("NIGHTLY_PACK", SDK / ".github/scripts/pack_results.sh"))
# The mutation set, read rather than run: W15 asks whether each row still anchors to its target.
SABOTAGE = HERE / "sabotage.py"
ONLY = os.environ.get("NIGHTLY_ONLY", "both")

# One scratch root for the whole run, removed on the way out. Every synthetic repository and every facts
# directory is created inside it. Per-case mkdtemp with no cleanup left 122 directories behind per run, and
# a sabotage pass invokes this suite 41 times, so the two together accumulated 27,754 directories and 835MB
# on one machine before anything noticed.
SCRATCH = Path(tempfile.mkdtemp(prefix="nightly-verify-"))

PASS, FAIL = [], []


def check(name: str, condition: bool, detail: str = "") -> None:
    (PASS if condition else FAIL).append(name)
    print(f"  {'ok  ' if condition else 'FAIL'} {name}" + (f"\n        {detail}" if detail and not condition else ""))


# --------------------------------------------------------------------------------------------------
# Collector
# --------------------------------------------------------------------------------------------------

JUNIT = """<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="{suite}" tests="{tests}" skipped="{skipped}" failures="{failures}" errors="0">
{cases}
</testsuite>
"""


def junit(suite, cases, tests=None, failures=None, skipped=0):
    body, nfail = [], 0
    for name, failure in cases:
        if failure is None:
            body.append(f'  <testcase classname="{suite}" name="{name}"/>')
        else:
            message, trace = failure
            nfail += 1
            body.append(
                f'  <testcase classname="{suite}" name="{name}">'
                f'<failure message="{message}" type="java.lang.AssertionError">{trace}</failure>'
                f"</testcase>"
            )
    return JUNIT.format(
        suite=suite,
        tests=len(cases) if tests is None else tests,
        failures=nfail if failures is None else failures,
        skipped=skipped,
        cases="\n".join(body),
    )


COVERAGE = '<?xml version="1.0"?><report name="core"><counter type="BRANCH" missed="{bm}" covered="{bc}"/><counter type="LINE" missed="{lm}" covered="{lc}"/></report>'


def make_repo(files: dict[str, str], *, commit_files=True):
    root = Path(tempfile.mkdtemp(dir=SCRATCH))
    (root / ".github/scripts").mkdir(parents=True)
    shutil.copy(COLLECTOR, root / ".github/scripts/nightly_report.py")
    for rel, content in files.items():
        path = root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
    env = {**os.environ, "GIT_AUTHOR_NAME": "Dana Rivera", "GIT_AUTHOR_EMAIL": "dana@payabli.com",
           "GIT_COMMITTER_NAME": "Dana Rivera", "GIT_COMMITTER_EMAIL": "dana@payabli.com"}
    run = lambda *a: subprocess.run(["git", *a], cwd=root, capture_output=True, env=env, check=True)
    run("init", "-q")
    if commit_files:
        run("add", "-A")
        run("commit", "-qm", "Add the transport retry budget")
    return root


def run_collector(root: Path, **env_extra):
    facts = root / "out/nightly-facts.json"
    gh_out, gh_sum = root / "gh_output", root / "gh_summary"
    gh_out.touch()
    gh_sum.touch()
    env = {
        "PATH": os.environ["PATH"], "PLATFORM": "Android",
        "GITHUB_OUTPUT": str(gh_out), "GITHUB_STEP_SUMMARY": str(gh_sum),
        "GITHUB_REPOSITORY": "payabli/sdk-android", "GITHUB_SERVER_URL": "https://github.com",
        "GITHUB_RUN_ID": "30535718033", "GITHUB_SHA": "b9a8e2712345", "GITHUB_REF_NAME": "main",
        "UNIT_OUTCOME": "success", "INSTRUMENTED_OUTCOME": "success", "CARD_PRESENT_OUTCOME": "skipped",
        **env_extra,
    }
    proc = subprocess.run([sys.executable, str(root / ".github/scripts/nightly_report.py"), str(facts)],
                          capture_output=True, text=True, env=env)
    return {
        "proc": proc,
        "facts": json.loads(facts.read_text()) if facts.is_file() else None,
        "output": gh_out.read_text(),
        "summary": gh_sum.read_text(),
    }


UNIT_XML = "core/build/test-results/testDebugUnitTest/TEST-com.payabli.sdk.core.RetryTest.xml"
INST_XML = "core/build/outputs/androidTest-results/connected/debug/TEST-emulator.xml"
PAYIN_INST_XML = "payin/build/outputs/androidTest-results/connected/debug/TEST-emulator.xml"
COV_XML = "core/build/reports/coverage/test/debug/report.xml"
EXAMPLE_COV_XML = "example/build/reports/coverage/test/cardPresent/debug/report.xml"
SRC = "core/src/test/java/com/payabli/sdk/core/RetryTest.kt"
SUBJ = "core/src/main/java/com/payabli/sdk/core/Retry.kt"


def test_collector():
    print("\nCollector")

    # C1 green
    r = run_collector(make_repo({
        UNIT_XML: junit("com.payabli.sdk.core.RetryTest", [("backs off", None), ("gives up", None)]),
        INST_XML: junit("com.payabli.sdk.core.ServiceInstrumentedTest", [("gzip", None)]),
        COV_XML: COVERAGE.format(bm=10, bc=90, lm=5, lc=95),
    }))
    check("C1 green verdict", "verdict=green" in r["output"], r["output"])
    check("C1 no failures in facts", r["facts"]["failures"] == [])
    check("C1 no job summary written", r["summary"] == "", repr(r["summary"][:200]))
    check("C1 coverage rendered", r["facts"]["coverage"][0]["modules"][0]["percent"] == 90.0 and r["facts"]["coverage"][0]["modules"][0]["state"] == "measured",
          json.dumps(r["facts"]["coverage"]))
    check("C1 card-present skip omitted", [s["name"] for s in r["facts"]["suites"]] == ["Unit", "Instrumented"])

    # C2 red, with attribution
    root = make_repo({
        UNIT_XML: junit("com.payabli.sdk.core.RetryTest", [
            ("backs off", ("expected:&lt;3&gt; but was:&lt;4&gt;",
                           "java.lang.AssertionError: expected:&lt;3&gt; but was:&lt;4&gt;\n\tat com.payabli.sdk.core.RetryTest.backsOff(RetryTest.kt:42)\n\tat java.base/x.y(z.java:1)")),
        ]),
        INST_XML: junit("com.payabli.sdk.core.ServiceInstrumentedTest", [("gzip", None)]),
        COV_XML: COVERAGE.format(bm=10, bc=90, lm=5, lc=95),
        SRC: "class RetryTest",
        SUBJ: "class Retry",
    })
    r = run_collector(root)
    check("C2 red verdict", "verdict=red" in r["output"], r["output"])
    f = r["facts"]["failures"][0]
    check("C2 one failure", len(r["facts"]["failures"]) == 1)
    check("C2 label", f["label"] == "RetryTest > backs off", f["label"])
    check("C2 detail is first line only", f["detail"] == "expected:<3> but was:<4>", repr(f["detail"]))
    check("C2 trace absent from facts", "trace" not in f, str(f.keys()))
    check("C2 two culprits attributed", len(f["culprits"]) == 2, json.dumps(f["culprits"]))
    check("C2 author name", f["culprits"][0]["author"] == "Dana Rivera", json.dumps(f["culprits"][0]))
    check("C2 author email", f["culprits"][0]["email"] == "dana@payabli.com")
    check("C2 culprit subject", f["culprits"][0]["subject"] == "Add the transport retry budget")
    check("C2 culprit kinds", [c["what"] for c in f["culprits"]] == ["test", "Retry"])
    check("C2 trace in job summary", "RetryTest.backsOff(RetryTest.kt:42)" in r["summary"], r["summary"][:300])
    check("C2 summary has details block", "<details open><summary><code>RetryTest &gt; backs off" in r["summary"],
          r["summary"][:300])
    check("C2 failure count in summary heading", "## Nightly failures (1)" in r["summary"])

    # C3 unparseable XML
    r = run_collector(make_repo({UNIT_XML: "<testsuite tests='1'", INST_XML: junit("I", [("a", None)]),
                                 COV_XML: COVERAGE.format(bm=0, bc=1, lm=0, lc=1)}))
    check("C3 truncated XML is a failure", "verdict=red" in r["output"] and
          any("unparseable" in x["case"] for x in r["facts"]["failures"]), json.dumps(r["facts"]["failures"]))

    # C4 step succeeded but wrote nothing
    r = run_collector(make_repo({INST_XML: junit("I", [("a", None)]), COV_XML: COVERAGE.format(bm=0, bc=1, lm=0, lc=1)}))
    check("C4 no results written is red", "verdict=red" in r["output"])
    check("C4 says no results written", r["facts"]["suites"][0]["label"] == "no results written",
          json.dumps(r["facts"]["suites"]))

    # C4b one instrumented module wrote nothing while its sibling wrote plenty. The suite total is not zero,
    # so the check above cannot see it: only the per-module list can, and without it the run stays green
    # having silently lost a whole module's tier.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("a", None)]),
        COV_XML: COVERAGE.format(bm=0, bc=1, lm=0, lc=1),
    }), INSTRUMENTED_MODULES="core,payin")
    check("C4b a silent instrumented module is red", "verdict=red" in r["output"], r["output"])
    check("C4b names the silent module", r["facts"]["suites"][1]["label"] == "no results written by payin",
          json.dumps(r["facts"]["suites"]))

    # C4c both modules wrote results, so the same list must not redden a healthy run.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("a", None)]),
        PAYIN_INST_XML: junit("P", [("b", None)]),
        COV_XML: COVERAGE.format(bm=0, bc=1, lm=0, lc=1),
    }), INSTRUMENTED_MODULES="core,payin")
    check("C4c both modules present is green", "verdict=green" in r["output"], r["output"])

    # C4d one card-present module wrote nothing while its sibling wrote plenty. Same shape as C4b, on the
    # suite that now spans two modules: :taptopay's results make the total non-zero, so only the per-module
    # list sees that :example ran and wrote none.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("a", None)]),
        "taptopay/build/test-results/testDebugUnitTest/TEST-x.xml": junit("T", [("cp", None)]),
    }), CARD_PRESENT_OUTCOME="success", CARD_PRESENT_MODULES="taptopay,example")
    check("C4d a silent card-present module is red", "verdict=red" in r["output"], r["output"])
    check("C4d names the silent module",
          r["facts"]["suites"][2]["label"] == "no results written by example",
          json.dumps(r["facts"]["suites"]))

    # C4e and the same list must not redden a card-present suite where both modules wrote.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("a", None)]),
        "taptopay/build/test-results/testDebugUnitTest/TEST-x.xml": junit("T", [("cp", None)]),
        "example/build/test-results/testDebugUnitTest/TEST-y.xml": junit("E", [("ex", None)]),
    }), CARD_PRESENT_OUTCOME="success", CARD_PRESENT_MODULES="taptopay,example")
    check("C4e both card-present modules present is green", "verdict=green" in r["output"], r["output"])

    # C4f the unit suite spans four modules and had the same hole: :core alone kept the total non-zero.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("a", None)]),
    }), UNIT_MODULES="core,payin")
    check("C4f a silent unit module is red", "verdict=red" in r["output"], r["output"])
    check("C4f names the silent module", r["facts"]["suites"][0]["label"] == "no results written by payin",
          json.dumps(r["facts"]["suites"]))

    # C5 step outcome not success
    r = run_collector(make_repo({UNIT_XML: junit("S", [("a", None)]), INST_XML: junit("I", [("a", None)])}),
                      INSTRUMENTED_OUTCOME="failure")
    check("C5 bad step outcome is red", "verdict=red" in r["output"])
    check("C5 names the step state", r["facts"]["suites"][1]["label"] == "step failure",
          json.dumps(r["facts"]["suites"]))

    # C6 skipped arithmetic
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None), ("b", ("boom", "trace"))], tests=3, skipped=1),
        INST_XML: junit("I", [("a", None)]),
    }))
    check("C6 skip never overstates passes", r["facts"]["suites"][0]["label"] == "1 failed, 1 passed, 1 skipped / 3 tests",
          json.dumps(r["facts"]["suites"][0]))

    # C7 HTML injection through a stack trace
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("evil", ("m", "&lt;/pre&gt;&lt;/details&gt;&lt;script&gt;alert(1)&lt;/script&gt;"))]),
        INST_XML: junit("I", [("a", None)]),
    }))
    check("C7 trace cannot close the pre", "</pre></details><script>" not in r["summary"], r["summary"][:400])
    check("C7 trace is html-escaped", "&lt;script&gt;alert(1)" in r["summary"], r["summary"][:400])

    # C8 trace truncation announces itself
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("huge", ("m", "x" * 9000))]),
        INST_XML: junit("I", [("a", None)]),
    }))
    check("C8 long trace trimmed and says so", "trimmed from the middle" in r["summary"], r["summary"][-300:])
    check("C8 trimmed trace stays near its bound",
          len(r["summary"]) < 4000 + 600, str(len(r["summary"])))

    # C9 card-present failure surfaces
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("a", None)]),
        "taptopay/build/test-results/testDebugUnitTest/TEST-x.xml": junit("T", [("cp", ("nope", "t"))]),
    }), CARD_PRESENT_OUTCOME="success")
    check("C9 card-present failure is red", "verdict=red" in r["output"])
    check("C9 card-present suite listed", [s["name"] for s in r["facts"]["suites"]][2] == "Card-present unit")

    # C10 ambiguous class name must not be attributed
    root = make_repo({
        UNIT_XML: junit("com.payabli.sdk.core.ExampleUnitTest", [("a", ("m", "t"))]),
        INST_XML: junit("I", [("b", None)]),
        "core/src/test/java/com/other/ExampleUnitTest.kt": "x",
        "payin/src/test/java/com/another/ExampleUnitTest.kt": "y",
    })
    r = run_collector(root)
    check("C10 ambiguous name yields no culprit", r["facts"]["failures"][0]["culprits"] == [],
          json.dumps(r["facts"]["failures"][0]["culprits"]))

    # C11 shallow-clone style repo with no commits: attribution empty, never crashes
    r = run_collector(make_repo({UNIT_XML: junit("S", [("a", ("m", "t"))]), INST_XML: junit("I", [("b", None)]),
                                 SRC: "x"}, commit_files=False))
    check("C11 no history does not crash", r["proc"].returncode == 0, r["proc"].stderr[-400:])
    check("C11 no history means no culprit", r["facts"]["failures"][0]["culprits"] == [])

    # C12 schema and exit code
    check("C12 schema stamped", r["facts"]["schema"] == 4)
    check("C12 facts carry no run block to be tampered with", "run" not in r["facts"], str(sorted(r["facts"])))
    check("C12 clean exit", r["proc"].returncode == 0, r["proc"].stderr[-400:])

    # C13 an <error> element, not just <failure>
    root = make_repo({
        UNIT_XML: '<?xml version="1.0"?><testsuite name="S" tests="1" failures="0" errors="1" skipped="0">'
                  '<testcase classname="com.payabli.sdk.core.BootTest" name="boots">'
                  '<error message="ClassNotFoundException: AndroidJUnitRunner" type="java.lang.Error">'
                  'java.lang.ClassNotFoundException\n\tat java.base/loader(X.java:9)</error></testcase></testsuite>',
        INST_XML: junit("I", [("a", None)]),
    })
    r = run_collector(root)
    check("C13 <error> is collected", len(r["facts"]["failures"]) == 1 and r["facts"]["failures"][0]["kind"] == "error",
          json.dumps(r["facts"]["failures"]))
    check("C13 <error> is red", "verdict=red" in r["output"])
    check("C13 <error> trace reaches the summary", "ClassNotFoundException" in r["summary"])

    # C14 message attribute but no element text: the summary falls back to the message
    r = run_collector(make_repo({
        UNIT_XML: '<?xml version="1.0"?><testsuite name="S" tests="1" failures="1" errors="0" skipped="0">'
                  '<testcase classname="com.payabli.sdk.core.T" name="a">'
                  '<failure message="bare assertion, no trace" type="E"/></testcase></testsuite>',
        INST_XML: junit("I", [("a", None)]),
    }))
    check("C14 traceless failure still reports a detail",
          r["facts"]["failures"][0]["detail"] == "bare assertion, no trace", json.dumps(r["facts"]["failures"][0]))
    check("C14 traceless failure still gets a summary block", "bare assertion, no trace" in r["summary"],
          r["summary"][:300])

    # C15b the summary budget is spent in BYTES. GitHub caps a job summary at 1 MiB of bytes; a character
    # budget lets multi-byte output pass while the encoded file is several times over, and a rejected summary
    # takes the destination of every trace link with it. Each trace here is ~4000 chars but ~12000 bytes.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [(f"case{i}", ("m", "\u4e16" * 5000)) for i in range(120)]),
        INST_XML: junit("I", [("a", None)]),
    }))
    summary_bytes = len(r["summary"].encode("utf-8"))
    check("C15b summary is under 1 MiB of BYTES, not characters", summary_bytes < 1_048_576,
          f"{summary_bytes} bytes, {len(r['summary'])} chars")
    check("C15b byte-bounded summary still announces what it dropped",
          "further trace(s) omitted" in r["summary"], r["summary"][-200:])

    # C15c a long trace keeps its tail. A JVM trace puts `Caused by:` last, so head-only truncation drops
    # the diagnosis. Both ends must survive and the notice must say where the unabridged trace is.
    tail = "Caused by: java.net.SocketTimeoutException: the actual root cause"
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("longtrace", ("m", "HEAD_MARKER_START" + ("filler line\n" * 900) + tail))]),
        INST_XML: junit("I", [("a", None)]),
    }))
    check("C15c head of the trace survives", "HEAD_MARKER_START" in r["summary"], r["summary"][:300])
    check("C15c tail with Caused by survives", "Caused by: java.net.SocketTimeoutException" in r["summary"],
          r["summary"][-500:])
    check("C15c trimming says where the whole trace is", "nightly-reports artifact" in r["summary"],
          r["summary"][-500:])

    # C15 the job-summary budget announces what it dropped
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [(f"case{i}", ("m", "z" * 4000)) for i in range(400)]),
        INST_XML: junit("I", [("a", None)]),
    }))
    check("C15 summary budget announces omission", "further trace(s) omitted" in r["summary"],
          r["summary"][-300:])
    check("C15 summary stays under the job limit", len(r["summary"]) < 1_048_576, str(len(r["summary"])))

    # C18 a module with classes but no branches must not be reported as having no classes. Derived from the
    # selected counter, `empty` and `inapplicable` collapsed together and the message contradicted itself:
    # `core no classes yet` on the branch row sat directly above `core 90.0%` on the line row.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]), INST_XML: junit("I", [("b", None)]),
        # Lines, but zero branches: a class with no conditionals.
        COV_XML: '<?xml version="1.0"?><report name="core">'
                 '<counter type="LINE" missed="2" covered="18"/>'
                 '<counter type="BRANCH" missed="0" covered="0"/></report>',
        # A report with no counters at all is the genuine "no classes yet".
        "payin/build/reports/coverage/test/debug/report.xml": '<?xml version="1.0"?><report name="payin"/>',
    }))
    by_label = {g["label"]: {m["module"]: m for m in g["modules"]} for g in r["facts"]["coverage"]}
    check("C18 branch-less module is inapplicable, not empty",
          by_label["branch"]["core"]["state"] == "inapplicable", json.dumps(by_label["branch"]["core"]))
    check("C18 the same module still measures lines",
          by_label["line"]["core"]["state"] == "measured" and by_label["line"]["core"]["percent"] == 90.0,
          json.dumps(by_label["line"]["core"]))
    check("C18 a counterless report is still empty",
          by_label["branch"]["payin"]["state"] == "empty", json.dumps(by_label["branch"]["payin"]))
    check("C18 no module claims no-classes while measuring another counter",
          not any(by_label["branch"][m]["state"] == "empty" and by_label["line"][m]["state"] == "measured"
                  for m in by_label["branch"]),
          json.dumps(by_label))

    # C20 attribution is bounded to what the report can list. Unbounded, a broad suite break paid two
    # recursive globs and up to two `git log` calls per failure, and `git log` carries a 20-second timeout,
    # so a pathological repo state turns that into a step timeout that loses the whole facts file. The counts
    # and the traces must still cover every failure.
    root = make_repo({
        UNIT_XML: junit("com.payabli.sdk.core.RetryTest",
                        [(f"case{i}", ("boom", f"trace {i}")) for i in range(40)]),
        INST_XML: junit("I", [("a", None)]),
        SRC: "class RetryTest",
        SUBJ: "class Retry",
    })
    r = run_collector(root, UNIT_OUTCOME="failure")
    facts = r["facts"]
    attributed = [f for f in facts["failures"] if f["culprits"]]
    check("C20 every failure is still collected", len(facts["failures"]) == 40, str(len(facts["failures"])))
    check("C20 attribution stops at 12", len(attributed) == 12, f"{len(attributed)} attributed")
    check("C20 the attributed ones are the first ones",
          all(f["culprits"] for f in facts["failures"][:12]) and
          not any(f["culprits"] for f in facts["failures"][12:]),
          json.dumps([bool(f["culprits"]) for f in facts["failures"]]))
    check("C20 traces still cover more than the attributed subset",
          r["summary"].count("<details") > 12, str(r["summary"].count("<details")))
    check("C20 the verdict still counts them all", "verdict=red" in r["output"], r["output"])

    # C16 THE DEFECT THE RED PROBE FOUND: a module whose coverage task did not run must not vanish.
    # Before the fix this globbed whatever was on disk, so `core` silently dropped out of a red report.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", ("boom", "trace"))]),
        INST_XML: junit("I", [("b", None)]),
        # No core coverage report at all: exactly what a failed :core coverage task leaves behind.
        "payin/build/reports/coverage/test/debug/report.xml": COVERAGE.format(bm=0, bc=0, lm=0, lc=0),
    }), UNIT_OUTCOME="failure")
    branch = {m["module"]: m for m in r["facts"]["coverage"][0]["modules"]}
    check("C16 every configured module is present",
          sorted(branch) == ["core", "example", "payin", "taptopay", "telemetry", "testutils"],
          str(sorted(branch)))
    check("C16 absent report is 'missing', not omitted", branch["core"]["state"] == "missing",
          json.dumps(branch["core"]))
    check("C16 counterless report is 'empty', not missing", branch["payin"]["state"] == "empty",
          json.dumps(branch["payin"]))
    r2 = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]), INST_XML: junit("I", [("b", None)]),
        COV_XML: COVERAGE.format(bm=10, bc=90, lm=5, lc=95),
    }))
    b2 = {m["module"]: m for m in r2["facts"]["coverage"][0]["modules"]}
    check("C16 a real report is still 'measured'",
          b2["core"]["state"] == "measured" and b2["core"]["percent"] == 90.0, json.dumps(b2["core"]))

    # C22 a module with product flavors is expected per variant, so a variant that stops running has to be
    # visible. Globbing the module covers one variant with the other: the count is never zero and the module
    # never reads as silent. No module has flavors today; the collector keeps the per-variant path because
    # W10 accepts the form, and these fixtures name two flavors of the sample app as a stand-in.
    # The fixtures below are at the directory AGP actually writes, `<buildType>/flavors/<flavor>`, and the
    # module list is the one nightly.yml carries. Both were a bare variant name until 2026-09-10, which was
    # self-consistent and matched nothing on a real runner. W10 is what holds the workflow's value to this
    # layout; these cases test the collector's per-variant logic, which was never wrong.
    example_inst = "example/build/outputs/androidTest-results/connected/debug/flavors"
    example_modules = "core,payin,example:debug/flavors/withTelemetry,example:debug/flavors/withoutTelemetry"
    r = run_collector(
        make_repo({
            UNIT_XML: junit("S", [("a", None)]),
            INST_XML: junit("I", [("b", None)]),
            PAYIN_INST_XML: junit("P", [("c", None)]),
            f"{example_inst}/withTelemetry/TEST-emulator.xml": junit("E", [("d", None)]),
            # withoutTelemetry wrote nothing: one flavor stopped running, and the module as a whole still
            # has results.
        }),
        INSTRUMENTED_OUTCOME="success",
        INSTRUMENTED_MODULES=example_modules,
    )
    check("C22 a silent variant is caught", "verdict=red" in r["output"], r["output"])
    # And caught for its own reason. Red alone passes whenever *both* variants read as silent, which is every
    # way the path can be wrong, so this case reported red against the broken collector and against the fixed
    # one alike and could not fail for the thing it tests. The label has to name the variant that wrote
    # nothing and leave out the one that wrote results.
    suites = {s["name"]: s["label"] for s in (r["facts"] or {}).get("suites") or []}
    label = str(suites.get("Instrumented", ""))
    check("C22 and the label names only the silent variant",
          "flavors/withoutTelemetry" in label and "flavors/withTelemetry," not in label
          and not label.endswith("flavors/withTelemetry"), label)

    r = run_collector(
        make_repo({
            UNIT_XML: junit("S", [("a", None)]),
            INST_XML: junit("I", [("b", None)]),
            PAYIN_INST_XML: junit("P", [("c", None)]),
            f"{example_inst}/withTelemetry/TEST-emulator.xml": junit("E", [("d", None)]),
            f"{example_inst}/withoutTelemetry/TEST-emulator.xml": junit("E2", [("e", None)]),
        }),
        INSTRUMENTED_OUTCOME="success",
        INSTRUMENTED_MODULES=example_modules,
    )
    check("C22 both variants present is green", "verdict=green" in r["output"], r["output"])

    # C21 the sample app's coverage is read from its `cardPresent` variant, the one the card-present job measures,
    # and a report at the old `withTelemetry` flavor's path is not read: no build writes one.
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("b", None)]),
        EXAMPLE_COV_XML: COVERAGE.format(bm=20, bc=80, lm=10, lc=90),
    }))
    measured = {m["module"]: m for m in r["facts"]["coverage"][0]["modules"]}
    check("C21 the sample app's report is measured", measured["example"]["state"] == "measured",
          json.dumps(measured["example"]))
    check("C21 and it is read, not guessed", measured["example"]["percent"] == 80.0,
          json.dumps(measured["example"]))
    flavored = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]),
        INST_XML: junit("I", [("b", None)]),
        "example/build/reports/coverage/test/withTelemetry/debug/report.xml":
            COVERAGE.format(bm=20, bc=80, lm=10, lc=90),
    }))
    by_module = {m["module"]: m for m in flavored["facts"]["coverage"][0]["modules"]}
    check("C21 a report at the old flavored path is not found", by_module["example"]["state"] == "missing",
          json.dumps(by_module["example"]))

    # C17 an unparseable coverage report reads as unmeasured rather than being dropped
    r = run_collector(make_repo({
        UNIT_XML: junit("S", [("a", None)]), INST_XML: junit("I", [("b", None)]),
        COV_XML: "<report><counter type=",
    }))
    b3 = {m["module"]: m for m in r["facts"]["coverage"][0]["modules"]}
    check("C17 corrupt coverage report is 'missing'", b3["core"]["state"] == "missing", json.dumps(b3["core"]))


# --------------------------------------------------------------------------------------------------
# Poster, against a fake Slack
# --------------------------------------------------------------------------------------------------

class FakeSlack(BaseHTTPRequestHandler):
    calls: list = []
    behaviour: dict = {}

    def _reply(self, code, body):
        raw = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        if body.get("_truncate"):
            # Promise more than is delivered, then close: the client raises http.client.IncompleteRead.
            self.send_header("Content-Length", str(len(raw) + 500))
            self.end_headers()
            self.wfile.write(raw)
            self.close_connection = True
            return
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    # Defaults per method, so a test only programs what it cares about.
    DEFAULTS = {
        "users.lookupByEmail": {"ok": True, "user": {"id": "U0LOOKUP"}},
        "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": []},
        "chat.scheduleMessage": {"ok": True, "scheduled_message_id": "Q0ARMED", "channel": "C0BLLFM863V"},
        "chat.deleteScheduledMessage": {"ok": True},
    }

    def do_GET(self):
        method = self.path.split("?")[0].rsplit("/", 1)[-1]
        # Counted before appending, so the first call sees index 0. A list of rules lets a test serve successive
        # pages, which is the only way to exercise cursor following; a bare dict answers every call the same.
        n = sum(1 for c in FakeSlack.calls if c["method"] == method)
        FakeSlack.calls.append({"method": method, "path": self.path, "auth": self.headers.get("Authorization")})
        rules = FakeSlack.behaviour.get(method, FakeSlack.DEFAULTS.get(method, {"ok": True}))
        rule = rules[min(n, len(rules) - 1)] if isinstance(rules, list) else rules
        self._reply(rule.get("_status", 200), {k: v for k, v in rule.items() if k != "_status"})

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        payload = json.loads(self.rfile.read(length) or b"{}")
        method = self.path.rsplit("/", 1)[-1]
        n = sum(1 for c in FakeSlack.calls if c["method"] == method)
        FakeSlack.calls.append({"method": method, "payload": payload, "auth": self.headers.get("Authorization")})
        rules = FakeSlack.behaviour.get(
            method,
            FakeSlack.DEFAULTS.get(method, [{"ok": True, "ts": "1785408441.829119", "channel": "C0BLLFM863V"}]),
        )
        rule = rules[min(n, len(rules) - 1)] if isinstance(rules, list) else rules
        self._reply(rule.get("_status", 200), {k: v for k, v in rule.items() if k != "_status"})

    def log_message(self, *a):
        pass


def load_poster(base_url):
    spec = importlib.util.spec_from_file_location("nightly_slack", POSTER)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    mod.SLACK_API = base_url
    return mod


FACTS_RED = {
    "schema": 4, "verdict": "red", "platform": "Android",
    "suites": [{"name": "Unit", "label": "1 failed, 273 passed / 274 tests"},
               {"name": "Instrumented", "label": "all 4 passed"}],
    "coverage": [{"label": "branch", "modules": [{"module": "core", "percent": 87.2, "state": "measured"},
                                                 {"module": "payin", "percent": None, "state": "empty"},
                                                 {"module": "taptopay", "percent": None, "state": "missing"},
                                                 {"module": "telemetry", "percent": None, "state": "inapplicable"}]},
                 {"label": "line", "modules": []}],
    "failures": [{
        "suite": "com.payabli.sdk.core.RetryTest", "case": "backs off",
        "label": "RetryTest > backs off", "detail": "expected:<3> but was:<4>", "kind": "failure",
        "culprits": [{"sha": "b9a8e27", "author": "Dana Rivera", "email": "dana@payabli.com",
                      "subject": "Add the transport retry budget", "what": "test"},
                     {"sha": "5ded50a", "author": "Sam Okafor", "email": "sam@payabli.com",
                      "subject": "Rework the backoff", "what": "Retry"}],
    }],
    # Deliberately poisoned and deliberately ignored: schema 3 drops the run block, and the poster rebuilds
    # these from its own trusted environment. A tampered artifact must not be able to reach Slack link syntax.
    "run": {"url": "https://evil.test/x>  <!channel> <https://evil.test/y",
            "commit_url": "https://evil.test/c> <!here>", "sha": "aaa> <!channel>", "ref": "r> <!channel>"},
}


def run_poster(mod, facts, **env_extra):
    FakeSlack.calls = []
    tmp = Path(tempfile.mkdtemp(dir=SCRATCH))
    path = tmp / "nightly-facts.json"
    if facts is not None:
        path.write_text(json.dumps(facts) if not isinstance(facts, str) else facts)
    env = {"SLACK_BOT_TOKEN": "xoxb-not-a-real-token", "SLACK_CHANNEL_ID": "C0BLLFM863V",
           # The no-facts path has no facts to take a run link from and builds it from these.
           "GITHUB_SERVER_URL": "https://github.com", "GITHUB_REPOSITORY": "payabli/sdk-android",
           "GITHUB_RUN_ID": "30609394288", "PLATFORM": "Android",
           # The switch is owned by the scheduled run only; most tests are about that run.
           "LIVENESS_OWNER": "true", **env_extra}
    saved = {k: os.environ.get(k) for k in ("SLACK_BOT_TOKEN", "SLACK_CHANNEL_ID", "SLACK_MENTION_CULPRITS",
                                            "NIGHTLY_JOB_RESULT", "GITHUB_SERVER_URL", "GITHUB_REPOSITORY",
                                            "GITHUB_RUN_ID", "PLATFORM", "GITHUB_TOKEN", "GITHUB_SHA",
                                            "LIVENESS_OWNER", "GITHUB_API_URL", "GITHUB_REF_NAME",
                                            "NIGHTLY_RUN_ID", "NIGHTLY_SHA", "NIGHTLY_REF_NAME")}
    for k in saved:
        os.environ.pop(k, None)
    os.environ.update({k: v for k, v in env.items() if v is not None})
    argv = sys.argv
    sys.argv = ["nightly_slack.py", str(path)]
    buf = io.StringIO()
    try:
        with redirect_stdout(buf):
            code = mod.main()
    finally:
        sys.argv = argv
        for k, v in saved.items():
            os.environ.pop(k, None)
            if v is not None:
                os.environ[k] = v
    return code, buf.getvalue(), list(FakeSlack.calls)


MAX_LOOKUPS = 24  # MAX_LISTED_FAILURES x two distinct commit authors


class _PinnedClock:
    """The poster's `time` module with `time()` frozen, and everything else passed straight through.

    Only `post_at` arithmetic needs pinning. `time.monotonic`, which bounds the mention lookups, must stay
    real: freezing it would turn a budget that is supposed to expire into one that never does.
    """

    def __init__(self, real, at):
        self._real, self._at = real, at

    def time(self):
        return self._at

    def __getattr__(self, name):
        return getattr(self._real, name)


class _Missing(dict):
    """Stands in for an absent call so an assertion fails cleanly instead of raising.

    Every lookup returns another _Missing, so `of(calls, "x")[0]["payload"]["text"]` yields something falsy
    rather than IndexError or KeyError. A harness that raises prints no verdict, and a run with no FAIL lines
    is indistinguishable from a run that passed, which is worst in exactly the cases this harness exists for:
    comparing against older code, and sabotage runs that deliberately remove the behaviour being indexed.
    """

    def __getitem__(self, key):
        return _Missing()

    def get(self, key, default=None):
        return _Missing()

    def __contains__(self, key):
        return False

    def __bool__(self):
        return False

    def __len__(self):
        return 0

    def __iter__(self):
        return iter(())

    def splitlines(self):
        return []

    def __str__(self):
        return "<absent>"


class _Calls(list):
    def __getitem__(self, index):
        try:
            return list.__getitem__(self, index)
        except IndexError:
            return _Missing()


def of(calls, method):
    return _Calls(c for c in calls if c["method"] == method)


def before(calls, first, second):
    """True when `first` is called before `second`. Never raises: a missing call is a clean False, because
    `.index()` on an absent element kills the harness before it prints a verdict and a run with no FAIL lines
    reads as a run with no failures."""
    order = [c["method"] for c in calls]
    if first not in order or second not in order:
        return False
    return order.index(first) < order.index(second)


def posts(calls):
    return _Calls(c for c in calls if c["method"] == "chat.postMessage")


def test_poster(mod):
    print("\nPoster")
    ok_parent = [{"ok": True, "ts": "1785408441.829119", "channel": "C0BLLFM863V"}]

    # P1 a green night says nothing at all. Six of seven messages used to say "Nightly green",
    # which is what trains people to stop reading a channel. Silence is only safe because the liveness switch
    # below makes prolonged silence itself an alarm.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    green = {**FACTS_RED, "verdict": "green", "failures": []}
    code, out, calls = run_poster(mod, green)
    check("P1 green exits 0", code == 0)
    check("P1 green posts nothing to the channel", len(posts(calls)) == 0, str(len(posts(calls))))
    check("P1 green still re-arms the switch", len(of(calls, "chat.scheduleMessage")) == 1,
          str([c["method"] for c in calls]))
    check("P1 green says so in the log", "green" in out.lower() and "nothing was posted" in out, out)
    # The green rendering itself still has to be right, for the day it is needed on a mismatch. Asserted at
    # the renderer now that main() no longer posts it.
    text = mod.summary_blocks(green, "success")[0][0]["text"]["text"]
    check("P1 the green rendering is still correct",
          ":white_check_mark:" in text and "Nightly green" in text, text)

    # P2 red threads correctly
    code, out, calls = run_poster(mod, FACTS_RED)
    p = posts(calls)
    check("P2 red posts twice", len(p) == 2, str(len(p)))
    check("P2 parent has no thread_ts", "thread_ts" not in p[0]["payload"])
    check("P2 thread_ts is the parent ts", p[1]["payload"].get("thread_ts") == "1785408441.829119",
          json.dumps(p[1]["payload"].get("thread_ts")))
    parent_text = p[0]["payload"]["blocks"][0]["text"]["text"]
    thread_text = p[1]["payload"]["blocks"][0]["text"]["text"]
    check("P2 parent carries the verdict", ":red_circle:" in parent_text and "Nightly failed" in parent_text)
    check("P2 parent carries counts and coverage", "1 failed, 273 passed" in parent_text and "core 87.2%" in parent_text)
    check("P2 parent has NO failure detail", "RetryTest" not in parent_text, parent_text)
    check("P2 parent does not claim a thread", "thread" not in parent_text.lower(), parent_text)
    check("P2 parent shows failure count", "*Failures* 1" in parent_text, parent_text)
    check("P2 thread carries the test name", "RetryTest &gt; backs off" in thread_text, thread_text)
    # The run id comes from the environment now, not from the facts, so this asserts the trusted one.
    check("P2 thread links the trace",
          "<https://github.com/payabli/sdk-android/actions/runs/30609394288|stack trace>" in thread_text,
          thread_text)
    # The summary trims long traces in the middle, so the link must not promise the full one.
    check("P2 link does not promise a full trace", "full trace" not in thread_text, thread_text)
    check("P2 thread carries the culprit", "b9a8e27 Add the transport retry budget" in thread_text, thread_text)
    check("P2 thread carries the author", "Dana Rivera" in thread_text and "Sam Okafor" in thread_text, thread_text)
    check("P2 thread labels the heuristic", "heuristic" in thread_text, thread_text)
    check("P2 run link in parent context block",
          "Open the run" in p[0]["payload"]["blocks"][1]["elements"][0]["text"])
    check("P2 run link uses the trusted run id",
          "30609394288" in p[0]["payload"]["blocks"][1]["elements"][0]["text"],
          p[0]["payload"]["blocks"][1]["elements"][0]["text"])
    check("P2 fallback text set on both", bool(p[0]["payload"]["text"]) and bool(p[1]["payload"]["text"]))

    # P3 thread post refused: parent stands, run unaffected
    FakeSlack.behaviour = {"chat.postMessage": [ok_parent[0], {"ok": False, "error": "invalid_blocks"}]}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P3 thread failure still exits 0", code == 0)
    check("P3 parent was posted first", len(posts(calls)) == 2)
    check("P3 warns with the slack error code", "invalid_blocks" in out and "::warning::" in out, out)

    # P4 parent refused: no thread attempted
    FakeSlack.behaviour = {"chat.postMessage": [{"ok": False, "error": "channel_not_found"}]}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P4 parent failure exits 0", code == 0)
    check("P4 no thread attempted after parent failure", len(posts(calls)) == 1, str(len(posts(calls))))
    check("P4 warns channel_not_found", "channel_not_found" in out, out)
    # The guard that returns early on a refused parent is masked by the later missing-ts check as far as
    # call count goes, so count alone does not test it. What differs is the claim: falling through emits
    # "accepted the summary but returned no ts" for a post Slack rejected outright, which is false.
    check("P4 refused parent is not reported as accepted", "returned no ts" not in out, out)
    check("P4 refused parent does not claim a thread was posted", "not threaded" not in out, out)

    # P5 absent credentials
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, FACTS_RED, SLACK_BOT_TOKEN="")
    check("P5 absent token exits 0", code == 0)
    check("P5 absent token posts nothing", len(calls) == 0, str(calls))
    check("P5 absent token warns", "::warning::" in out and "SLACK_BOT_TOKEN" in out, out)
    code, out, calls = run_poster(mod, FACTS_RED, SLACK_CHANNEL_ID="")
    check("P5 absent channel skips too", code == 0 and len(calls) == 0)
    check("P5 token never printed", "xoxb-not-a-real-token" not in out, out)

    # P6 missing facts, test job dead: red, and names the job's own end state
    code, out, calls = run_poster(mod, None, NIGHTLY_JOB_RESULT="cancelled")
    text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    check("P6 missing facts still posts", len(posts(calls)) == 1)
    check("P6 missing facts says so", "no report" in text and "cancelled" in text, text)
    check("P6 dead test job is red", ":red_circle:" in text, text)
    check("P6 missing facts posts no thread", "thread_ts" not in posts(calls)[0]["payload"])
    # Indexed defensively on purpose. Reaching into blocks[-1]["elements"] turns a missing context block
    # into a KeyError, which kills the harness before it prints a verdict, and a run with no FAIL lines
    # reads as a run with no failures. A check that cannot fail cleanly is not a check.
    contexts = [b for b in posts(calls)[0]["payload"]["blocks"] if b.get("type") == "context"]
    check("P6 no-report message carries a run link",
          bool(contexts) and "Open the run" in contexts[0]["elements"][0]["text"],
          json.dumps(posts(calls)[0]["payload"]["blocks"]))

    # P6b missing facts after a PASSING test job. The suite was green and the gate passed, so the facts were
    # lost in transfer: both the upload and the download are non-blocking. A red circle here is a false
    # alarm, and "ended success without writing a report" is self-contradictory.
    code, out, calls = run_poster(mod, None, NIGHTLY_JOB_RESULT="success")
    text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    check("P6b green test job is not reported red", ":red_circle:" not in text, text)
    check("P6b green test job warns instead", ":warning:" in text, text)
    check("P6b does not claim the job wrote nothing",
          "without writing" not in text and "produced no usable report" not in text, text)
    check("P6b names the transfer as the cause", "did not reach this job" in text, text)
    check("P6b says the suite was green", "green" in text, text)
    check("P6b fallback does not read as a failure",
          "did not arrive" in posts(calls)[0]["payload"]["text"], posts(calls)[0]["payload"]["text"])

    # P6c no run id in the environment: the link is dropped, not half-built, and nothing raises
    code, out, calls = run_poster(mod, None, NIGHTLY_JOB_RESULT="success", GITHUB_RUN_ID="")
    blocks = posts(calls)[0]["payload"]["blocks"]
    check("P6c absent run id still posts", len(posts(calls)) == 1 and code == 0)
    check("P6c absent run id adds no context block", len(blocks) == 1, json.dumps(blocks))

    # P16 the no-report message must name the platform. Both SDKs post into one channel, and this is the
    # single path that cannot read the platform out of the facts file.
    for result in ("success", "cancelled"):
        code, out, calls = run_poster(mod, None, NIGHTLY_JOB_RESULT=result)
        text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
        check(f"P16 no-report header names the platform ({result})", "Android" in text, text)
        check(f"P16 no-report fallback names the platform ({result})",
              "Android" in posts(calls)[0]["payload"]["text"], posts(calls)[0]["payload"]["text"])
    # Absent PLATFORM falls back to the repo name rather than to nothing.
    code, out, calls = run_poster(mod, None, NIGHTLY_JOB_RESULT="success", PLATFORM="")
    text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    check("P16 absent PLATFORM falls back to the repo name", "sdk-android" in text, text)

    # P17 the mention lookup phase is bounded, so it cannot eat the step's own timeout before the thread is
    # posted. Twelve failures x two distinct authors is 24 lookups; a stalling Slack must not run them all.
    slow = {**FACTS_RED, "failures": [
        {"suite": f"com.payabli.sdk.core.T{i}", "case": "c", "label": f"T{i} > c", "detail": "d",
         "kind": "failure",
         "culprits": [{"sha": f"aaa{i}", "author": f"Author {i}", "email": f"a{i}@x", "subject": "s",
                       "what": "test"},
                      {"sha": f"bbb{i}", "author": f"Other {i}", "email": f"b{i}@x", "subject": "s",
                       "what": "Thing"}]}
        for i in range(12)]}
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    # Probed rather than assumed, so a poster without a budget reports a clean failure instead of raising
    # AttributeError and killing the run before it prints a verdict.
    if not hasattr(mod, "LOOKUP_BUDGET_SECONDS"):
        check("P17 the lookup phase has a global budget", False, "LOOKUP_BUDGET_SECONDS is not defined")
        check("P17 a spent budget stops looking up", False, "no budget to spend")
        return
    saved_budget, saved_timeout = mod.LOOKUP_BUDGET_SECONDS, mod.LOOKUP_TIMEOUT_SECONDS
    mod.LOOKUP_BUDGET_SECONDS = 0  # budget already spent: not one lookup should be attempted
    try:
        code, out, calls = run_poster(mod, slow, SLACK_MENTION_CULPRITS="true")
        lookups = [c for c in calls if c["method"] == "users.lookupByEmail"]
        thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
        check("P17 a spent budget stops looking up", len(lookups) == 0, f"{len(lookups)} lookups")
        check("P17 a spent budget still posts the thread", len(posts(calls)) == 2, str(len(posts(calls))))
        check("P17 a spent budget falls back to plain names",
              "Author 0" in thread_text and "<@" not in thread_text, thread_text)
    finally:
        mod.LOOKUP_BUDGET_SECONDS, mod.LOOKUP_TIMEOUT_SECONDS = saved_budget, saved_timeout
    check("P17 per-lookup timeout leaves room inside the 300s step bound",
          20 + MAX_LOOKUPS * mod.LOOKUP_TIMEOUT_SECONDS + 20 < 300,
          f"20 + {MAX_LOOKUPS} x {mod.LOOKUP_TIMEOUT_SECONDS} + 20")
    check("P17 the global budget bounds it regardless of failure count",
          20 + mod.LOOKUP_BUDGET_SECONDS + mod.LOOKUP_TIMEOUT_SECONDS + 20 < 300,
          f"20 + {mod.LOOKUP_BUDGET_SECONDS} + {mod.LOOKUP_TIMEOUT_SECONDS} + 20")

    # P7 unreadable / wrong schema
    code, out, calls = run_poster(mod, "{not json", NIGHTLY_JOB_RESULT="failure")
    check("P7 unreadable facts degrade to no-report", len(posts(calls)) == 1 and "no report" in
          posts(calls)[0]["payload"]["blocks"][0]["text"]["text"])
    code, out, calls = run_poster(mod, {**FACTS_RED, "schema": 99})
    check("P7 future schema refused, not half-rendered", "Unsupported nightly facts schema" in out, out)
    check("P7 future schema still announces", len(posts(calls)) == 1)

    # P8 escaping and control-sequence injection
    evil = {**FACTS_RED, "failures": [{**FACTS_RED["failures"][0],
                                       "label": "Evil<!channel>Test > a`b",
                                       "detail": "expected:<a> but was:<b> & <!here>",
                                       "culprits": [{"sha": "abc", "author": "<!everyone>", "email": "e@x",
                                                     "subject": "fix <script> & `stuff`", "what": "test"}]}],
            "run": {**FACTS_RED["run"], "ref": "feat/<!channel>`x`"}}
    code, out, calls = run_poster(mod, evil)
    p = posts(calls)
    thread_text = p[1]["payload"]["blocks"][0]["text"]["text"]
    parent_ctx = p[0]["payload"]["blocks"][1]["elements"][0]["text"]
    check("P8 no raw <! in thread", "<!" not in thread_text, thread_text)
    check("P8 no raw <! in parent context", "<!" not in parent_ctx, parent_ctx)
    check("P8 angle brackets escaped", "&lt;!channel&gt;" in thread_text, thread_text)
    check("P8 backticks neutralised in dynamic text", "a'b" in thread_text, thread_text)
    check("P8 ampersand escaped", "&amp;" in thread_text, thread_text)
    check("P8 links still intact", "|stack trace>" in thread_text, thread_text)

    # P9 truncation announces itself
    many = {**FACTS_RED, "failures": [
        {"suite": f"com.payabli.sdk.core.T{i}", "case": "c" * 120, "label": f"T{i} > " + "c" * 120,
         "detail": "d" * 300, "kind": "failure",
         "culprits": [{"sha": "abc1234", "author": "Dana Rivera", "email": "d@x",
                       "subject": "s" * 90, "what": "test"}]}
        for i in range(20)]}
    code, out, calls = run_poster(mod, many)
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P9 thread within the block limit", len(thread_text) <= 2900, str(len(thread_text)))
    check("P9 truncation announces the hidden count", "further failure(s) not listed here" in thread_text,
          thread_text[-300:])
    import re as _re
    m = _re.search(r"_(\d+) further failure", thread_text)
    listed = thread_text.count("• `")
    check("P9 hidden count is honest", m and int(m.group(1)) == 20 - listed,
          f"claims {m.group(1) if m else '?'} hidden, listed {listed} of 20")

    # P9b one single oversized entry: drops to zero entries rather than slicing
    huge = {**FACTS_RED, "failures": [{**FACTS_RED["failures"][0], "label": "X" * 400,
                                       "detail": "y" * 3000, "culprits": []}]}
    code, out, calls = run_poster(mod, huge)
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P9b oversized single entry stays within limit", len(thread_text) <= 2900, str(len(thread_text)))
    check("P9b oversized single entry announces omission", "1 further failure(s)" in thread_text, thread_text)

    # P10 mentions
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P10 mentions off by default: no lookup", not any(c["method"] == "users.lookupByEmail" for c in calls))
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P10 mentions off: plain name", "Dana Rivera" in thread_text and "<@" not in thread_text, thread_text)

    code, out, calls = run_poster(mod, FACTS_RED, SLACK_MENTION_CULPRITS="true")
    lookups = [c for c in calls if c["method"] == "users.lookupByEmail"]
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P10 mentions on: lookup called", len(lookups) == 2, str(len(lookups)))
    check("P10 mentions on: mention rendered", "<@U0LOOKUP>" in thread_text, thread_text)
    check("P10 lookup is authenticated", lookups[0]["auth"] == "Bearer xoxb-not-a-real-token")
    check("P10 email is url-encoded in the query", "email=dana%40payabli.com" in lookups[0]["path"],
          lookups[0]["path"])

    FakeSlack.behaviour = {"chat.postMessage": ok_parent, "users.lookupByEmail": {"ok": False, "error": "users_not_found"}}
    code, out, calls = run_poster(mod, FACTS_RED, SLACK_MENTION_CULPRITS="true")
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P10 lookup failure falls back to the name", "Dana Rivera" in thread_text and "<@" not in thread_text,
          thread_text)
    check("P10 lookup failure is not warned about", "users_not_found" not in out, out)

    # P10c mentions on, same email twice: cached, looked up once
    twice = {**FACTS_RED, "failures": [FACTS_RED["failures"][0],
                                       {**FACTS_RED["failures"][0], "label": "OtherTest > b"}]}
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, twice, SLACK_MENTION_CULPRITS="true")
    lookups = [c for c in calls if c["method"] == "users.lookupByEmail"]
    check("P10c lookups are cached per email", len(lookups) == 2, f"{len(lookups)} lookups for 2 distinct emails x2")

    # P10d only a case-insensitive "true" enables mentions; nothing else does
    for value, expected_on in (("true", True), ("True", True), ("TRUE", True), (" true ", True),
                               ("1", False), ("yes", False), ("false", False), ("", False), ("off", False)):
        code, out, calls = run_poster(mod, FACTS_RED, SLACK_MENTION_CULPRITS=value)
        on = any(c["method"] == "users.lookupByEmail" for c in calls)
        check(f"P10d SLACK_MENTION_CULPRITS={value!r} -> mentions {'on' if expected_on else 'off'}",
              on == expected_on, f"lookup called: {on}")

    # P11 accepted but no ts
    FakeSlack.behaviour = {"chat.postMessage": [{"ok": True, "channel": "C0BLLFM863V"}]}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P11 missing ts exits 0", code == 0)
    check("P11 missing ts posts no thread", len(posts(calls)) == 1)
    check("P11 missing ts warns", "returned no ts" in out, out)

    # P12 HTTP error and unreachable host
    FakeSlack.behaviour = {"chat.postMessage": [{"_status": 500, "ok": False, "error": "internal_error"}]}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P12 http 500 exits 0", code == 0)
    check("P12 http 500 warns", "HTTP 500" in out, out)

    dead = load_poster("http://127.0.0.1:1/api")
    code, out, calls = run_poster(dead, FACTS_RED)
    check("P12 unreachable slack exits 0", code == 0)
    check("P12 unreachable slack warns", "could not be reached" in out, out)


    # P14 the three coverage states each get their own phrasing
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, FACTS_RED)
    parent_text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    check("P14 measured renders a percentage", "core 87.2%" in parent_text, parent_text)
    check("P14 empty renders 'no classes yet'", "payin no classes yet" in parent_text, parent_text)
    check("P14 missing renders 'no report written'", "taptopay no report written" in parent_text, parent_text)
    check("P14 missing is not silently dropped", "taptopay" in parent_text, parent_text)
    check("P14 inapplicable renders as no branches, not no classes yet",
          "telemetry no branches" in parent_text, parent_text)
    check("P14 inapplicable is not conflated with empty",
          "telemetry no classes yet" not in parent_text, parent_text)
    check("P14 empty module list does not render a bare label",
          "*Coverage (line)* no modules configured" in parent_text, parent_text)

    # P15 a truncated Slack response must warn, not crash. http.client.IncompleteRead is not an OSError,
    # so a handler built from URLError and OSError alone let it escape and killed the poster.
    FakeSlack.behaviour = {"chat.postMessage": [{"ok": True, "ts": "1785408441.829119", "_truncate": True}]}
    try:
        code, out, calls = run_poster(mod, FACTS_RED)
        crashed = False
    except Exception as error:
        code, out, crashed = None, f"{type(error).__name__}: {error}", True
    check("P15 truncated response does not crash the poster", not crashed, out)
    check("P15 truncated response exits 0", code == 0, str(code))
    check("P15 truncated response warns", "could not be reached" in (out or ""), out or "")
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}

    # P18 URLs come from this job's trusted environment, never from the artifact. The facts above carry a
    # poisoned run block; a tampered value inside `<url|label>` closes the link and whatever follows is
    # parsed as mrkdwn, so `<!channel>` would broadcast from the very job that was split out to prevent it.
    # The trusted sha and ref are supplied here rather than left unset, because the absence checks below are
    # only worth something if the context block would otherwise carry the values they are checking for. With
    # no GITHUB_SHA the poisoned sha has nothing to displace, and "the poison is absent" passes on a block
    # that renders no sha at all.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, FACTS_RED, GITHUB_SHA="045eebf9c1d2", GITHUB_REF_NAME="main")
    parent = posts(calls)[0]["payload"]
    ctx = parent["blocks"][1]["elements"][0]["text"]
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P18 poisoned run url never reaches the context block", "evil.test" not in ctx, ctx)
    check("P18 poisoned run url never reaches the thread", "evil.test" not in thread_text, thread_text)
    check("P18 no raw control sequence anywhere in the parent", "<!" not in json.dumps(parent), json.dumps(parent))
    check("P18 no raw control sequence anywhere in the thread",
          "<!" not in json.dumps(posts(calls)[1]["payload"]), json.dumps(posts(calls)[1]["payload"]))
    check("P18 the trusted run id is used instead", "30609394288" in ctx, ctx)
    # The pair: the environment's sha and ref are rendered, and the artifact's are not. Either one alone
    # passes without testing the substitution.
    check("P18 the trusted sha is rendered", "045eebf" in ctx, ctx)
    check("P18 the trusted ref is rendered", "on `main`" in ctx, ctx)
    check("P18 the poisoned sha is not rendered", "aaa" not in ctx, ctx)

    # P18b the report runs from `workflow_run`, where GITHUB_* describe the reporting run and cannot be
    # overwritten, so the nightly's id, commit and branch arrive as NIGHTLY_*. Both are set here and differ,
    # so a poster reading GITHUB_* links the wrong run and fails each check.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, FACTS_RED, GITHUB_RUN_ID="11111111111", GITHUB_SHA="ffff000ffff0",
                                  GITHUB_REF_NAME="main", NIGHTLY_RUN_ID="22222222222",
                                  NIGHTLY_SHA="0a1b2c3d4e5f", NIGHTLY_REF_NAME="release/0.2.0")
    ctx = posts(calls)[0]["payload"]["blocks"][1]["elements"][0]["text"]
    check("P18b the nightly's run is linked, not the reporting run",
          "22222222222" in ctx and "11111111111" not in ctx, ctx)
    check("P18b and the nightly's commit and branch are rendered",
          "0a1b2c3" in ctx and "release/0.2.0" in ctx and "ffff000" not in ctx, ctx)

    # P19 the notification fallback is escaped too. It is rendered as mrkdwn, so a control sequence there
    # broadcasts even when every visible block is clean.
    evil_fallback = {**FACTS_RED, "platform": "Android<!channel>",
                     "suites": [{"name": "Unit<!here>", "label": "1 failed <!everyone>"}]}
    code, out, calls = run_poster(mod, evil_fallback)
    fallback = posts(calls)[0]["payload"]["text"]
    check("P19 fallback escapes the platform", "<!" not in fallback, fallback)
    check("P19 fallback escapes suite names and labels", "&lt;!here&gt;" in fallback, fallback)
    code, out, calls = run_poster(mod, None, NIGHTLY_JOB_RESULT="success", PLATFORM="X<!channel>")
    check("P19 no-report fallback escapes the platform too",
          "<!" not in posts(calls)[0]["payload"]["text"], posts(calls)[0]["payload"]["text"])

    # P20 the coverage label crossed the artifact too, and reached both the heading and the inapplicable
    # phrase raw. A tampered label restores the broadcast path the job split exists to close.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    evil_label = {**FACTS_RED, "coverage": [
        {"label": "branch<!channel>", "modules": [{"module": "core", "percent": 87.2, "state": "measured"},
                                                  {"module": "payin", "percent": None,
                                                   "state": "inapplicable"}]}]}
    code, out, calls = run_poster(mod, evil_label)
    parent_text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    check("P20 tampered coverage label does not reach the heading raw", "<!" not in parent_text, parent_text)
    check("P20 tampered label is escaped in the heading", "branch&lt;!channel&gt;" in parent_text, parent_text)
    check("P20 unknown label still renders a phrase for inapplicable",
          "payin no branch" in parent_text or "data" in parent_text, parent_text)
    check("P20 nothing raw anywhere in the payload",
          "<!" not in json.dumps(posts(calls)[0]["payload"]), json.dumps(posts(calls)[0]["payload"]))

    # P21 a measured row whose percent is not a number must not kill the poster. `:.1f` against a string
    # raises, and everything in the facts crossed a boundary the third-party action can write to.
    bad_percent = {**FACTS_RED, "coverage": [
        {"label": "branch", "modules": [{"module": "core", "percent": "not-a-number", "state": "measured"}]}]}
    try:
        code, out, calls = run_poster(mod, bad_percent)
        crashed = False
    except Exception as error:
        code, crashed, out = None, True, f"{type(error).__name__}: {error}"
    check("P21 non-numeric percent does not crash the poster", not crashed, out)
    check("P21 non-numeric percent still posts", not crashed and len(posts(calls)) >= 1)

    # P22 the verdict is reconciled against the job result. The facts are uploaded two steps before the gate,
    # so a test job that dies afterwards leaves a green artifact behind on a red run; posting that green is
    # the exact run-versus-notification disagreement this workflow exists to prevent. A tampered collector
    # arrives at the same place: it can write `green`, but it cannot make a failed step report success.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    green_facts = {**FACTS_RED, "verdict": "green", "failures": [],
                   "suites": [{"name": "Unit", "label": "all 335 passed"}]}
    code, out, calls = run_poster(mod, green_facts, NIGHTLY_JOB_RESULT="success")
    check("P22 a genuinely green run posts nothing", len(posts(calls)) == 0, str(len(posts(calls))))
    text = mod.summary_blocks(green_facts, "success")[0][0]["text"]["text"]
    check("P22 a genuinely green run still reads green", ":white_check_mark:" in text, text)
    check("P22 green run adds no mismatch note", "did not finish" not in text, text)

    for bad in ("cancelled", "failure", "timed_out"):
        code, out, calls = run_poster(mod, green_facts, NIGHTLY_JOB_RESULT=bad)
        text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
        fb = posts(calls)[0]["payload"]["text"]
        check(f"P22 green facts + job {bad} is not reported green", ":white_check_mark:" not in text, text)
        check(f"P22 green facts + job {bad} is reported red", ":red_circle:" in text, text)
        check(f"P22 the mismatch is named ({bad})", "did not finish" in text and bad in text, text)
        check(f"P22 the notification does not say green ({bad})", "green" not in fb, fb)
    # Counts are still printed, because the message is corrected rather than discarded.
    code, out, calls = run_poster(mod, green_facts, NIGHTLY_JOB_RESULT="cancelled")
    text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    check("P22 the suite counts survive the correction", "all 335 passed" in text, text)

    # P23 a malformed artifact must still produce a message. Matching the schema number is not the same as
    # being renderable: `{"schema": 4}` passed the version check and then raised KeyError, and a list root
    # raised AttributeError before any check ran, so the poster died before posting even the fallback. A
    # silent channel on a night when something is already wrong is the outcome this reporter exists to stop.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    malformed = [
        ("a list root", "[]"),
        ("a bare number", "7"),
        ("a bare string", '"nope"'),
        ("schema only", '{"schema": 4}'),
        ("suites not a list", '{"schema":4,"verdict":"red","platform":"A","suites":{},"coverage":[],"failures":[]}'),
        ("verdict not a string", '{"schema":4,"verdict":1,"platform":"A","suites":[],"coverage":[],"failures":[]}'),
        ("nested suite garbage",
         '{"schema":4,"verdict":"red","platform":"A","suites":[{}],"coverage":[],"failures":[]}'),
        ("nested coverage garbage",
         '{"schema":4,"verdict":"red","platform":"A","suites":[],"coverage":[{"label":"b"}],"failures":[]}'),
    ]
    for name, payload in malformed:
        try:
            code, out, calls = run_poster(mod, payload, NIGHTLY_JOB_RESULT="failure")
            crashed = False
        except Exception as error:
            code, out, calls, crashed = None, f"{type(error).__name__}: {error}", [], True
        check(f"P23 {name} does not crash the poster", not crashed, out)
        check(f"P23 {name} still posts something", not crashed and len(posts(calls)) == 1,
              str(len(posts(calls))) if not crashed else out)
        if not crashed:
            check(f"P23 {name} warns about it", "::warning::" in out, out)
            check(f"P23 {name} falls back to the no-report message",
                  "no report" in posts(calls)[0]["payload"]["blocks"][0]["text"]["text"],
                  posts(calls)[0]["payload"]["blocks"][0]["text"]["text"])

    # P23b a good facts file with a broken failure entry keeps the summary and loses only the detail.
    broken_detail = {**FACTS_RED, "failures": [{"label": "T > c"}]}
    try:
        code, out, calls = run_poster(mod, broken_detail)
        crashed = False
    except Exception as error:
        code, out, calls, crashed = None, f"{type(error).__name__}", [], True
    check("P23b a broken failure entry does not crash the poster", not crashed, out)
    check("P23b the summary still lands", not crashed and len(posts(calls)) >= 1)
    check("P23b only the detail is lost",
          not crashed and len(posts(calls)) == 1 and "could not be rendered" in out, out)

    # P24 modules sharing a phrase are named together, so the line stops repeating itself. Most
    # nights three of four entries are the same words; spelling each out ran to 104 characters and wrapped on
    # a phone. Every module must still be named, and COVERAGE_MODULES order must survive.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}

    def coverage_line(facts_in, label="branch"):
        code, out, calls = run_poster(mod, facts_in)
        text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
        return next(l for l in text.splitlines() if f"Coverage ({label})" in l)

    def cov(*rows):
        return {**FACTS_RED, "failures": [],
                "coverage": [{"label": "branch",
                              "modules": [{"module": m, "percent": p, "state": s} for m, p, s in rows]}]}

    today = cov(("core", 87.2, "measured"), ("payin", None, "empty"),
                ("taptopay", None, "empty"), ("telemetry", None, "empty"))
    line = coverage_line(today)
    check("P24 the repeated phrase appears once", line.count("no classes yet") == 1, line)
    check("P24 the sharing modules are named together", "payin, taptopay, telemetry no classes yet" in line, line)
    check("P24 the measured module keeps its own percentage", "core 87.2%" in line, line)
    check("P24 every module is still named",
          all(m in line for m in ("core", "payin", "taptopay", "telemetry")), line)
    check("P24 the line is shorter than spelling each out", len(line) < 100, f"{len(line)} chars: {line}")

    # Order preserved and states never merged across a different one in between.
    mixed = cov(("core", 87.2, "measured"), ("payin", None, "empty"),
                ("taptopay", None, "missing"), ("telemetry", None, "empty"))
    line = coverage_line(mixed)
    check("P24 a different state in the middle is not merged over",
          "payin no classes yet" in line and "taptopay no report written" in line
          and "telemetry no classes yet" in line, line)
    check("P24 declared module order survives",
          line.index("core") < line.index("payin") < line.index("taptopay") < line.index("telemetry"), line)
    check("P24 states are never conflated", "taptopay no classes yet" not in line, line)

    # Two modules on the same percentage must not share, because a percentage is one module's fact.
    same = cov(("core", 80.0, "measured"), ("payin", 80.0, "measured"),
               ("taptopay", None, "empty"), ("telemetry", None, "empty"))
    line = coverage_line(same)
    check("P24 equal percentages are not shared", "core 80.0% · payin 80.0%" in line, line)

    # inapplicable still gets its own phrasing and can share with its neighbours.
    inapp = cov(("core", None, "inapplicable"), ("payin", None, "empty"),
                ("taptopay", None, "empty"), ("telemetry", None, "empty"))
    line = coverage_line(inapp)
    check("P24 inapplicable keeps its phrase", "core no branches" in line, line)
    check("P24 inapplicable does not absorb the empties",
          "payin, taptopay, telemetry no classes yet" in line, line)

    # And the degenerate case still says something rather than rendering a bare label.
    empty_group = {**FACTS_RED, "failures": [], "coverage": [{"label": "branch", "modules": []}]}
    line = coverage_line(empty_group)
    check("P24 no modules still renders a phrase", "no modules configured" in line, line)

    # P25 the dead-man's switch. Green goes silent, so silence can no longer be read as health,
    # and this repo can stop silently: it is public, so scheduled workflows are auto-disabled after 60 days of
    # inactivity with no notification, and GitHub drops queued scheduled jobs under load. The switch makes
    # prolonged silence itself the alarm, on Slack's clock rather than GitHub's.
    import time as _time
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}

    for label, facts_in, expect_posts in (("green", {**FACTS_RED, "verdict": "green", "failures": []}, 0),
                                          ("red", FACTS_RED, 2)):
        code, out, calls = run_poster(mod, facts_in)
        armed = of(calls, "chat.scheduleMessage")
        check(f"P25 the switch is armed on a {label} night", len(armed) == 1, str(len(armed)))
        check(f"P25 the {label} night still posts what it should", len(posts(calls)) == expect_posts,
              f"{len(posts(calls))} posts, expected {expect_posts}")
        check(f"P25 the switch is armed before anything is cancelled ({label})",
              before(calls, "chat.scheduleMessage", "chat.scheduledMessages.list"),
              str([c["method"] for c in calls]))

    # The window: about 26 hours out, because measured scheduled runs fire 42-53 minutes late and a tighter
    # window would cry wolf nightly.
    code, out, calls = run_poster(mod, FACTS_RED)
    armed_calls = of(calls, "chat.scheduleMessage")
    post_at = armed_calls[0]["payload"].get("post_at", 0) if armed_calls else 0
    delta_h = (post_at - _time.time()) / 3600 if post_at else -1
    check("P25 the window is about 26 hours", 25.5 < delta_h < 26.5, f"{delta_h:.2f}h")
    check("P25 the window leaves room for the measured 53 minute delay", delta_h > 24 + 1,
          f"{delta_h:.2f}h")

    armed_payload = armed_calls[0]["payload"] if armed_calls else {}
    check("P25 the alarm names the platform", "Android" in json.dumps(armed_payload), json.dumps(armed_payload))
    alarm_text = (armed_payload.get("blocks") or [{}])[0].get("text", {}).get("text", "")
    # Matched case-insensitively on the substance, so a rewording does not fail the test for the wrong reason.
    lowered = alarm_text.lower()
    check("P25 the alarm says the run did not happen, not merely that it failed",
          "did not run" in lowered and "not just a red suite" in lowered, alarm_text)
    # "actions minutes" used to be the second half of this. It was removed rather than reworded: Actions is free
    # on standard runners in public repositories, so it named a cause that cannot occur here. P34 owns that now.
    check("P25 the alarm names where to look",
          "workflow is still enabled" in lowered and "githubstatus.com" in lowered, alarm_text)
    # Read at a glance, measured as scannability rather than as a character budget. A raw length bound was the
    # wrong proxy: turning the checks into a numbered list added characters while making it easier to read, so
    # the bound would have argued against the improvement. What matters is that no line is a wall and there
    # are few enough lines to take in at once.
    # `max()` on an empty sequence raises, and alarm_lines is empty whenever nothing was armed, which is
    # exactly the state a sabotage run creates. A check that cannot fail cleanly kills the harness before it
    # prints a verdict, and a run with no FAIL lines reads as a run with no failures.
    alarm_lines = [ln for ln in alarm_text.splitlines() if ln.strip()]
    check("P25 an alarm was armed at all to inspect", bool(alarm_lines), repr(alarm_text[:80]))
    check("P25 no line of the alarm is a wall of text",
          bool(alarm_lines) and max(len(ln) for ln in alarm_lines) <= 110,
          str([(len(ln), ln[:40]) for ln in alarm_lines]))
    check("P25 the alarm is few enough lines to take in at once", 0 < len(alarm_lines) <= 7,
          f"{len(alarm_lines)} lines")
    check("P25 the checks are presented as ordered steps",
          "Check, in order:" in alarm_text and "\n1." in alarm_text and "\n3." in alarm_text, alarm_text)
    # Slack documents that a scheduled message using the metadata parameter will not post, which would
    # silently disarm the switch. Asserting its absence, since that failure would be invisible.
    check("P25 no metadata parameter, which would stop it posting", "metadata" not in armed_payload,
          json.dumps(armed_payload))

    # P26 arm, then cancel. Cancelling first opens a window with no alarm pending, and a run that dies inside
    # it disarms the dead-man's switch with nothing to report that it happened. Arming first means the worst
    # case is a duplicate alarm, which is noisy and visible, rather than a missing one, which is silent.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
            {"id": "Q0OLD1", "channel": "C0BLLFM863V", "post_at": 1, "text": "[nightly-liveness:Android] old"},
            {"id": "Q0OLD2", "post_at": 2, "text": "[nightly-liveness:Android] older"}]},
    }
    code, out, calls = run_poster(mod, FACTS_RED)
    deleted = of(calls, "chat.deleteScheduledMessage")
    check("P26 every pending alarm is cancelled", len(deleted) == 2, str(len(deleted)))
    check("P26 the cancelled ids are the listed ones",
          {d["payload"]["scheduled_message_id"] for d in deleted} == {"Q0OLD1", "Q0OLD2"},
          json.dumps([d["payload"] for d in deleted]))
    check("P26 arms before cancelling, so an alarm is always pending",
          before(calls, "chat.scheduleMessage", "chat.deleteScheduledMessage"),
          str([c["method"] for c in calls]))
    check("P26 a fresh alarm is armed after cancelling", len(of(calls, "chat.scheduleMessage")) == 1)

    # P26b the sweep pages. An alarm the sweep never sees is never cancelled and fires as a false alarm, so
    # reading one page deep is a correctness bug rather than a scale nicety. Page 2 holds the only stale alarm.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "chat.scheduledMessages.list": [
            {"ok": True, "scheduled_messages": [
                {"id": "Q0FILLER", "post_at": 1, "text": "unmarked, so not ours"}],
             "response_metadata": {"next_cursor": "page2"}},
            {"ok": True, "scheduled_messages": [
                {"id": "Q0PAGE2", "post_at": 2, "text": "[nightly-liveness:Android] only on page two"}],
             "response_metadata": {"next_cursor": ""}},
        ],
    }
    code, out, calls = run_poster(mod, FACTS_RED)
    listed = of(calls, "chat.scheduledMessages.list")
    deleted = of(calls, "chat.deleteScheduledMessage")
    check("P26b follows next_cursor to a second page", len(listed) == 2, str(len(listed)))
    check("P26b the cursor is sent on the second request",
          len(listed) > 1 and "cursor=page2" in listed[1].get("path", ""),
          json.dumps([c.get("path") for c in listed]))
    check("P26b the first request sends no cursor",
          bool(listed) and "cursor=" not in listed[0].get("path", ""), str(listed[:1]))
    check("P26b an alarm only on page two is still cancelled",
          [d["payload"]["scheduled_message_id"] for d in deleted] == ["Q0PAGE2"],
          json.dumps([d["payload"] for d in deleted]))
    check("P26b an empty next_cursor stops the paging", len(listed) == 2, str(len(listed)))
    check("P26b paging does not warn on a clean sweep", "::warning::" not in out, out)

    # P26c a cursor that never empties must terminate, and must say the sweep was incomplete rather than
    # truncating in silence. A repeating cursor is the shape a malformed or buggy response takes.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [],
                                        "response_metadata": {"next_cursor": "forever"}},
    }
    code, out, calls = run_poster(mod, FACTS_RED)
    listed = of(calls, "chat.scheduledMessages.list")
    # Probed, not read. A poster with no page cap is exactly the version this check exists to fail, and
    # `mod.MAX_SWITCH_PAGES` on it raises AttributeError, which kills the run before it prints any verdict.
    cap = getattr(mod, "MAX_SWITCH_PAGES", None)
    check("P26c a page cap exists", isinstance(cap, int) and cap > 0, repr(cap))
    check("P26c a repeating cursor terminates",
          bool(cap) and 0 < len(listed) <= cap + 1, f"cap={cap!r} listed={len(listed)}")
    check("P26c the page cap is honoured exactly", len(listed) == cap, f"cap={cap!r} listed={len(listed)}")
    check("P26c an exhausted sweep still exits 0", code == 0, str(code))
    check("P26c an exhausted sweep says so rather than truncating silently",
          "::warning::" in out and "pages of scheduled messages" in out, out)
    check("P26c the report still posted despite the exhausted sweep",
          len(of(calls, "chat.postMessage")) >= 1, str([c["method"] for c in calls]))

    # P27 a Slack failure must leave the switch armed rather than silently disarmed, and must not crash.
    for label, behaviour in (
        ("list refused", {"chat.scheduledMessages.list": {"ok": False, "error": "channel_not_found"}}),
        ("list 500", {"chat.scheduledMessages.list": {"_status": 500, "ok": False, "error": "oops"}}),
        ("arming refused", {"chat.scheduleMessage": [{"ok": False, "error": "restricted_too_many"}]}),
        # Marked, or the cancel step correctly skips it and there is no refusal to warn about.
        # Marked and provably older, or the cancel correctly retains it and there is no refusal to warn about.
        ("delete refused", {"chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                                {"id": "Q1", "post_at": 1, "text": "[nightly-liveness:Android] earlier"}]},
                            "chat.deleteScheduledMessage": [{"ok": False, "error": "bad_id"}]}),
    ):
        FakeSlack.behaviour = {"chat.postMessage": ok_parent, **behaviour}
        try:
            code, out, calls = run_poster(mod, FACTS_RED)
            crashed = False
        except Exception as error:
            code, out, crashed = None, f"{type(error).__name__}: {error}", True
        check(f"P27 {label} does not crash the poster", not crashed, out)
        check(f"P27 {label} still exits 0", code == 0, str(code))
        check(f"P27 {label} warns", "::warning::" in out, out)

    # P28 a green night with no credentials must not try to arm anything.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, {**FACTS_RED, "verdict": "green", "failures": []}, SLACK_BOT_TOKEN="")
    check("P28 absent credentials arm nothing", len(calls) == 0, str([c["method"] for c in calls]))

    # P29 the commit range since the last green nightly. Rendered through the renderer, because the lookup
    # itself needs the Actions API and a token, which the harness deliberately does not provide.
    #
    # Capability-probed first. A poster without the third parameter raises TypeError, and a poster without the
    # lookup raises AttributeError, either of which would kill the run before it printed a verdict.
    import inspect as _inspect
    if len(_inspect.signature(mod.summary_blocks).parameters) < 3 or not hasattr(mod, "commits_since_last_green"):
        check("P29 the summary can render a commit range", False,
              "summary_blocks takes no since_green argument, or commits_since_last_green is absent")
        check("P30 the lookup declines to guess without a token", False, "commits_since_last_green is absent")
        return
    rng = {"base": "b9a8e27", "head": "045eebf", "count": 12,
           "url": "https://github.com/payabli/sdk-android/compare/b9a8e27...045eebf", "when": "x"}
    text = mod.summary_blocks(FACTS_RED, "success", rng)[0][0]["text"]["text"]
    check("P29 the range names the commit count", "12 commits" in text, text)
    check("P29 the range links a compare", "|b9a8e27...045eebf>" in text, text)
    check("P29 the per-file heuristic is kept alongside it",
          "Since the last green nightly" in text, text)
    one = mod.summary_blocks(FACTS_RED, "success", {**rng, "count": 1})[0][0]["text"]["text"]
    check("P29 one commit is not pluralised", "1 commit ·" in one, one)
    unknown = mod.summary_blocks(FACTS_RED, "success", {**rng, "count": None})[0][0]["text"]["text"]
    check("P29 an unknown count still links the compare", "the commits" in unknown and "compare" in unknown,
          unknown)
    absent = mod.summary_blocks(FACTS_RED, "success", None)[0][0]["text"]["text"]
    check("P29 no baseline means no line rather than a wrong one",
          "Since the last green nightly" not in absent, absent)
    check("P29 the range never reaches Slack unescaped",
          "<!" not in json.dumps(mod.summary_blocks(
              FACTS_RED, "success", {**rng, "base": "a<!channel>"})[0]),
          json.dumps(mod.summary_blocks(FACTS_RED, "success", {**rng, "base": "a<!channel>"})[0]))

    # P30 the lookup declines to guess when it has no token, so a green night costs no API calls either way.
    saved = {k: os.environ.pop(k, None) for k in ("GITHUB_TOKEN",)}
    try:
        check("P30 no token means no range rather than a guess", mod.commits_since_last_green() is None)
    finally:
        for k, v in saved.items():
            if v is not None:
                os.environ[k] = v
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}

    # P33 (PR #16 review) a failed sweep is a failed reset. Arming worked, so the old code called it success and
    # stayed silent on green; the alarm the sweep should have removed is due before the next nightly, so it fires
    # and reports a stopped nightly that did not stop. Too many pending alarms is a failure, not only too few.
    for label, behaviour in (
        ("a refused delete", {
            "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                {"id": "Q0STALE", "post_at": 1, "text": "[nightly-liveness:Android] yesterday"}]},
            "chat.deleteScheduledMessage": [{"ok": False, "error": "invalid_scheduled_message_id"}]}),
        ("an unreadable list", {"chat.scheduledMessages.list": {"ok": False, "error": "ratelimited"}}),
        ("an exhausted page walk", {
            "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [],
                                            "response_metadata": {"next_cursor": "forever"}}}),
    ):
        FakeSlack.behaviour = {"chat.postMessage": ok_parent, **behaviour}
        code, out, calls = run_poster(mod, {**FACTS_RED, "verdict": "green", "failures": []})
        posted = of(calls, "chat.postMessage")
        check(f"P33 {label} does not count as a reset, so green posts", len(posted) == 1,
              str([c["method"] for c in calls]))
        check(f"P33 {label} warns rather than claiming the switch is armed",
              "::warning::" in out and "::notice::Liveness switch armed" not in out, out)
        check(f"P33 {label} still exits 0", code == 0, str(code))
        check(f"P33 {label} still armed a fresh alarm", len(of(calls, "chat.scheduleMessage")) == 1,
              str([c["method"] for c in calls]))

    # ...and the clean case must stay silent, or the above has just disabled silent-green altogether.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
            {"id": "Q0STALE", "post_at": 1, "text": "[nightly-liveness:Android] yesterday"}]},
    }
    code, out, calls = run_poster(mod, {**FACTS_RED, "verdict": "green", "failures": []})
    check("P33 a clean sweep still means a silent green night", not of(calls, "chat.postMessage"),
          str([c["method"] for c in calls]))
    check("P33 a clean sweep says the switch is armed", "::notice::Liveness switch armed" in out, out)
    check("P33 a clean sweep did cancel the stale alarm", len(of(calls, "chat.deleteScheduledMessage")) == 1,
          str([c["method"] for c in calls]))

    # P34 (PR #16 review) the alarm must not send the reader after an inapplicable cause. GitHub documents
    # Actions as free on standard runners in public repositories, and this workflow is ubuntu-latest in a public
    # repo, so exhausted minutes cannot be the reason and checking them wastes the one read this message gets.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    _ = run_poster(mod, {**FACTS_RED, "verdict": "green", "failures": []})
    armed_now = of(_[2], "chat.scheduleMessage")
    alarm = json.dumps(armed_now[0]["payload"]) if armed_now else ""
    check("P34 the alarm does not blame Actions minutes", "minutes" not in alarm, alarm)
    check("P34 the alarm points at the Actions service status", "githubstatus.com" in alarm, alarm)
    check("P34 it still lists three things to check",
          all(f"{n}." in alarm for n in (1, 2, 3)), alarm)

    # P32 (PR #16 review) the green fallback must not run the red-only commit lookup. Green plus a refused arm
    # posts the summary as a safety net, and the lookup there spends the three Actions API calls the early green
    # decision exists to avoid, then prints a suspect range under a headline saying the nightly passed. That
    # sends someone hunting a cause that does not exist, which is worse than the wasted calls.
    #
    # The Actions API is pointed at the same fake, and it is programmed to answer plausibly, so the range would
    # render if the lookup ran. A fake that refused would make this check pass for the wrong reason.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "chat.scheduleMessage": {"ok": False, "error": "restricted_too_many"},
        "30609394288": {"workflow_id": 77},
        "runs": {"workflow_runs": [{"id": 999, "head_sha": "b9a8e27ffff"}]},
        "b9a8e27ffff...045eebf": {"status": "ahead", "total_commits": 12},
    }
    green_facts = {**FACTS_RED, "verdict": "green", "failures": []}
    code, out, calls = run_poster(mod, green_facts, GITHUB_TOKEN="ghs-fake-not-a-real-token",
                                  GITHUB_SHA="045eebf", GITHUB_REF_NAME="main",
                                  GITHUB_API_URL=mod.SLACK_API)
    posted = of(calls, "chat.postMessage")
    api_calls = [c for c in calls if "/repos/" in str(c.get("path", ""))]
    check("P32 a refused arm still posts the green summary", len(posted) == 1, str([c["method"] for c in calls]))
    check("P32 and warns that it fell back", "::warning::" in out and "could not be armed" in out, out)
    check("P32 the green fallback makes no Actions API call", not api_calls,
          json.dumps([c.get("path") for c in api_calls]))
    check("P32 no suspect range under a green headline",
          bool(posted) and "Since the last green nightly" not in json.dumps(posted[0]["payload"]),
          json.dumps(posted[0]["payload"]) if posted else "nothing posted")
    check("P32 the green fallback still exits 0", code == 0, str(code))

    # ...and the same lookup must still run on a red night, or the guard above has simply removed the feature.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "30609394288": {"workflow_id": 77},
        "runs": {"workflow_runs": [{"id": 999, "head_sha": "b9a8e27ffff"}]},
        "b9a8e27ffff...045eebf": {"status": "ahead", "total_commits": 12},
    }
    code, out, calls = run_poster(mod, FACTS_RED, GITHUB_TOKEN="ghs-fake-not-a-real-token",
                                  GITHUB_SHA="045eebf", GITHUB_REF_NAME="main",
                                  GITHUB_API_URL=mod.SLACK_API)
    posted = of(calls, "chat.postMessage")
    check("P32 a red night still looks the range up",
          [c for c in calls if "/repos/" in str(c.get("path", ""))],
          str([c.get("path") for c in calls]))
    check("P32 a red night still renders the range",
          bool(posted) and "Since the last green nightly" in json.dumps(posted[0]["payload"]),
          json.dumps(posted[0]["payload"]) if posted else "nothing posted")

    # P31 (PR #16 review) the cancel must only touch this bot's liveness alarms. SWITCH_MARKER was defined and
    # never used, so the delete cancelled every message the token had scheduled in the channel, and a comment
    # claimed otherwise. Both were defects: the wrong blast radius, and a false claim about it.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
            {"id": "Q0MINE", "post_at": 1, "text": "[nightly-liveness:Android] an earlier alarm"},
            {"id": "Q0THEIRS", "post_at": 2, "text": "a release reminder from some other automation"},
            {"id": "Q0ALSOTHEIRS", "post_at": 3, "text": ""}]},
    }
    code, out, calls = run_poster(mod, FACTS_RED)
    deleted = {d["payload"]["scheduled_message_id"] for d in of(calls, "chat.deleteScheduledMessage")}
    check("P31 an earlier liveness alarm is cancelled", "Q0MINE" in deleted, str(deleted))
    check("P31 another automation's scheduled message is left alone",
          "Q0THEIRS" not in deleted and "Q0ALSOTHEIRS" not in deleted, str(deleted))
    armed_text = of(calls, "chat.scheduleMessage")[0]["payload"]["text"]
    check("P31 the marker is actually in the scheduled text, not just a constant",
          "nightly-liveness:Android" in armed_text, str(armed_text))
    check("P31 the freshly armed alarm is not cancelled by its own run",
          "Q0ARMED" not in deleted, str(deleted))

    # P32 never zero alarms pending. Cancel-then-arm was justified as avoiding a duplicate, which had the
    # asymmetry backwards: a duplicate is one false alarm, while cancelling then failing to arm leaves the
    # silence unmonitored, which is the one state this feature exists to prevent.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent,
                           "chat.scheduleMessage": [{"ok": False, "error": "restricted_too_many"}],
                           "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                               {"id": "Q0MINE", "post_at": 1, "text": "[nightly-liveness:Android] earlier"}]}}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P32 a refused arm cancels nothing, so the old alarm survives",
          len(of(calls, "chat.deleteScheduledMessage")) == 0,
          str([c["method"] for c in calls]))
    check("P32 a refused arm is warned about", "could not be armed" in out, out)

    # P33 a green night only stays silent once an alarm is confirmed. Otherwise silence plus no alarm is the
    # unmonitored state, so it falls back to posting the green summary.
    green_f = {**FACTS_RED, "verdict": "green", "failures": []}
    FakeSlack.behaviour = {"chat.postMessage": ok_parent,
                           "chat.scheduleMessage": [{"ok": False, "error": "restricted_too_many"}]}
    code, out, calls = run_poster(mod, green_f)
    check("P33 green posts the summary when the switch cannot be armed", len(posts(calls)) == 1,
          str(len(posts(calls))))
    check("P33 and says why", "could not be armed" in out, out)
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, green_f)
    check("P33 green stays silent once the switch is confirmed", len(posts(calls)) == 0,
          str(len(posts(calls))))

    # P34 a failed report must not push the alarm out. The switch asserts the channel heard from the nightly,
    # and if the post was rejected it did not.
    FakeSlack.behaviour = {"chat.postMessage": [{"ok": False, "error": "channel_not_found"}]}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P34 a rejected report does not re-arm the switch",
          len(of(calls, "chat.scheduleMessage")) == 0, str([c["method"] for c in calls]))
    check("P34 a rejected report still exits 0", code == 0, str(code))
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    code, out, calls = run_poster(mod, FACTS_RED)
    check("P34 an accepted report does re-arm the switch",
          len(of(calls, "chat.scheduleMessage")) == 1, str([c["method"] for c in calls]))

    # P35 (PR #16 review) two overlapping runs must not delete each other's alarm. cancel-in-progress only
    # requests cancellation, so both can arm; each then lists both and, keeping only its own id, deletes the
    # other, leaving nothing pending while the later run reports success. Deleting only strictly-older alarms
    # is what closes it, because a run's own alarm always has the latest post_at.
    import time as _t
    now = int(_t.time())
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        # The other overlapping run's alarm, armed a moment later, so its post_at is *newer* than ours.
        "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
            {"id": "Q0OLDER", "post_at": now + 60, "text": "[nightly-liveness:Android] armed earlier"},
            {"id": "Q0NEWER", "post_at": now + 999999, "text": "[nightly-liveness:Android] the other run's"}]},
    }
    code, out, calls = run_poster(mod, FACTS_RED)
    deleted = {d["payload"]["scheduled_message_id"] for d in of(calls, "chat.deleteScheduledMessage")}
    check("P35 a strictly older alarm is cancelled", "Q0OLDER" in deleted, str(deleted))
    check("P35 a concurrent run's newer alarm is NOT cancelled", "Q0NEWER" not in deleted, str(deleted))

    # A tie must be retained: a duplicate is one false alarm, deleting on a tie could leave zero.
    #
    # The poster's clock is pinned for this one case, because a tie is the only assertion here that turns on
    # exact equality. Deriving the fixture from a wall clock read earlier in this function left an 8.8ms
    # window: crossing a second boundary inside it makes the poster arm one second later, the "tie" becomes
    # strictly older, production correctly deletes it and the check fails for a reason that is not a defect.
    # Measured at roughly a 1-in-110 chance per run, which a sabotage pass takes 33 times.
    pinned = int(_t.time())
    real_clock = mod.time
    mod.time = _PinnedClock(real_clock, pinned)
    try:
        FakeSlack.behaviour = {"chat.postMessage": ok_parent,
                               "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                                   {"id": "Q0TIE", "post_at": pinned + mod.SWITCH_HOURS * 3600,
                                    "text": "[nightly-liveness:Android] tie"}]}}
        code, out, calls = run_poster(mod, FACTS_RED)
    finally:
        mod.time = real_clock
    tie_deleted = {d["payload"]["scheduled_message_id"] for d in of(calls, "chat.deleteScheduledMessage")}
    check("P35 a tie on post_at is retained, not deleted", "Q0TIE" not in tie_deleted, str(tie_deleted))

    # An unreadable timestamp is retained for the same reason.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent,
                           "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                               {"id": "Q0NOPOST", "text": "[nightly-liveness:Android] no post_at"},
                               {"id": "Q0BADPOST", "post_at": "soon", "text": "[nightly-liveness:Android] bad"}]}}
    code, out, calls = run_poster(mod, FACTS_RED)
    bad_deleted = {d["payload"]["scheduled_message_id"] for d in of(calls, "chat.deleteScheduledMessage")}
    check("P35 an unreadable post_at is retained", not bad_deleted, str(bad_deleted))

    # P36 no commit range unless the compare API answered. A force-push can leave the previous success
    # incomparable, and the link would 404 too, so rendering a range would be a guess with a dead reference.
    check("P36 a range needs a real commit count",
          mod.summary_blocks(FACTS_RED, "success", None)[0][0]["text"]["text"].count(
              "Since the last green nightly") == 0)

    # P37 (PR #16 review) a green night must make no GitHub API call at all. The lookup used to be evaluated
    # while building the blocks, before the green decision, so a green night paid for up to three Actions calls
    # and discarded them, and an Actions timeout would delay re-arming the switch, which is the one thing on a
    # green night that must not be delayed. A comment claimed the opposite.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    calls_seen = []
    real_github_get = mod.github_get
    mod.github_get = lambda url, token: calls_seen.append(url) or None
    try:
        # GITHUB_SHA is required by the lookup and run_poster does not set it, so pass both through or the
        # function returns early and the red-night half of this test proves nothing.
        api_env = {"GITHUB_TOKEN": "ghs-not-real", "GITHUB_SHA": "a" * 40}
        code, out, calls = run_poster(mod, {**FACTS_RED, "verdict": "green", "failures": []}, **api_env)
        check("P37 a green night makes no GitHub API call", not calls_seen, str(calls_seen))
        check("P37 a green night still arms the switch", len(of(calls, "chat.scheduleMessage")) == 1)
        calls_seen.clear()
        code, out, calls = run_poster(mod, FACTS_RED, **api_env)
        check("P37 a red night does look up the range", bool(calls_seen), str(calls_seen))
    finally:
        mod.github_get = real_github_get
        os.environ.pop("GITHUB_TOKEN", None)

    # P38 the range is only rendered when the comparison proves ancestry. Measured against the real API:
    # a reversed pair returns status `behind` with total_commits 0, and identical returns `identical` with 0,
    # so an integer count proves nothing. Re-running an older failure after a newer success is the reversed
    # case, and rewritten history returns `diverged`.
    captured = {}
    def fake_get(url, token):
        if "/actions/runs/" in url:
            return {"workflow_id": 1}
        if "/actions/workflows/" in url:
            return {"workflow_runs": [{"id": 999, "head_sha": "b" * 40, "created_at": "x"}]}
        if "/compare/" in url:
            return captured["compare"]
        return None
    mod.github_get = fake_get
    try:
        os.environ.update({"GITHUB_TOKEN": "ghs-not-real", "GITHUB_RUN_ID": "1",
                           "GITHUB_REPOSITORY": "payabli/sdk-android", "GITHUB_SHA": "a" * 40})
        # The claim is about the rendered range, not about the return being None: `behind` and `identical` now
        # answer a comparison that came out empty, which the summary still refuses to render and the thread
        # reply reads as "no new suspects". Only `diverged` and an unanswered compare stay unknown.
        for status, total, kind in (("ahead", 12, "range"), ("behind", 0, "empty"),
                                   ("identical", 0, "empty"), ("diverged", 7, "unknown")):
            captured["compare"] = {"status": status, "total_commits": total}
            got = mod.commits_since_last_green()
            text = mod.summary_blocks(FACTS_RED, "success", got)[0][0]["text"]["text"]
            check(f"P38 status {status} {'renders a range' if kind == 'range' else 'renders none'}",
                  ("Since the last green nightly" in text) == (kind == "range"), f"{status} -> {text}")
            if kind == "unknown":
                check(f"P38 status {status} leaves ancestry unknown", got is None, f"{status} -> {got}")
            elif kind == "empty":
                check(f"P38 status {status} proves the range empty",
                      got is not None and got.get("shas") == [] and bool(got.get("empty")),
                      f"{status} -> {got}")
            else:
                check(f"P38 status {status} is a real range",
                      got is not None and not got.get("empty"), f"{status} -> {got}")
    finally:
        mod.github_get = real_github_get
        os.environ.pop("GITHUB_TOKEN", None)

    # P39 only the scheduled run may reset the switch. Resetting on every run measured "somebody ran the
    # nightly at some point", so a dead schedule could be masked indefinitely by manual dispatches or probe
    # branches, which is the exact failure the switch exists to catch. That risk grows with the number of
    # people who might dispatch it.
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    green_f = {**FACTS_RED, "verdict": "green", "failures": []}

    code, out, calls = run_poster(mod, green_f, LIVENESS_OWNER="false")
    check("P39 a dispatch does not arm the switch", len(of(calls, "chat.scheduleMessage")) == 0,
          str([c["method"] for c in calls]))
    check("P39 a dispatch does not cancel the schedule's alarm",
          len(of(calls, "chat.deleteScheduledMessage")) == 0, str([c["method"] for c in calls]))
    check("P39 a green dispatch is still silent", len(posts(calls)) == 0, str(len(posts(calls))))
    check("P39 and says why it left the switch alone", "does not own the liveness switch" in out, out)

    code, out, calls = run_poster(mod, FACTS_RED, LIVENESS_OWNER="false")
    check("P39 a red dispatch still reports", len(posts(calls)) >= 1, str(len(posts(calls))))
    check("P39 a red dispatch still leaves the switch alone",
          len(of(calls, "chat.scheduleMessage")) == 0, str([c["method"] for c in calls]))

    code, out, calls = run_poster(mod, green_f, LIVENESS_OWNER="true")
    check("P39 the scheduled run does arm it", len(of(calls, "chat.scheduleMessage")) == 1)

    # Anything but a literal true is a non-owner, so a mis-set variable fails safe by leaving the alarm armed.
    for value in ("", "1", "yes", "TRUE"):
        code, out, calls = run_poster(mod, green_f, LIVENESS_OWNER=value)
        armed = len(of(calls, "chat.scheduleMessage")) == 1
        check(f"P39 LIVENESS_OWNER={value!r} owns the switch only if it means true",
              armed == (value.lower() == "true"), f"armed={armed}")

    # P40 the marker is scoped per platform, because both platform SDKs can report into one channel. An unscoped marker would let each platform's nightly cancel the other's alarm, so each would
    # mask the other's death, which is worse than no switch because it looks like one is present.
    code, out, calls = run_poster(mod, green_f, PLATFORM="Android")
    android_text = of(calls, "chat.scheduleMessage")[0]["payload"]["text"]
    check("P40 the marker names the platform", "nightly-liveness:Android" in android_text, str(android_text))

    FakeSlack.behaviour = {"chat.postMessage": ok_parent,
                           "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                               {"id": "Q0IOS", "post_at": 1, "text": "[nightly-liveness:iOS] another platform"},
                               {"id": "Q0MINE", "post_at": 2, "text": "[nightly-liveness:Android] ours"}]}}
    code, out, calls = run_poster(mod, green_f, PLATFORM="Android")
    deleted = {d["payload"]["scheduled_message_id"] for d in of(calls, "chat.deleteScheduledMessage")}
    check("P40 the other platform's alarm is never cancelled", "Q0IOS" not in deleted, str(deleted))
    check("P40 our own older alarm still is", "Q0MINE" in deleted, str(deleted))

    # P13 two attributions on the same commit collapse to one line
    FakeSlack.behaviour = {"chat.postMessage": ok_parent}
    same = {**FACTS_RED, "failures": [{**FACTS_RED["failures"][0], "culprits": [
        {"sha": "5eee0f2", "author": "Alex Arguello", "email": "a@x", "subject": "Add the bearer decoration", "what": "test"},
        {"sha": "5eee0f2", "author": "Alex Arguello", "email": "a@x", "subject": "Add the bearer decoration", "what": "Retry"}]}]}
    code, out, calls = run_poster(mod, same)
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P13 same commit printed once", thread_text.count("5eee0f2") == 1, thread_text)
    check("P13 both subjects named on the one line", "test and `Retry` last touched by" in thread_text, thread_text)
    code, out, calls = run_poster(mod, FACTS_RED)
    thread_text = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P13 distinct commits stay on separate lines",
          "test last touched by" in thread_text and "`Retry` last touched by" in thread_text, thread_text)
    code, out, calls = run_poster(mod, same, SLACK_MENTION_CULPRITS="true")
    lookups = [c for c in calls if c["method"] == "users.lookupByEmail"]
    check("P13 merging also halves the lookups", len(lookups) == 1, str(len(lookups)))

    # P41 a culprit that was already green is reported as unchanged rather than blamed. `git log -1 -- <file>`
    # names whoever touched a file last, which for an untouched file is a commit that has passed every nightly
    # since: measured on 2026-08-12, a timing-sensitive transport test was attributed to a commit six nightlies
    # old, beside its author's name. The suspect range the summary already reports is what separates the two.
    import inspect as _inspect2
    if len(_inspect2.signature(mod.thread_blocks).parameters) < 4 or not hasattr(mod, "landed_before_last_green"):
        check("P41 a culprit outside the range is not blamed", False,
              "thread_blocks takes no since_green argument, or landed_before_last_green is absent")
        return

    inside = {"base": "b9a8e27", "head": "045eebf", "count": 2, "url": "https://x/compare", "when": "x",
              "shas": ["b9a8e27ffffffffffffffffffffffffffffffffff", "5ded50affffffffffffffffffffffffffffffff00"]}
    outside = {**inside, "shas": ["1111111ffffffffffffffffffffffffffffffffff"]}

    text_inside = mod.thread_blocks(FACTS_RED, "", False, inside)[0]["text"]["text"]
    check("P41 a culprit inside the range is still named", "last touched by" in text_inside, text_inside)
    check("P41 and is not called unchanged", "unchanged since the last green nightly" not in text_inside,
          text_inside)

    text_outside = mod.thread_blocks(FACTS_RED, "", False, outside)[0]["text"]["text"]
    check("P41 a culprit outside the range is reported as unchanged",
          text_outside.count("unchanged since the last green nightly") == 2, text_outside)
    check("P41 the unchanged line names the baseline", "`b9a8e27`" in text_outside, text_outside)
    check("P41 the unchanged line names no author",
          "Dana Rivera" not in text_outside and "Sam Okafor" not in text_outside, text_outside)
    check("P41 the unchanged line still names what was unchanged",
          "test unchanged since" in text_outside and "`Retry` unchanged since" in text_outside, text_outside)

    # No range, and a range whose commit list is short of its own count, both fall back to the sentence this
    # reporter always printed. A truncated list would otherwise read every unfetched page as an absence and
    # call every culprit unchanged.
    for label, rng in (("no range", None), ("a range with no shas", {**inside, "shas": None})):
        fallback = mod.thread_blocks(FACTS_RED, "", False, rng)[0]["text"]["text"]
        check(f"P41 {label} falls back to naming the commit", "last touched by" in fallback, fallback)

    check("P41 a truncated compare yields no sha list",
          mod.range_shas({"commits": [{"sha": "a" * 40}]}, 12) is None)
    check("P41 a complete compare yields every sha",
          mod.range_shas({"commits": [{"sha": "a" * 40}, {"sha": "b" * 40}]}, 2) == ["a" * 40, "b" * 40])
    check("P41 a compare that listed nothing yields no sha list", mod.range_shas({}, 3) is None)

    # The baseline reaches Slack from the API rather than from the facts artifact, and is escaped like
    # everything else dynamic: an unescaped one closes the code span and the rest is parsed as mrkdwn.
    poisoned = mod.thread_blocks(FACTS_RED, "", False, {**outside, "base": "a<!channel>"})
    check("P41 the baseline never reaches Slack unescaped", "<!" not in json.dumps(poisoned),
          json.dumps(poisoned))

    # End to end, through the same fake Actions API the range checks use: the compare lists one commit that is
    # neither culprit, so both files predate the last green run.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "30609394288": {"workflow_id": 77},
        "runs": {"workflow_runs": [{"id": 999, "head_sha": "b9a8e27ffff"}]},
        "b9a8e27ffff...045eebf": {"status": "ahead", "total_commits": 1,
                                  "commits": [{"sha": "9999999ffffffffffffffffffffffffffffffffff"}]},
    }
    code, out, calls = run_poster(mod, FACTS_RED, GITHUB_TOKEN="ghs-fake-not-a-real-token",
                                  GITHUB_SHA="045eebf", GITHUB_REF_NAME="main",
                                  GITHUB_API_URL=mod.SLACK_API)
    threaded = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P41 the posted thread reports the files as unchanged",
          "unchanged since the last green nightly" in threaded, threaded)
    check("P41 the posted thread blames nobody for them", "last touched by" not in threaded, threaded)
    check("P41 the range is looked up once for both readers",
          len([c for c in calls if "/compare/" in str(c.get("path", ""))]) == 1,
          str([c.get("path") for c in calls]))

    # Mentions on against the same night: nothing is looked up, because the author of a commit that has been
    # green for a week is not the person who knows, and the lookup is what turns the heuristic into a 3am ping.
    code, out, calls = run_poster(mod, FACTS_RED, SLACK_MENTION_CULPRITS="true",
                                  GITHUB_TOKEN="ghs-fake-not-a-real-token", GITHUB_SHA="045eebf",
                                  GITHUB_REF_NAME="main", GITHUB_API_URL=mod.SLACK_API)
    check("P41 an unchanged culprit is never looked up",
          not [c for c in calls if c["method"] == "users.lookupByEmail"],
          str([c["method"] for c in calls]))

    # P42 a comparison that came out empty is not the same as one that could not be made. Both used to answer
    # None, so the two cases carrying the strongest evidence that nobody is to blame, a re-run of the very
    # commit that went green and a re-run of a commit older than the green baseline, fell back to naming
    # whoever last touched the file.
    check("P42 an empty range reports every culprit as unchanged",
          mod.landed_before_last_green({"sha": "b9a8e27"}, {"base": "b9a8e27", "shas": []}),
          "an empty sha list was read as unknown")
    check("P42 an unknown range still names the commit",
          not mod.landed_before_last_green({"sha": "b9a8e27"}, {"base": "b9a8e27", "shas": None}),
          "a missing sha list was read as empty")

    # Same commit as the last green run, end to end. The lookup returns before the compare, so that call is
    # also the assertion that it never happened.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "30609394288": {"workflow_id": 77},
        "runs": {"workflow_runs": [{"id": 999, "head_sha": "045eebf"}]},
    }
    code, out, calls = run_poster(mod, FACTS_RED, SLACK_MENTION_CULPRITS="true",
                                  GITHUB_TOKEN="ghs-fake-not-a-real-token", GITHUB_SHA="045eebf",
                                  GITHUB_REF_NAME="main", GITHUB_API_URL=mod.SLACK_API)
    summary_text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    threaded = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P42 a re-run of the green commit renders no range",
          "Since the last green nightly" not in summary_text, summary_text)
    check("P42 and reports the files as unchanged",
          "unchanged since the last green nightly" in threaded, threaded)
    check("P42 and blames nobody", "last touched by" not in threaded, threaded)
    check("P42 and looks nobody up even with mentions on",
          not [c for c in calls if c["method"] == "users.lookupByEmail"], str([c["method"] for c in calls]))
    check("P42 and never asks for a compare of a commit with itself",
          not [c for c in calls if "/compare/" in str(c.get("path", ""))],
          str([c.get("path") for c in calls]))

    # A checkout older than the green baseline: every commit in it was in the tree that went green.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "30609394288": {"workflow_id": 77},
        "runs": {"workflow_runs": [{"id": 999, "head_sha": "b9a8e27ffff"}]},
        "b9a8e27ffff...045eebf": {"status": "behind", "total_commits": 0},
    }
    code, out, calls = run_poster(mod, FACTS_RED, SLACK_MENTION_CULPRITS="true",
                                  GITHUB_TOKEN="ghs-fake-not-a-real-token", GITHUB_SHA="045eebf",
                                  GITHUB_REF_NAME="main", GITHUB_API_URL=mod.SLACK_API)
    summary_text = posts(calls)[0]["payload"]["blocks"][0]["text"]["text"]
    threaded = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P42 a checkout behind the baseline renders no range",
          "Since the last green nightly" not in summary_text, summary_text)
    check("P42 and reports the files as unchanged",
          "unchanged since the last green nightly" in threaded, threaded)
    check("P42 and blames nobody", "last touched by" not in threaded, threaded)
    check("P42 and looks nobody up even with mentions on",
          not [c for c in calls if c["method"] == "users.lookupByEmail"], str([c["method"] for c in calls]))

    # Rewritten history stays unknown, so the fallback keeps naming the commit rather than clearing everyone.
    FakeSlack.behaviour = {
        "chat.postMessage": ok_parent,
        "30609394288": {"workflow_id": 77},
        "runs": {"workflow_runs": [{"id": 999, "head_sha": "b9a8e27ffff"}]},
        "b9a8e27ffff...045eebf": {"status": "diverged", "total_commits": 7},
    }
    code, out, calls = run_poster(mod, FACTS_RED, GITHUB_TOKEN="ghs-fake-not-a-real-token",
                                  GITHUB_SHA="045eebf", GITHUB_REF_NAME="main",
                                  GITHUB_API_URL=mod.SLACK_API)
    threaded = posts(calls)[1]["payload"]["blocks"][0]["text"]["text"]
    check("P42 rewritten history still names the commit", "last touched by" in threaded, threaded)
    check("P42 and claims nothing about the last green run",
          "unchanged since the last green nightly" not in threaded, threaded)


# --------------------------------------------------------------------------------------------------
# Workflows
# --------------------------------------------------------------------------------------------------
#
# The live workflows hold a client credential, and what keeps it where it belongs is how those files are
# written, which is not the same as being enforced. Any of the checks below could be undone by an edit that
# looks reasonable in isolation, and the consequence would not show up in a test run or a review diff as
# anything alarming: two of them exist because the file was written wrong and nothing said so.
#
# The checks are the list. A prose copy beside them went stale as they were added to, twice.
#
# Read with PyYAML, so the checks see the document rather than the way it happens to be written. The reader
# that stood here matched keys textually, and five rounds of review found five valid spellings it missed:
# each one left a guard examining nothing and reporting a pass. Do not reintroduce that to remove the
# dependency. It is a test harness, not the SDK, and the platform-native rule does not reach it.

# Overridable for the same reason the two scripts above are: the sabotage harness rewrites copies and points
# this at them, so a mutation is never applied to the working tree.
WORKFLOWS = Path(os.environ.get("NIGHTLY_WORKFLOWS", SDK / ".github/workflows"))

LIVE_WORKFLOWS = ("live-flows.yml", "live-qa.yml", "live-sandbox.yml")

# The card reader mirror, which holds the vendor token and mints the credential that writes the artifact
# origin. Named once, because three checks below and the path filter all have to mean the same file.
MIRROR_WORKFLOW = "card-reader-mirror.yml"
# What proposes a new reader version and opens the pull request that pins it.
PROPOSE_WORKFLOW = "card-reader-propose.yml"
QA_WORKFLOW = "qa-snapshot.yml"
RELEASE_WORKFLOW = "release.yml"
GATE_WORKFLOW = "public-surface.yml"
SOURCE_WORKFLOW = "source-branch.yml"
# What CI and the gate run on: main, and every branch a release or hotfix is cut from.
PROTECTED_BRANCHES = ["main", "release/**", "hotfix/**"]


def workflow_text(name: str) -> str:
    """The file, or empty text after failing a check that says which file is missing.

    A rename used to raise out of the harness, which prints a traceback and no FAIL lines and stops before
    every later check. That reads far too much like a clean run for something that examined nothing: the
    checks that follow are what say whether a credential is where it belongs, and none of them ran.
    """
    try:
        return (WORKFLOWS / name).read_text(encoding="utf-8")
    except OSError as error:
        check(f"W0 {name} is readable", False, f"{type(error).__name__}: {error}")
        return ""


def workflow_doc(name: str) -> dict:
    """The workflow parsed, or an empty mapping after failing a check that says why.

    Parsed rather than read line by line. The textual reader this replaces was correct for the spelling each
    file happened to use and wrong for every other spelling of the same document: quoted trigger names,
    inline comments after a key, `on:` in its shorthand forms, and the block scalar indicators `|-`, `|+`,
    `|2` and `>-`. Five rounds of review found five of those, each one a guard that examined nothing and
    reported a pass. A parser has no opinion about how the document is written.
    """
    text = workflow_text(name)
    if not text:
        return {}
    try:
        loaded = yaml.safe_load(text)
    except yaml.YAMLError as error:
        check(f"W0 {name} parses", False, f"{type(error).__name__}: {error}")
        return {}
    if not isinstance(loaded, dict):
        check(f"W0 {name} is a mapping", False, type(loaded).__name__)
        return {}
    return loaded


def trigger_keys(doc: dict) -> list[str]:
    """The triggers named by `on:`, whichever of the three forms the file uses.

    **YAML 1.1 reads a bare `on` as the boolean true**, so `doc["on"]` finds nothing in a workflow written
    the ordinary way and `doc[True]` is where the triggers are. Quoted, the key stays a string, so both are
    looked for. Getting this wrong would empty the list for every file and fail closed on the guard below,
    but it is the one thing about parsing a workflow that is not obvious from reading one.
    """
    for key in (True, "on"):
        if key not in doc:
            continue
        value = doc[key]
        if isinstance(value, dict):
            return [str(name) for name in value]
        if isinstance(value, list):
            return [str(name) for name in value]
        return [] if value is None else [str(value)]
    return []


def run_commands(step: dict) -> str:
    """A step's `run` as the words a shell would execute: no comments, and quoting removed.

    Every check that asks what a step runs is a substring match, and both halves of a shell line defeat
    one. A comment satisfies a check while the command beside it does something else, and quoting hides
    a word from it: `--prefix "maven" --version "$V"  # --prefix maven-qa` publishes to the release
    prefix while passing the check that the QA prefix is used and the check that the release one is not.

    Dropping whole lines starting `#` catches neither, because that comment is not on its own line and
    the quotes are not a comment at all. `shlex` reads both the way the shell does; a line it cannot
    parse, an unbalanced quote across a continuation, is kept whole rather than dropped.
    """
    words = []
    for line in logical_lines(str(step.get("run", ""))):
        try:
            words.extend(shell_words(line))
        except ValueError:
            words.append(line)
    return " ".join(words)


# A shell word that runs something else, so what follows it is that command's arguments and not this
# one's. `|| true` and friends are refused elsewhere; this is about where one command ends.
OPERATORS = ("&&", "||", "|", ";", "&")
# Punctuation that opens or closes a command rather than running one. A command inside it is still a
# command: `&& (upload --prefix maven)` runs the uploader, and a reader that takes `(` for the program
# name finds no uploader there and counts one invocation where the shell runs two. `$(` splits the same
# way, so a substitution's contents are read as well.
GROUPING = ("(", ")", "{", "}")


# The word, not one way of writing what follows it. `secrets.NAME`, `secrets['NAME']`,
# `toJSON(secrets)` and a `format()` around any of them are all reaches into the same context and all
# contain it; a matcher for one spelling is a list with no end, which W12's header records being learnt
# one round at a time.
SECRETS_CONTEXT = re.compile(r"\bsecrets\b")


def publisher_source() -> Path:
    """Where the uploader being tested is, which is the harness's copy while the harness is driving.

    `sabotage.py` mutates a copy and names it here, so a check reading the repository's own file is
    reading something this run is not testing and passes whatever was done to the copy. One definition
    of the path, because every reader of it has to be the same reader.
    """
    return Path(os.environ.get("NIGHTLY_PUBLISHER", SDK / ".github/scripts/publish_staging.py"))


def mints(value) -> bool:
    """Whether a `permissions` value grants the OIDC token.

    It is a mapping or the string `write-all`, which grants it outright. Reading it as a mapping either
    way raises on the string, and a traceback carries no verdict.
    """
    if isinstance(value, str):
        return value == "write-all"
    return str((value or {}).get("id-token")) == "write"


def shell_of(step: dict) -> str:
    """Every line of shell a step runs, whether it is the step's own or an action's input.

    `run:` is not the only place a suite is invoked. `reactivecircus/android-emulator-runner` takes the
    commands to run on the device as `with.script`, which is where this repository's instrumented suites
    live, and a reader that only knows about `run:` finds nothing there to object to.
    """
    parts = [str(step.get("run", ""))]
    given = step.get("with") or {}
    if isinstance(given, dict):
        parts.extend(str(given[key]) for key in ("script", "run", "cmd") if key in given)
    return "\n".join(part for part in parts if part)


def logical_lines(text: str) -> list[str]:
    """`text` split into the lines a shell reads, with a trailing backslash joining the next one.

    A physical line is not a command. `./gradlew test \\` and `|| true` are one masked command, and read
    separately the first is an unterminated escape, which tokenises to nothing, and the second is an
    operator with no command in front of it. Neither half is a finding and the whole is, so the line a
    reader is handed has to be the one the shell runs.

    The backslash and the newline are removed and nothing is put in their place, which is what the shell
    does, and what keeps `test\\` joined to `|| true` splitting on the operator rather than around it.

    Whether the newline is escaped is the parity of the run before it, not whether that run is one. Each
    pair is a literal backslash and an odd one is left over to escape the newline, so three continue the
    line where two do not. Testing for one and refusing two answers only the shortest two cases.
    """
    lines: list[str] = []
    carried = ""
    for line in text.splitlines():
        stripped = line.rstrip()
        if (len(stripped) - len(stripped.rstrip("\\"))) % 2:
            carried += stripped[:-1]
            continue
        lines.append(carried + line)
        carried = ""
    if carried:
        lines.append(carried)
    return lines


def shell_words(line: str) -> list[str]:
    """`line` split as a shell splits it, with its operators as words of their own.

    `shlex.split` separates on whitespace only, so an operator written against the word beside it stays
    inside that word: `--version "$V";python3 upload.py` yields `$V;python3`, and a reader looking for
    `;` among the words never finds one. Two commands then read as one, and the second is where a
    checked argument is replaced. `punctuation_chars` gives the operators back as tokens, keeps `&&`
    and `||` whole, and still respects quoting, so the `&` inside a quoted query string is not one.
    """
    lexer = shlex.shlex(line, posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    return list(lexer)


# One of these may stand before the program and still be running it.
INTERPRETERS = ("python3", "python", "bash", "sh", "env")
ASSIGNMENT = re.compile(r"[A-Za-z_][A-Za-z0-9_]*=")


def program_index(command: list[str]) -> int:
    """Where the program stands in `command`, past anything that only sets up running it.

    Every wrapper, not one of each: `env python3 upload.py` runs upload.py, and stopping after `env`
    reads `python3` as the program and finds no upload.py on the line at all.
    """
    head = 0
    while head < len(command) and (ASSIGNMENT.match(command[head])
                                   or command[head].rsplit("/", 1)[-1] in INTERPRETERS):
        head += 1
    return head


def commands_of(step: dict) -> list[list[str]]:
    """Every command `step` runs, from its program word onward, split as a shell would split it.

    One definition of where a command begins, because the questions asked of it are the same question:
    which commands run a named program, and whether every program can be named at all.
    """
    found: list[list[str]] = []
    for line in logical_lines(str(step.get("run", ""))):
        try:
            words = shell_words(line)
        except ValueError:
            continue
        command: list[str] = []
        for word in [*words, ";"]:
            if word not in OPERATORS and word not in GROUPING:
                command.append(word)
                continue
            head = program_index(command)
            if head < len(command):
                found.append(command[head:])
            command = []
    return found


def invocations(step: dict, program: str) -> list[list[str]]:
    """Every command in `step` that runs `program`, each split as a shell would split it.

    `run_commands` flattens a step into one string, which answers whether a term appears anywhere in it
    and not what any one command was given: `echo --prefix maven-qa` above the uploader satisfies a
    search for that term while the uploader is handed something else.

    The program has to be the word being run, not a word being passed. `echo publish_staging.py
    --prefix maven-qa` mentions it in an argument, and reading that line's flags is reading the echo's.
    A leading `VAR=value` and one interpreter may stand in front of it, because `python3 x.py` runs x.py.

    Every command and not the first: a caller that reads one is asking what a program was given while a
    second run of it goes unread, and the second is where a checked argument is replaced. Each line is
    cut at its shell operators first, so a command after `&&` is its own command rather than arguments
    to the one before it.
    """
    return [command for command in commands_of(step) if command[0].endswith(program)]


# A program word a reader cannot resolve. A glob, a variable or a substitution in that position names
# whatever it happens to expand to at run time, so a second run of a checked program hides behind any
# of them, and `eval` hides the command entirely. Teaching the reader to expand them is the list with
# no end that W12's header describes; requiring the program to be written down has an end.
UNRESOLVED = re.compile(r"[*?$`]")


def unresolved_programs(step: dict) -> list[str]:
    """The commands in `step` whose program is not a literal a reader can name.

    A `case` arm's pattern is not a command and is written in exactly the characters this objects to,
    so the one construct that produces them is tracked: between `case` and `esac`, a run of words
    closed by `)` is a pattern. Bounded, unlike expanding what a glob or a variable resolves to, and
    not an exemption for the step: a command written anywhere in it is still read.
    """
    found = []
    matching = False
    for line in logical_lines(str(step.get("run", ""))):
        try:
            words = shell_words(line)
        except ValueError:
            continue
        command: list[str] = []
        for word in [*words, ";"]:
            if word == "case":
                matching = True
            elif word == "esac":
                matching = False
            if word not in OPERATORS and word not in GROUPING:
                command.append(word)
                continue
            head = program_index(command)
            if head < len(command) and not (matching and word == ")"):
                program = command[head]
                if UNRESOLVED.search(program) or program.rsplit("/", 1)[-1] == "eval":
                    found.append(" ".join(command[head:]))
            command = []
    return found


def gradle_arguments(step: dict) -> str:
    """Every word `step` hands to Gradle, joined, and nothing a step merely mentions.

    A task name in a step's text is not a task the build runs: `echo ./gradlew :core:test` names the
    suite where a search for it finds it, and runs nothing, because the names are the echo's arguments.
    Taking them from the commands that run gradlew is what makes the difference legible.
    """
    return " ".join(" ".join(words) for words in invocations(step, "gradlew"))


def masked_commands(step: dict) -> list[str]:
    """The commands in `step` whose failure would not fail the step.

    `a || b` runs b when a fails and carries on, so the `-e` in the default `bash -e` never sees a's
    status. A test is the exception rather than the rule: `[ -n "$x" ] || missing=...` is asking a
    question, and its non-zero answer is the answer. Reading the operator rather than a list of idioms
    is what makes `|| true` and `|| echo ignored` the same finding, which as a list they are not.

    `! a` is the other way to the same place, and it needs nothing after it: the shell inverts a's
    status, so a failure becomes a success, and `-e` is documented not to apply to a command it negates.

    `a && b` is the same exemption as `a || b` and reads like the opposite, so it is worth stating why.
    `-e` does not apply to a command in an AND list other than the last, and measured under `bash -e`,
    `false && echo passed` followed by any other line leaves the script running and exiting 0. It fails
    only when the list is the script's last command, and a guarded step is not written on that promise.
    An `if` or `while` condition is exempt for the same documented reason. Both are refused rather than
    parsed: neither appears in a guarded run block today, and the narrower reading is one more grammar
    rule to get right later.

    `a &` reaches the same place by not waiting at all. An asynchronous list reports the status of
    starting the job and not of running it, so measured under `bash -e`, `false &` followed by another
    line exits 0. The suite's own status is never anybody's, since nothing waits for it.
    """
    tests = ("[", "[[", "test")
    conditions = ("if", "while", "until")
    found = []
    for line in logical_lines(shell_of(step)):
        try:
            words = shell_words(line)
        except ValueError:
            continue
        command: list[str] = []
        for word in [*words, ";"]:
            if word not in OPERATORS and word not in GROUPING:
                command.append(word)
                continue
            if command:
                head = command[0]
                asked = command[1] if len(command) > 1 else ""
                if head == "!" or head in conditions:
                    # `if [ -n "$missing" ]` is a question, the same way `[ … ] || …` is. What the
                    # exemption is for is `if ./gradlew test`, where a real command's failure is read
                    # as an answer and the step carries on.
                    if asked not in tests:
                        found.append(" ".join(command))
                elif word in ("||", "&&", "&") and head not in tests:
                    found.append(" ".join(command))
            command = []
    return found


def unstoppable(steps, label: str = "", allowed_if: tuple[str, ...] = ()) -> list[str]:
    """The steps that can fail without failing their job, each with the reason it can.

    A guard that reads task names asks what a step mentions, not whether failing it stops the job. This
    is the other half, and it belongs to every job the publish waits for and not only to the publisher:
    a suite masked in the workflow that calls this one is green by the time anything here is read.
    """
    found = []
    for step in steps:
        if not isinstance(step, dict):
            continue
        why = [f"masks `{command}`" for command in masked_commands(step)]
        text = shell_of(step)
        # A suite that never runs is not a suite that passed, and a conditional is how it never runs.
        # `if [ -n "" ]; then ./gradlew :core:test; fi` leaves every task name where a reader looking
        # for them sees them, exits 0, and runs none of them. The test exemption in `masked_commands`
        # is what makes that invisible: the condition is a question, so nothing is reported, and the
        # body is never read. So a step that runs Gradle carries no conditional at all, which is a
        # rule about where a suite may be written rather than one more thing to parse.
        if "gradlew" in text:
            words = []
            for line in logical_lines(text):
                try:
                    words.extend(shell_words(line))
                except ValueError:
                    continue
            gating = sorted({word for word in words if word in ("if", "while", "until", "case")})
            if gating:
                why.append("runs Gradle under " + ", ".join(gating))
            # The same thing one level up, where the condition is YAML rather than shell. `if: false` on
            # a suite step leaves every task name in place, skips the step, and the job succeeds having
            # run nothing. The deliberate skips are named rather than a shape being matched, because a
            # shape is what an added condition satisfies: anything not on the list is a finding, and a
            # new one is a line here for a reviewer to see.
            condition = " ".join(str(step.get("if", "")).split())
            if condition and condition not in allowed_if:
                why.append(f"runs Gradle under if: {condition}")
        if "set +e" in text:
            why.append("set +e")
        if step.get("continue-on-error"):
            why.append("continue-on-error")
        if step.get("shell"):
            why.append(f"shell: {step.get('shell')}")
        if why:
            named = step.get("name") or step.get("uses") or run_commands(step)[:30]
            found.append(f"{label}{named} ({', '.join(why)})")
    return found


def invocation(step: dict, program: str) -> list[str]:
    """The words the first command in `step` that runs `program` passes to it.

    Ask `invocations` instead wherever a second run of the program would defeat what is being checked.
    """
    found = invocations(step, program)
    return found[0] if found else []


def argument(words: list[str], flag: str) -> str | None:
    """The value given to `flag`, written either as two words or joined by `=`.

    The last occurrence and not the first, because that is the one the program receives. `argparse`
    stores each occurrence over the one before it, so `--prefix maven-qa --prefix maven` uploads to the
    release prefix while a reader taking the first reports the QA one and every check on it passes.
    """
    value = None
    for index, word in enumerate(words):
        if word == flag:
            value = words[index + 1] if index + 1 < len(words) else None
        elif word.startswith(f"{flag}="):
            value = word.split("=", 1)[1]
    return value


def steps_of(doc: dict) -> list[dict]:
    """Every step of every job, as the mappings they are."""
    steps: list[dict] = []
    for job in (doc.get("jobs") or {}).values():
        if not isinstance(job, dict):
            continue
        for step in job.get("steps") or []:
            if isinstance(step, dict):
                steps.append(step)
    return steps


def step_text(step: dict) -> str:
    """A step rendered back to YAML, for the checks that ask whether it mentions something anywhere.

    Rendered rather than searched key by key, because what those checks are about is a secret appearing in a
    step at all, and enumerating the places one could appear is the enumeration a parser exists to avoid.
    """
    return yaml.safe_dump(step, default_flow_style=False, sort_keys=False)


def run_step(step: dict, env: dict[str, str], cwd: Path | None = None) -> tuple[int, str, str]:
    """Runs a step's script the way the runner does, `bash -e -o pipefail` from the repository root, and returns
    its exit status, what it wrote to the run's page and what it wrote to its outputs. `cwd` is a synthetic
    repository for a step whose answer depends on branches and tags.

    Run rather than read, because what a line prints is the shell's decision: a single-quoted or escaped
    variable, or an echo redirected elsewhere inside a group appended to the page, names the variable and
    prints none of it.
    """
    scratch = Path(tempfile.mkdtemp(dir=SCRATCH))
    page, outputs = scratch / "summary", scratch / "outputs"
    page.touch()
    outputs.touch()
    try:
        status = subprocess.run(["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", str(step.get("run", ""))],
                                cwd=cwd or SDK, capture_output=True, text=True, timeout=60,
                                env={**os.environ, **env, "GITHUB_STEP_SUMMARY": str(page), "GITHUB_OUTPUT": str(outputs)}
                                ).returncode
    except subprocess.TimeoutExpired:
        # A status rather than the exception, so a step that hangs fails its checks instead of ending the run.
        status = 124
    return status, page.read_text(), outputs.read_text()


def script_lines(step: dict) -> list[str]:
    """The commands in a step's `script` input, which is what the emulator action is handed."""
    return meaningful_lines((step.get("with") or {}).get("script"))


def meaningful_lines(body) -> list[str]:
    """The lines of a block body, without the blanks and comments the action itself drops."""
    if not isinstance(body, str):
        return []
    return [line.strip() for line in body.splitlines() if line.strip() and not line.strip().startswith("#")]


FLAVOR_CREATE = re.compile(r"""create\(\s*["']([A-Za-z0-9_]+)["']\s*\)""")
# What AGP writes for a module with product flavors: the build type, then `flavors`, then the flavor. A bare
# variant name such as `withTelemetryDebug` is the shape that read as plausible and matched nothing.
FLAVORED_RESULTS = re.compile(r"[A-Za-z0-9]+/flavors/([A-Za-z0-9_]+)")


def product_flavors(module: str) -> set[str]:
    """The flavors a module declares, read from its own build file rather than listed here.

    A copy of the names in this file is the thing that drifts, and it would drift in the same commit that
    broke the workflow: the check below exists to notice a module list that no longer matches the build, so
    it has to read the build. A module with no `productFlavors` block returns nothing, which is the answer
    for :core and :payin.
    """
    try:
        text = (SDK / module / "build.gradle.kts").read_text(encoding="utf-8")
    except OSError:
        return set()
    opening = re.search(r"productFlavors\s*\{", text)
    if not opening:
        return set()
    # Balanced to its own closing brace, so a `create(...)` belonging to some other block is not read as a
    # flavor. Scanning to the first `}` would stop inside the first flavor.
    start = opening.end() - 1
    depth = 0
    for index in range(start, len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return set(FLAVOR_CREATE.findall(text[start:index]))
    return set()


CONNECTED_TASK = re.compile(r":([A-Za-z0-9_-]+):connected([A-Za-z0-9]*)AndroidTest")


def expected_results_entries(script: str) -> tuple[set[str], list[str]]:
    """The `INSTRUMENTED_MODULES` entries the instrumented step's own gradle tasks imply.

    Derived from the tasks rather than listed here, because the two things that have to agree are the tasks
    that run and the directories the collector checks, and a list in this file agrees with neither. Compared
    against a shape instead, `release/flavors/withTelemetry` passes while the step runs Debug, and a module
    dropped from the value is simply not checked by anything.

    Returns the entries the tasks imply, and any task whose variant no declared flavor accounts for, which is
    reported rather than skipped: an unresolved task means this function no longer understands the build, and
    silently expecting nothing for it is how the comparison stops covering it.
    """
    expected: set[str] = set()
    unresolved: list[str] = []
    for module, variant in CONNECTED_TASK.findall(script):
        flavors = product_flavors(module)
        if not variant or not flavors:
            # `connectedAndroidTest` names no variant, and a module with no product flavors writes one
            # results directory whatever the task is called, so the entry carries no segment and the
            # collector's `**` fallback matches it.
            expected.add(module)
            continue
        # Longest match, so a flavor that is a prefix of another cannot claim the other's task.
        flavor = max((name for name in flavors if variant.startswith(name[:1].upper() + name[1:])),
                     key=len, default="")
        if not flavor:
            unresolved.append(f"{module}:{variant}")
            continue
        build_type = variant[len(flavor):]
        expected.add(f"{module}:{build_type[:1].lower() + build_type[1:]}/flavors/{flavor}")
    return expected, unresolved


LIVE_POSTER = Path(os.environ.get("NIGHTLY_LIVE_POSTER", SDK / ".github/scripts/live_slack.py"))


def load_live_poster(base_url=None):
    """`live_slack.py`, which imports `nightly_slack`, so its directory has to be importable.

    `base_url` redirects Slack at the fake. It has to be set on `nightly_slack` rather than here: this module
    imports `slack_post` by name, and that function reads `SLACK_API` out of the module it was defined in, so
    rebinding a name in this one would leave the real host in use and the tests posting nowhere they can see.
    """
    sys.path.insert(0, str(LIVE_POSTER.parent))
    try:
        spec = importlib.util.spec_from_file_location("live_slack", LIVE_POSTER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        if base_url:
            sys.modules["nightly_slack"].SLACK_API = base_url
        return mod
    finally:
        sys.path.pop(0)


LIVE_XML_PASS = ('<testsuite name="s" tests="1"><testcase classname="a.b.PayInLiveFlowsInstrumentedTest" '
                 'name="capturingACard"/></testsuite>')
LIVE_XML_FAIL = ('<testsuite name="s" tests="1"><testcase classname="a.b.PayInLiveFlowsInstrumentedTest" '
                 'name="capturingACard"><failure message="code=PAYMENT_DECLINED"/></testcase></testsuite>')
# Results that arrived and carry no test case, which is what an excluded suite leaves behind. Distinct from
# an empty directory, which is what a lost artifact leaves, and `flows` cannot tell them apart on its own.
LIVE_XML_NO_CASES = '<testsuite name="s" tests="0" failures="0" errors="0" skipped="0"></testsuite>'


def run_live_poster(mod, xml, **env_extra):
    """Drive `live_slack.main()` against a results directory and report what reached Slack."""
    FakeSlack.calls = []
    tmp = Path(tempfile.mkdtemp(dir=SCRATCH))
    if xml is not None:
        (tmp / "TEST-live.xml").write_text(xml)
    keys = ("SLACK_BOT_TOKEN", "SLACK_CHANNEL_ID", "LIVE_ENVIRONMENT", "LIVE_JOB_RESULT", "PLATFORM",
            "LIVENESS_OWNER", "GITHUB_SERVER_URL", "GITHUB_REPOSITORY", "GITHUB_RUN_ID")
    env = {"SLACK_BOT_TOKEN": "xoxb-not-a-real-token", "SLACK_CHANNEL_ID": "C0BLLFM863V",
           "LIVE_ENVIRONMENT": "sandbox", "LIVE_JOB_RESULT": "success", "PLATFORM": "Android",
           "LIVENESS_OWNER": "true", "GITHUB_SERVER_URL": "https://github.com",
           "GITHUB_REPOSITORY": "payabli/sdk-android", "GITHUB_RUN_ID": "30609394288", **env_extra}
    saved = {k: os.environ.get(k) for k in keys}
    for k in keys:
        os.environ.pop(k, None)
    os.environ.update({k: v for k, v in env.items() if v is not None})
    argv = sys.argv
    sys.argv = ["live_slack.py", str(tmp)]
    buf = io.StringIO()
    try:
        with redirect_stdout(buf):
            code = mod.main()
    finally:
        sys.argv = argv
        for k in keys:
            os.environ.pop(k, None)
        for k, v in saved.items():
            if v is not None:
                os.environ[k] = v
    return code, buf.getvalue(), list(FakeSlack.calls)


def test_live_reporting(mod, nightly):
    """Silent on green, and the alarm is what makes that silence safe to read.

    Posting on green used to be this reporter's liveness signal: two messages a day, and their absence noticed
    by a person. Going quiet without arming an alarm would have removed the signal and left nothing in its
    place, which is the single failure the nightly's switch exists to prevent.
    """
    FakeSlack.behaviour = {}

    code, out, calls = run_live_poster(mod, LIVE_XML_PASS)
    posts = [c for c in calls if c["method"] == "chat.postMessage"]
    armed = [c for c in calls if c["method"] == "chat.scheduleMessage"]
    check("L9 a green run posts nothing", posts == [], str([p["payload"].get("text") for p in posts]))
    check("L9 and still arms the alarm", len(armed) == 1, str(len(armed)))
    check("L9 and says why the channel is quiet", "liveness alarm" in out, out)
    check("L9 and does not fail the run", code == 0, str(code))

    code, out, calls = run_live_poster(mod, LIVE_XML_FAIL)
    posts = [c for c in calls if c["method"] == "chat.postMessage"]
    armed = [c for c in calls if c["method"] == "chat.scheduleMessage"]
    check("L10 a red run posts", len(posts) >= 1, str(len(posts)))
    check("L10 and arms the alarm too, since the schedule did run", len(armed) == 1, str(len(armed)))

    # A dispatch is not evidence of a schedule, so it must not vouch for one. Both colours: a red dispatch
    # still reports, and a green one is the case that would otherwise reach the reset and push the alarm out
    # over a schedule that had already stopped.
    _, _, calls = run_live_poster(mod, LIVE_XML_FAIL, LIVENESS_OWNER="false")
    check("L11 a red run that does not own the switch arms nothing",
          [c for c in calls if c["method"] == "chat.scheduleMessage"] == [], str(len(calls)))
    check("L11 but still reports the failure",
          len([c for c in calls if c["method"] == "chat.postMessage"]) >= 1, str(len(calls)))

    _, out, calls = run_live_poster(mod, LIVE_XML_PASS, LIVENESS_OWNER="false")
    check("L11 a green run that does not own the switch arms nothing",
          [c for c in calls if c["method"] == "chat.scheduleMessage"] == [],
          str([c["method"] for c in calls]))
    check("L11 and posts nothing either", [c for c in calls if c["method"] == "chat.postMessage"] == [],
          str([c["method"] for c in calls]))
    check("L11 and says which of the two reasons it was quiet for",
          "does not own the liveness alarm" in out, out)

    # The markers are matched as substrings when stale alarms are swept, so one containing another would let
    # the longer one's run delete the shorter one's alarm.
    qa = mod.switch_marker("Android", "qa")
    sandbox = mod.switch_marker("Android", "sandbox")
    # Under the platform the nightly actually runs as. `platform_name()` falls back to the repository name
    # when PLATFORM is unset, which this harness does not set, so reading it here compared the live markers
    # against `nightly-liveness:sdk-android` while production arms `nightly-liveness:Android`. A live marker
    # of `nightly-liveness:Android:qa` passed that comparison and would have deleted the nightly's alarm.
    saved_platform = os.environ.get("PLATFORM")
    os.environ["PLATFORM"] = "Android"
    try:
        nightly_marker = nightly.switch_marker()
    finally:
        os.environ.pop("PLATFORM", None)
        if saved_platform is not None:
            os.environ["PLATFORM"] = saved_platform
    # Pinned rather than merely derived, so an identity that starts depending on the environment again fails
    # here instead of quietly making the comparison below vacuous.
    check("L12 the nightly marker is the one production arms",
          nightly_marker == "nightly-liveness:Android", nightly_marker)
    check("L12 the two environments have different markers", qa != sandbox, f"{qa} {sandbox}")
    check("L12 and neither contains the other", qa not in sandbox and sandbox not in qa, f"{qa} {sandbox}")
    check("L12 and neither contains the nightly's, nor it theirs",
          nightly_marker not in qa and nightly_marker not in sandbox
          and qa not in nightly_marker and sandbox not in nightly_marker,
          f"{qa} {sandbox} {nightly_marker}")

    _, _, calls = run_live_poster(mod, LIVE_XML_PASS, LIVE_ENVIRONMENT="qa")
    armed = [c for c in calls if c["method"] == "chat.scheduleMessage"]
    fallback = armed[0]["payload"].get("text", "") if armed else ""
    check("L12 the armed alarm carries its own environment's marker", qa in fallback, fallback)
    # The marker is what the sweep matches; the subject is what a person reads at 3am. Dropping the subject
    # leaves an alarm that names the nightly while the live flows are the thing that stopped.
    heading = ((armed[0]["payload"].get("blocks") or [{}])[0].get("text", {}).get("text", "")) if armed else ""
    check("L12 and names the live flows rather than the nightly", "live flows (qa)" in fallback, fallback)
    check("L12 in the heading a responder reads, not only the fallback",
          "live flows (qa)" in heading and "nightly" not in heading, heading)

    # L13 a reset that did not take is not a reset. Staying silent on the strength of an alarm that was
    # refused, or of a sweep that left an older one in flight, produces exactly the unmonitored silence this
    # replaced: nothing in the channel and nothing watching for its absence. The nightly covers the same
    # three shapes at P33.
    ok_post = [{"ok": True, "ts": "1785408441.829119", "channel": "C0BLLFM863V"}]
    for label, behaviour in (
        ("a refused arm", {"chat.scheduleMessage": [{"ok": False, "error": "invalid_time"}]}),
        ("a refused delete", {
            "chat.scheduledMessages.list": {"ok": True, "scheduled_messages": [
                {"id": "Q0STALE", "post_at": 1, "text": "[live-liveness:Android:sandbox] yesterday"}]},
            "chat.deleteScheduledMessage": [{"ok": False, "error": "invalid_scheduled_message_id"}]}),
        ("an unreadable list", {"chat.scheduledMessages.list": {"ok": False, "error": "ratelimited"}}),
    ):
        FakeSlack.behaviour = {"chat.postMessage": ok_post, **behaviour}
        code, out, calls = run_live_poster(mod, LIVE_XML_PASS)
        posted = [c for c in calls if c["method"] == "chat.postMessage"]
        check(f"L13 {label} falls back to posting the green summary", len(posted) == 1,
              str([c["method"] for c in calls]))
        check(f"L13 {label} warns rather than claiming the alarm is armed",
              "::warning::" in out and "the liveness alarm is armed" not in out, out)
        check(f"L13 {label} still exits 0", code == 0, str(code))

    # The clean case has to stay silent, or the three above have disabled silent-green rather than guarded it.
    FakeSlack.behaviour = {"chat.postMessage": ok_post}
    _, out, calls = run_live_poster(mod, LIVE_XML_PASS)
    check("L13 and a clean reset is still silent",
          [c for c in calls if c["method"] == "chat.postMessage"] == [] and "alarm is armed" in out, out)

    # L14 the alarm asserts the channel heard from this run. A report that never landed must not push it out
    # another day, because the pushed-out alarm is what would have said so.
    FakeSlack.behaviour = {"chat.postMessage": [{"ok": False, "error": "channel_not_found"}]}
    _, _, calls = run_live_poster(mod, LIVE_XML_FAIL)
    check("L14 a red run whose report was refused does not reset the alarm",
          [c for c in calls if c["method"] == "chat.scheduleMessage"] == [],
          str([c["method"] for c in calls]))
    FakeSlack.behaviour = {}

    def first_block_text(call) -> str:
        blocks = call["payload"].get("blocks") or []
        return str(((blocks[0] if blocks else {}).get("text") or {}).get("text", ""))

    # L15 the verdict has to be in the block, not only in `text`. Slack renders `blocks` whenever they are
    # present and falls back to `text` for a notification, so an icon living only there never reaches the
    # channel: every live post arrived without one, a red run was indistinguishable from a green one, and ten
    # consecutive daily failures read as a routine status line. Asserting `text` alone is what missed it, so
    # both are asserted and the block is the one that matters.
    _, _, calls = run_live_poster(mod, LIVE_XML_FAIL)
    posted = [c for c in calls if c["method"] == "chat.postMessage"]
    check("L15 a red run posts something to read", bool(posted), str([c["method"] for c in calls]))
    if posted:
        check("L15 and the block carries the red verdict", ":red_circle:" in first_block_text(posted[0]),
              first_block_text(posted[0]))
        check("L15 and so does the notification fallback",
              ":red_circle:" in str(posted[0]["payload"].get("text", "")),
              str(posted[0]["payload"].get("text", "")))

    # The green summary reaches the channel only when the alarm could not be armed, which is L13's case. It
    # is also the only way to assert "distinguishable" rather than "carries an icon".
    FakeSlack.behaviour = {"chat.postMessage": ok_post,
                           "chat.scheduleMessage": [{"ok": False, "error": "invalid_time"}]}
    _, _, calls = run_live_poster(mod, LIVE_XML_PASS)
    posted = [c for c in calls if c["method"] == "chat.postMessage"]
    # Asserted before the conditional, or a regression that stops posting the green summary altogether takes
    # the comparison with it and this case passes having examined nothing.
    check("L15 a refused alarm still posts the green summary", bool(posted),
          str([c["method"] for c in calls]))
    if posted:
        green = first_block_text(posted[0])
        check("L15 a green post carries the other verdict in its block",
              ":white_check_mark:" in green and ":red_circle:" not in green, green)
    FakeSlack.behaviour = {}

    # L16 a job that died before any flow ran. "No results written" is a statement about the artifact, so it
    # sent the reader after a lost upload while the cause went unnamed on ten consecutive qa runs whose token
    # server never started. The job result is what tells the two situations apart, so it decides first.
    _, _, calls = run_live_poster(mod, None, LIVE_JOB_RESULT="failure")
    posted = [c for c in calls if c["method"] == "chat.postMessage"]
    check("L16 a job that wrote nothing still posts", bool(posted), str([c["method"] for c in calls]))
    if posted:
        parent = first_block_text(posted[0])
        check("L16 and names the job result rather than the missing artifact",
              "the job reported failure" in parent and "no results written" not in parent, parent)
        threaded = [c for c in posted if c["payload"].get("thread_ts")]
        check("L16 and the thread carries the cause", bool(threaded),
              str([c["payload"].get("text") for c in posted]))
        if threaded:
            body = str(threaded[0]["payload"].get("text", ""))
            check("L16 and the cause names what ended the job", "ended `failure`" in body, body)
            # And claims nothing about how far it got. `Live flows` carries no `continue-on-error`, so a
            # refused flow fails the job after writing its results, and the upload that would have carried
            # them runs `if: always()` and is allowed to fail. So results that were written and then lost
            # reach here identically to a job that stopped before any flow ran, and saying it stopped first
            # would be false of the more interesting of the two.
            check("L16 and does not claim the job stopped before a flow wrote anything",
                  "before any flow wrote" not in body and "run log" in body, body)

    # A job that succeeded and carried no flow is the case "no results written" does describe, and it has two
    # causes that must not be merged. `flows` counts test cases, so an empty directory and a results file with
    # no case in it look identical to it; the upload and the download are both non-blocking in
    # `live-flows.yml`, so the empty directory is as likely to be a lost artifact as an excluded suite.
    # Reporting a lost artifact as a deliberate exclusion is the same mistake as the headline naming the
    # artifact instead of the job.
    _, _, calls = run_live_poster(mod, None, LIVE_JOB_RESULT="success")
    posted = [c for c in calls if c["method"] == "chat.postMessage"]
    check("L16 a green job whose results never arrived still posts", bool(posted),
          str([c["method"] for c in calls]))
    if posted:
        parent = first_block_text(posted[0])
        check("L16 and still says no results were written", "no results written" in parent, parent)
        threaded = [c for c in posted if c["payload"].get("thread_ts")]
        body = str(threaded[0]["payload"].get("text", "")) if threaded else "no thread"
        check("L16 and its thread names the transfer rather than claiming an exclusion",
              bool(threaded) and "non-blocking" in body and "excluded" not in body, body)

    # Results that did arrive and carried nothing. This is the only case that can claim an exclusion, because
    # the file is the evidence the suites were reached at all.
    _, _, calls = run_live_poster(mod, LIVE_XML_NO_CASES, LIVE_JOB_RESULT="success")
    posted = [c for c in calls if c["method"] == "chat.postMessage"]
    check("L16 a results file carrying no flow still posts", bool(posted),
          str([c["method"] for c in calls]))
    if posted:
        threaded = [c for c in posted if c["payload"].get("thread_ts")]
        body = str(threaded[0]["payload"].get("text", "")) if threaded else "no thread"
        check("L16 and its thread says the suites were excluded rather than lost",
              bool(threaded) and "excluded" in body, body)


def test_live_summary(mod):
    """`summarize` is the boundary between a failure message and a chat channel.

    The live flows submit a card and a bank account, and the assertion text around them is not written with a
    channel in mind. What stops a submitted value reaching one is this function emitting only what it matched,
    so widening the pattern by accident is the failure worth catching, and it is invisible in a diff.
    """
    # The values a failure message can carry, in one string, with a reportable code beside them so the
    # summary is not empty for the wrong reason.
    leaky = ('junit.framework.ComparisonFailure: expected:<Approved> but was:<Declined for 4111111111111111 '
             'held by QA Tester, acct 1234567890, token abc-secret-xyz> code=PAYMENT_DECLINED')
    summary = mod.summarize(leaky)
    check("L1 the classification survives", "ComparisonFailure" in summary, summary)
    check("L1 the wire code survives", "code=PAYMENT_DECLINED" in summary, summary)
    for secret in ("4111111111111111", "QA Tester", "1234567890", "abc-secret-xyz"):
        check(f"L1 {secret!r} does not reach the channel", secret not in summary, summary)

    # The runner writes this one capitalised, and the pattern carried it in lower case once.
    started = "ComposeTimeoutException: No compose hierarchies found in the app"
    check("L2 the capitalised phrase is reportable", "No compose hierarchies" in mod.summarize(started),
          mod.summarize(started))

    # The status is an `Int` at its source, so anything else under that key is not a status and the value
    # shape for identifiers does not have to cover it.
    numeric = "httpStatus=500 code=X"
    check("L2 a numeric status is reportable", "httpStatus=500" in mod.summarize(numeric), mod.summarize(numeric))
    lettered = "httpStatus=abcdefghij code=X"
    check("L2 a status that is not a number is not", "abcdefghij" not in mod.summarize(lettered),
          mod.summarize(lettered))

    # An identifier is matched exactly, so a message writing CODE= is not reportable and cannot carry the
    # text beside it through.
    wrong_case = "CODE=leaked 4111111111111111"
    check("L3 a wrong-case identifier is not reportable", "4111111111111111" not in mod.summarize(wrong_case),
          mod.summarize(wrong_case))
    check("L3 and says so rather than going empty", "no reportable detail" in mod.summarize(wrong_case),
          mod.summarize(wrong_case))

    check("L4 a message with nothing reportable points at the artifact",
          "read the results artifact" in mod.summarize("Payment for QA Tester failed at step 3"))
    check("L4 an empty message does the same", "read the results artifact" in mod.summarize(""))

    # Deduplicated and in order, so a message repeating a code does not repeat it in the channel.
    check("L5 repeats are collapsed, order kept",
          mod.summarize("code=X httpStatus=500 code=X") == "code=X httpStatus=500",
          mod.summarize("code=X httpStatus=500 code=X"))

    # Bounded, because a failure message is not: the thread post is capped separately and this is the value
    # that goes into it.
    check("L6 the summary is bounded", len(mod.summarize("code=A " * 400)) <= 300,
          str(len(mod.summarize("code=A " * 400))))

    # The thread post's own bound. A list cut through the middle of a line reads as the whole list, which is
    # the failure mode: the reader cannot tell a report of three failures from a report of thirty.
    many = [mod.Flow("PayInLiveFlowsInstrumentedTest", f"flow{index}", "code=A " * 40) for index in range(60)]
    body = mod.thread_body(many)
    check("L7 the thread post is bounded", len(body) <= mod.SLACK_TEXT_LIMIT, str(len(body)))
    check("L7 it says how many it dropped", "further failure(s) not listed here" in body, body[-120:])
    check("L7 and every line it kept is whole",
          all(line.startswith(("•", "_")) for line in body.splitlines()),
          body.splitlines()[-1])

    few = [mod.Flow("SampleWalkthroughTest", "one", "code=B")]
    check("L7 a list that fits carries no notice", "not listed here" not in mod.thread_body(few),
          mod.thread_body(few))

    # The case the loop drops to nothing on: one failure longer than the limit, which a parameterized test
    # name reaches. The notice is then the whole message, and it was arriving under a blank line.
    huge = mod.thread_body([mod.Flow("PayInLiveFlowsInstrumentedTest", "x" * 3200, "code=A")])
    check("L8 a single oversized failure leaves the notice alone", huge.splitlines() == [
        "_1 further failure(s) not listed here; see the run._"], repr(huge))


def test_workflows():
    for name in LIVE_WORKFLOWS:
        text = workflow_text(name)
        keys = trigger_keys(workflow_doc(name))
        check(f"W1 {name} has triggers at all", bool(keys), f"{keys}")
        # pull_request_target is the dangerous one and the easy one to add by mistake: it runs against a
        # fork's head with the base repository's secrets available.
        check(f"W1 {name} cannot be triggered by a pull request",
              not any(key.startswith("pull_request") for key in keys), f"{keys}")
        # The same question asked of the raw text, because the check above trusts one library to agree with
        # what Actions does with the file. Cheap, and these files have no other use for the word.
        check(f"W1 {name} does not mention a pull request trigger anywhere",
              "pull_request" not in text,
              next((line.strip() for line in text.splitlines() if "pull_request" in line), ""))

    # Going quiet on green is only safe while something watches the silence, and nothing in the reporter can
    # arm the alarm if the workflow never names an owner. That failure is invisible: the channel looks the
    # same either way until the day a schedule stops.
    def liveness_owner(name: str) -> str:
        found = ""
        for job in (workflow_doc(name).get("jobs") or {}).values():
            for step in job.get("steps") or []:
                named = (step.get("env") or {}).get("LIVENESS_OWNER")
                if named is not None:
                    found = str(named)
        return found

    # Both conditions, joined by `and`. Asserting only that the two words appear somewhere passes on
    # `schedule || default_branch`, which makes every dispatch on the default branch an owner: a manual run
    # would then push the alarm out over a schedule that had already stopped, which is the one thing this
    # flag exists to prevent. Checked for the nightly too, whose identical expression had no assertion.
    # The nightly's report runs on `workflow_run`, so it reads the triggering run's event and branch.
    for name, event, branch in (("live-flows.yml", "github.event_name", "github.ref_name"),
                                ("nightly-report.yml", "github.event.workflow_run.event",
                                 "github.event.workflow_run.head_branch")):
        owner = " ".join(liveness_owner(name).split())
        check(f"W8 {name} names who owns the liveness alarm", bool(owner), str(owner))
        operands = [part.strip() for part in owner.replace("${{", "").replace("}}", "").split("&&")]
        check(f"W8 {name} requires both conditions rather than either",
              "||" not in owner and len(operands) == 2, owner)
        check(f"W8 {name} owns it only on a scheduled run",
              any(f"{event} == 'schedule'" in part for part in operands), owner)
        check(f"W8 {name} owns it only on the default branch",
              any(f"{branch} ==" in part and "default_branch" in part for part in operands), owner)
        # Spelled out because the operator is the whole meaning: `!=` on both sides passes every check above
        # while making each non-scheduled run an owner, which is the inversion of what the flag is for.
        check(f"W8 {name} compares for equality rather than inequality", "!=" not in owner, owner)

    # W8b the nightly's report is main's: it runs on `workflow_run` after the Nightly, downloads that run's
    # facts, and hands the poster that run's id, commit and branch, since GITHUB_* describe the report's own run.
    report_doc = workflow_doc("nightly-report.yml")
    report_on = (report_doc.get(True) if True in report_doc else report_doc.get("on")) or {}
    check("W8b nightly-report.yml runs after the Nightly completes, and on nothing else",
          set(report_on) == {"workflow_run"}
          and (report_on.get("workflow_run") or {}).get("workflows") == ["Nightly"]
          and (report_on.get("workflow_run") or {}).get("types") == ["completed"], f"{report_on}")
    report_steps = steps_of(report_doc)
    fetched = [step.get("with") or {} for step in report_steps if "download-artifact" in str(step.get("uses", ""))]
    check("W8b and downloads the facts of the run that triggered it",
          len(fetched) == 1 and " ".join(str(fetched[0].get("run-id", "")).split())
          == "${{ github.event.workflow_run.id }}", f"{fetched}")
    posting = [step for step in report_steps if "nightly_slack.py" in run_commands(step)]
    handed = {key: " ".join(str(value).split()) for key, value in ((posting[0].get("env") or {}) if posting else {}).items()}
    check("W8b and hands the poster the nightly's run, commit and branch",
          handed.get("NIGHTLY_RUN_ID") == "${{ github.event.workflow_run.id }}"
          and handed.get("NIGHTLY_SHA") == "${{ github.event.workflow_run.head_sha }}"
          and handed.get("NIGHTLY_REF_NAME") == "${{ github.event.workflow_run.head_branch }}"
          and handed.get("NIGHTLY_JOB_RESULT") == "${{ github.event.workflow_run.conclusion }}", f"{handed}")
    check("W8b and nightly.yml no longer posts to Slack itself",
          "SLACK_BOT_TOKEN" not in workflow_text("nightly.yml"), "")

    # A check that never runs on the file it guards is not a check. `scripts.yml` is path-filtered, so
    # every workflow asserted about above has to match one of those patterns, on both the pull request and
    # the push. W8 was added for `nightly.yml` while that file was outside the filter, so the assertion and
    # its two mutations could not have run on the change that broke them.
    guarded = ("live-flows.yml", "live-qa.yml", "live-sandbox.yml", "nightly.yml", "nightly-report.yml", "sonar.yml",
               MIRROR_WORKFLOW,
               "ci.yml", QA_WORKFLOW, RELEASE_WORKFLOW, GATE_WORKFLOW, SOURCE_WORKFLOW)
    harness = workflow_doc("scripts.yml")
    triggers = next((harness[key] for key in (True, "on") if isinstance(harness.get(key), dict)), {})
    for event in ("pull_request", "push"):
        patterns = ((triggers.get(event) or {}).get("paths")) or []
        check(f"W9 scripts.yml filters on paths for {event}", bool(patterns), str(patterns))
        for name in guarded:
            target = f".github/workflows/{name}"
            check(f"W9 and runs for {name} on {event}",
                  any(fnmatch.fnmatch(target, str(pattern)) for pattern in patterns), str(patterns))

    # This repository names sandbox and production and no other environment, in the SDK, in the sample app
    # and in the token server's allow-list. A caller for any other environment carries its origin, and it
    # carries it as a repository variable: an origin is an address rather than a credential, and a literal
    # here would put back exactly what leaving it out is for.
    #
    # Nothing else catches a literal. The run goes green against the right service and the address sits in
    # the file, which is the state this whole arrangement exists to prevent.
    for name, environment, carried in (("live-qa.yml", "qa", True), ("live-sandbox.yml", "sandbox", False)):
        called = ((workflow_doc(name).get("jobs") or {}).get(environment) or {}).get("with") or {}
        check(f"W1 {name} names the environment it is for", called.get("environment") == environment,
              f"{called}")
        origin = str(called.get("api-origin", ""))
        check(f"W1 {name} carries an origin exactly when the checkout does not name its environment",
              bool(origin) is carried, f"{called}")
        if carried:
            check(f"W1 {name} takes that origin from a repository variable",
                  "vars." in origin and "secrets." not in origin, origin)
            check(f"W1 {name} writes no origin of its own", "http" not in origin, origin)

    # The origins this repository may carry, anywhere in a live workflow. An environment the checkout does
    # not name arrives as a variable, so its host appearing in the text is the leak, whichever line holds it.
    #
    # A hostname, not the bare domain: prose says "a payabli.com origin" and means the rule rather than an
    # address. What is being looked for is a labelled host, which is what a request can be sent to.
    CARRIED_HOSTS = ("api-sandbox.payabli.com", "api.payabli.com")
    for name in LIVE_WORKFLOWS:
        hosts = [
            host for host in re.findall(r"[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.payabli\.com",
                                        workflow_text(name))
            if host not in CARRIED_HOSTS
        ]
        check(f"W1 {name} names no Payabli origin beyond the two the checkout carries",
              not hosts, " | ".join(sorted(set(hosts))))

    # The one thing about parsing a workflow that is not obvious from reading one: YAML 1.1 reads a bare
    # `on` as the boolean true, so a lookup by the string finds nothing at all.
    bare = trigger_keys(yaml.safe_load("on:\n  pull_request:\n    branches: [main]\n"))
    check("W1 a bare on: key is found despite YAML reading it as a boolean", bare == ["pull_request"],
          f"{bare}")
    quoted = trigger_keys(yaml.safe_load('"on": ["pull_request"]'))
    check("W1 and a quoted one, which stays a string", quoted == ["pull_request"], f"{quoted}")

    reusable = workflow_doc("live-flows.yml")
    reusable_text = workflow_text("live-flows.yml")
    steps = steps_of(reusable)
    check("W2 the reusable workflow has steps", len(steps) > 3, f"{len(steps)}")

    # Which step names the credential, which is what these can see. It is not isolation: the server the
    # credential starts is backgrounded and outlives its step, so every later step on that runner can reach
    # it, and live-flows.yml says so where it starts the thing. What this catches is the credential being
    # written into a step that had no business naming it.
    #
    # Both halves, because the credential is the pair: a regression that moved only the client id would
    # otherwise pass, and an id alone is enough to matter beside a secret that leaks another way.
    rendered = [(step, step_text(step)) for step in steps]
    # The credential is read from ci-protected under the run's suffix, `PAYABLI_CLIENT_SECRET_<suffix>`.
    for half, read in (("client-secret", "secrets[format('PAYABLI_CLIENT_SECRET_"),
                       ("client-id", "secrets[format('PAYABLI_CLIENT_ID_")):
        holding = [step for step, body in rendered if read in body]
        check(f"W2 exactly one step is given the {half}", len(holding) == 1,
              f"{len(holding)} steps: " + " | ".join(str(step.get('name', '?')) for step in holding))
        if holding:
            check(f"W2 and the {half} goes to the step that runs the token server",
                  "server.mjs" in str(holding[0].get("run", "")), str(holding[0].get("name", "?")))

    emulator = [(step, body) for step, body in rendered
                if "android-emulator-runner" in str(step.get("uses", ""))]
    check("W3 the emulator steps are found", len(emulator) == 2, f"{len(emulator)}")
    check("W3 no emulator step is given the client secret",
          not any("PAYABLI_CLIENT_SECRET" in body or "PAYABLI_CLIENT_ID" in body for _, body in emulator))
    # The address is what replaced the credential, so its absence would mean the tests fall back to whatever
    # the build compiled in rather than reaching the server this workflow started. Read as a key of the step's
    # environment, so renaming it to anything else is an absence rather than a near miss.
    check("W3 the live step is given the token host",
          any("PAYABLI_LIVETEST_TOKEN_HOST" in (step.get("env") or {}) for step, _ in emulator))

    check("W4 no live setting is passed as a gradle argument",
          "-Ppayabli.liveTest." not in reusable_text,
          next((line.strip() for line in reusable_text.splitlines() if "-Ppayabli.liveTest." in line), ""))

    # The emulator action splits its `script` input on newlines and runs each resulting line as its own
    # `sh -c`, so a trailing backslash joins nothing: the command runs without its arguments and the
    # arguments run as a command. Invisible in review, and these workflows have no pull request trigger, so
    # nothing else would find it before a scheduled run did.
    #
    # Guarded before it is read, as the step list is. A loop over nothing runs no checks and reports a pass.
    # No line of any emulator script continues, including the AVD step's one-liner. The textual reader could
    # not see that one at all, because it is a plain `script:` value rather than a block, which is the shape
    # of gap a parser closes without being told about it.
    for step, _ in emulator:
        for line in script_lines(step):
            check("W5 no line of an emulator script continues onto the next",
                  not line.endswith("\\"), line)

    # The step that runs the tests, identified the way W3 identifies it, so this cannot drift onto the other.
    live = [step for step, _ in emulator if "PAYABLI_LIVETEST_TOKEN_HOST" in (step.get("env") or {})]
    check("W5 the live step was found", len(live) == 1, f"{len(live)}")
    commands = [line for step in live for line in script_lines(step)]
    check("W5 the live script runs two suites", len(commands) == 2, f"{commands}")
    # `./gradlew` as the command, not as text on the line. Asserting only that the line contains it passes
    # on `echo ./gradlew ...` and on `true # ./gradlew ...`, which run neither suite and leave this green
    # with the behaviour removed.
    for line in commands:
        check("W5 every line of the live script executes gradlew",
              line.strip().startswith("./gradlew "), line)

    # An origin may carry a port, which `GenerateExtraEnvironments` accepts because an origin is a scheme, a
    # host and a port. The two consumers want different halves of it: the base URL needs the port and the
    # allow-list must not have it, because example-server checks a request against `URL.hostname`. A run that
    # got this wrong would be green here and refuse every upstream call, naming the host rather than the line.
    server = next((step for step in steps if "server.mjs" in str(step.get("run", ""))), None)
    check("W2 the token server step was found", server is not None)
    for step in [server] if server else []:
        script = str(step.get("run", ""))
        check("W2 the allowed host is taken without the port", "%%:*}" in script, "no port strip")
        # Position, because presence alone passes wherever the guard sits, including inside the origin
        # branch, where a caller that supplied an origin never reaches it and runs both real-transaction
        # suites. Over the code lines only: a comment naming API_ORIGIN is not a read of it, and comparing
        # against the whole text made this fail on the comment that explains the guard.
        code = "\n".join(line for line in script.splitlines() if not line.strip().startswith("#"))
        refusal = "production is not run by this workflow"
        check("W2 the token server refuses production", refusal in code, "no production refusal in code")
        if refusal in code and "API_ORIGIN" in code:
            check("W2 and refuses it before anything reads the origin",
                  code.index(refusal) < code.index("API_ORIGIN"),
                  "the refusal sits after the first read of API_ORIGIN")
        check("W2 and the base URL keeps the whole origin",
              'PAYABLI_API_BASE_URL="$API_ORIGIN/api"' in script, "base url not taken from the origin")
        # Run 40999428148: a secret the caller did not pass is an empty string and GitHub says nothing, so
        # the server started without an entry point. Run, each value empty in turn, with the others set.
        # The refusal has to come before the server starts, so a run that reached it would hang here.
        filled = {"ENVIRONMENT": "sandbox", "API_ORIGIN": "", "PAYABLI_CLIENT_ID": "id",
                  "PAYABLI_CLIENT_SECRET": "secret", "PAYABLI_ENTRY": "entry"}
        status, _, _ = run_step({"run": script.split("nohup node", 1)[0] + "exit 0\n"}, filled)
        check("W2 the token server starts when every value is set", status == 0, f"status={status}")
        for empty in ("PAYABLI_CLIENT_ID", "PAYABLI_CLIENT_SECRET", "PAYABLI_ENTRY"):
            status, _, _ = run_step({"run": script.split("nohup node", 1)[0] + "exit 0\n"},
                                    {**filled, empty: ""})
            check(f"W2 the token server refuses an empty {empty} before it starts", status == 1,
                  f"status={status}")

    # Both suites run on every environment, and the same origin the token server got configures both. A run
    # that carried the environment for one and not the other would report a pay-in run against one service
    # beside a sample app that had silently fallen back to another.
    #
    # Guarded on the step having been found. Indexing an empty list raises, and a harness that raises prints
    # no failure line at all, which reads exactly like a pass.
    for step in live:
        live_env = step.get("env") or {}
        extras = str(live_env.get("PAYABLI_SDK_EXTRAENVIRONMENTS", ""))
        check("W5 the live step adds the run's environment to the SDK",
              "inputs.api-origin" in extras and "inputs.environment" in extras, extras)
        offered = str(live_env.get("PAYABLI_DEMO_EXTRAENVIRONMENTS", ""))
        check("W5 and offers it in the sample app as well", "inputs.environment" in offered, offered)

    # An expression is substituted into a script before any of it runs, so a value that closes its own quote
    # runs as a command with this job's secrets in the environment. Values reach a script as variables.
    #
    # Every line of the body, comments included. Substitution does not care whether the shell would run the
    # line, and Actions echoes the script it substituted into the log, so an expression parked behind a `#`
    # is interpolated just the same. Dropping comments is right where the emulator action drops them itself,
    # which is the check above, and wrong here.
    # The mirror is held to this too. Its only input is a version typed into a dispatch form, and its own
    # comment says that value reaches the script through the environment for exactly this reason.
    for name in LIVE_WORKFLOWS + (MIRROR_WORKFLOW, PROPOSE_WORKFLOW):
        bodies = [str(step.get("run", "")) for step in steps_of(workflow_doc(name))]
        offending = [line.strip() for body in bodies for line in body.splitlines() if "${{" in line]
        check(f"W6 {name} interpolates no expression inside a run script",
              not offending, " | ".join(offending))

    behind_comment = yaml.safe_load(
        "on:\n  workflow_dispatch:\njobs:\n  j:\n    steps:\n      - name: one\n"
        "        run: |\n          # ${{ secrets.client-secret }}\n          echo hi\n"
    )
    hidden = [line.strip() for step in steps_of(behind_comment)
              for line in str(step.get("run", "")).splitlines() if "${{" in line]
    check("W6 an expression behind a shell comment is still found", bool(hidden), f"{hidden}")
    # The same guard as W5, on the file that has run steps at all: nothing found means the check above
    # examined nothing rather than found nothing wrong.
    check("W6 the run scripts were found", any(step.get("run") for step in steps))

    # A suite that succeeded having discovered no tests writes no results, so the step stays green and only
    # the Slack message says otherwise. The guard has to name each module: one silent suite is invisible in a
    # total the other one fills.
    guard = next((step for step in steps if "wrote no instrumented results" in str(step.get("run", ""))), None)
    check("W7 the reusable workflow refuses a suite that wrote no results", guard is not None)
    if guard is not None:
        named = str((guard.get("env") or {}).get("INSTRUMENTED_MODULES", ""))
        for module in ("payin", "example"):
            check(f"W7 and it names {module}", module in named.split(), named)

    # W10 nightly.yml's own module list, held to the directory layout AGP writes rather than to a name that
    # merely looks like a variant. Nothing else can hold it. The collector is handed the segment after the
    # colon and interpolates it into a glob, so it cannot tell a wrong path from a module that wrote nothing,
    # and the collector's own cases supply their module list as a test parameter, so they move their input to
    # match whatever the code does. That is why `example:withTelemetryDebug` survived review, matched nothing
    # on every real runner, and left the nightly red for fourteen nights from 2026-08-28 while its tests
    # passed. Both sources here are real: the workflow, and the module's own build file.
    collect = next((step for step in steps_of(workflow_doc("nightly.yml"))
                    if "nightly_report.py" in str(step.get("run", ""))), None)
    check("W10 nightly.yml has a step that collects the report", collect is not None)
    if collect is not None:
        raw = str((collect.get("env") or {}).get("INSTRUMENTED_MODULES", ""))
        entries = [entry.strip() for entry in raw.split(",") if entry.strip()]
        check("W10 and it names the modules its instrumented step ran", bool(entries), raw)
        by_module: dict[str, list[str]] = {}
        for entry in entries:
            module, _, variant = entry.partition(":")
            by_module.setdefault(module, []).append(variant)
        for module, variants in sorted(by_module.items()):
            flavors = product_flavors(module)
            if not flavors:
                # One results directory, so no segment to name. A segment here would be read as a path and
                # match nothing, the same failure from the other direction.
                check(f"W10 {module} declares no flavors and names no results directory",
                      variants == [""], f"{variants}")
                continue
            matches = [FLAVORED_RESULTS.fullmatch(variant) for variant in variants]
            for variant, matched in zip(variants, matches):
                check(f"W10 {module}:{variant or '(none)'} is a results directory, not a variant name",
                      matched is not None, variant)
            check(f"W10 and every flavor {module} declares is named",
                  {matched.group(1) for matched in matches if matched} == flavors,
                  f"named={sorted(m.group(1) for m in matches if m)} declared={sorted(flavors)}")

        # The shape checks above accept any build type and say nothing about which modules are named, so
        # `release/flavors/withTelemetry` satisfies them while the step runs Debug, and a module dropped from
        # the value is not checked by anything. The tasks the step runs are what the value has to agree with,
        # so they are what it is compared against.
        instrumented = next((step for step in steps_of(workflow_doc("nightly.yml"))
                             if step.get("id") == "instrumented"), None)
        check("W10 nightly.yml has the instrumented step the value describes", instrumented is not None)
        script = str(((instrumented or {}).get("with") or {}).get("script", ""))
        check("W10 and that step runs connected tests", bool(CONNECTED_TASK.search(script)), script[:200])
        implied, unresolved = expected_results_entries(script)
        check("W10 every connected task resolves against its module's flavors", not unresolved,
              f"{unresolved}")
        check("W10 and the module list is exactly what those tasks imply", set(entries) == implied,
              f"named={sorted(entries)} implied={sorted(implied)}")

    # W11 the mirror's two authorities, which is why it has two jobs. A fetch-only run reads the vendor feed
    # and publishes nothing, so it has no use for a credential that can write the origin.
    #
    # A step cannot withhold it. A job that skips `configure-aws-credentials` behind an `if` still holds
    # `id-token: write`, the role ARN and repository-controlled code, which is everything needed to request
    # the OIDC token directly and assume the role the environment subject trusts. Permissions are granted
    # per job, so the boundary is a job, and these checks are what say it still is.
    mirror = workflow_doc(MIRROR_WORKFLOW)
    jobs = {name: job for name, job in (mirror.get("jobs") or {}).items() if isinstance(job, dict)}
    check(f"W11 {MIRROR_WORKFLOW} splits fetching from publishing", set(jobs) == {"fetch", "mirror"},
          f"{sorted(jobs)}")

    # A job that grants nothing inherits the workflow's grant, so a token at the top would reach both jobs
    # and every check below would still pass.
    top = mirror.get("permissions") or {}
    check("W11 the workflow grants no OIDC token for a job to inherit",
          str(top.get("id-token", "none")) == "none", f"{top}")

    for name, want in (("fetch", "none"), ("mirror", "write")):
        job = jobs.get(name) or {}
        granted = job.get("permissions") or {}
        check(f"W11 the {name} job grants id-token: {want}", str(granted.get("id-token")) == want,
              f"{granted}")
        # Both jobs, because the environment is the required reviewer as well as the OIDC subject, and a
        # fetch that ran unapproved would still be spending the vendor token on demand from any ref.
        check(f"W11 and the {name} job runs against the reviewed environment",
              job.get("environment") == "card-reader-mirror", str(job.get("environment")))

    conditions = {name: str(job.get("if", "")).replace("${{", "").replace("}}", "").strip()
                  for name, job in jobs.items()}
    check("W11 the fetch job runs only on a fetch-only dispatch",
          conditions.get("fetch") == "inputs.fetch_only", conditions.get("fetch", ""))
    check("W11 and the publishing job only when it is not one",
          conditions.get("mirror") == "!inputs.fetch_only", conditions.get("mirror", ""))

    # The input decides which job runs and nothing inside one. A step that branches on it grants nothing
    # less, and reads as defence while the job around it carries the same authority.
    stepwise = [str(step.get("name", step.get("uses", "?"))) for step in steps_of(mirror)
                if "fetch_only" in str(step.get("if", ""))]
    check("W11 no step decides on the input, since the job is what carries the authority",
          not stepwise, " | ".join(stepwise))

    # What the fetch job may not name. `--fetch-only` needs GPR_TOKEN and nothing else — the script reads no
    # AWS variable on that path — so any of these appearing there is the credential coming back in.
    fetch_text = "".join(step_text(step) for step in (jobs.get("fetch") or {}).get("steps") or [])
    for forbidden in ("configure-aws-credentials", "ROLE_ARN", "AWS_"):
        check(f"W11 the fetch job does not name {forbidden}", forbidden not in fetch_text,
              next((line.strip() for line in fetch_text.splitlines() if forbidden in line), ""))

    # And that each job runs the script the way its name says, so the two are not accidentally identical.
    for name, wanted in (("fetch", True), ("mirror", False)):
        runs = " ".join(str(step.get("run", "")) for step in (jobs.get(name) or {}).get("steps") or [])
        check(f"W11 the {name} job invokes the publisher", "mirror_card_reader.py" in runs, runs[:120])
        check(f"W11 and passes --fetch-only: {wanted}", ("--fetch-only" in runs) is wanted, runs[:200])

    # The push that publishes a merged pin. The environment's branch policy is what stops a branch from
    # publishing its own copy of the script, so the trigger names only the branches that policy admits, and
    # only the file whose change is a new pin.
    on = mirror.get(True) or mirror.get("on") or {}
    check(f"W11 {MIRROR_WORKFLOW} runs on a dispatch and on a push, nothing else",
          set(on) == {"push", "workflow_dispatch"}, f"{sorted(on)}")
    push = on.get("push") or {}
    check("W11 and the push is limited to main and release branches",
          push.get("branches") == ["main", "release/**"], f"{push.get('branches')}")
    check("W11 and to the pinned list's file",
          push.get("paths") == [".github/scripts/mirror_card_reader.py"], f"{push.get('paths')}")
    mirror_runs = " ".join(str(step.get("run", "")) for step in (jobs.get("mirror") or {}).get("steps") or [])
    check("W11 and a push, which carries no version, mirrors every pinned one", "--all" in mirror_runs,
          mirror_runs[:200])

    # The propose workflow keeps the same split for a different pair of authorities: the vendor token, and
    # a token that can push a branch. Neither job needs both, and neither needs an OIDC token at all.
    propose = workflow_doc(PROPOSE_WORKFLOW)
    pjobs = {name: job for name, job in (propose.get("jobs") or {}).items() if isinstance(job, dict)}
    check(f"W11 {PROPOSE_WORKFLOW} splits fetching from opening the pull request",
          set(pjobs) == {"fetch", "pr"}, f"{sorted(pjobs)}")
    pon = propose.get(True) or propose.get("on") or {}
    check(f"W11 {PROPOSE_WORKFLOW} runs only on a dispatch", set(pon) == {"workflow_dispatch"}, f"{sorted(pon)}")
    ptop = propose.get("permissions") or {}
    check(f"W11 {PROPOSE_WORKFLOW} grants no OIDC token for a job to inherit",
          str(ptop.get("id-token", "none")) == "none", f"{ptop}")
    for name in ("fetch", "pr"):
        job = pjobs.get(name) or {}
        granted = job.get("permissions") or {}
        check(f"W11 the propose {name} job grants id-token: none", str(granted.get("id-token")) == "none",
              f"{granted}")
        check(f"W11 and the propose {name} job runs against the reviewed environment",
              job.get("environment") == "card-reader-mirror", str(job.get("environment")))
    check("W11 the pull request is opened only after the fetch", (pjobs.get("pr") or {}).get("needs") == "fetch",
          str((pjobs.get("pr") or {}).get("needs")))
    texts = {name: "".join(step_text(step) for step in (pjobs.get(name) or {}).get("steps") or [])
             for name in ("fetch", "pr")}
    check("W11 the propose fetch job runs --propose",
          "mirror_card_reader.py" in texts["fetch"] and "--propose" in texts["fetch"], texts["fetch"][:200])
    for forbidden in ("CARD_READER_APP", "create-github-app-token", "GH_TOKEN", "AWS_"):
        check(f"W11 the propose fetch job does not name {forbidden}", forbidden not in texts["fetch"],
              next((line.strip() for line in texts["fetch"].splitlines() if forbidden in line), ""))
    for forbidden in ("GPR_TOKEN", "mirror_card_reader.py --", "AWS_"):
        check(f"W11 the propose pr job does not name {forbidden}", forbidden not in texts["pr"],
              next((line.strip() for line in texts["pr"].splitlines() if forbidden in line), ""))


    # W12 No secret reaches the third-party emulator action.
    #
    # Held by where the action runs, not by reading what each value evaluates to. Every earlier version of
    # this check scanned expressions for ways of reaching a secret, and every round of review found another:
    # a bare reference, index notation, `toJSON(secrets)`, a fallback, a quoted `}}` inside `format()`, and a
    # value an earlier step exported to `$GITHUB_ENV`. That list has no end. What does have one is the job
    # graph: the action runs only in a job that never mentions the secrets context, needs no job that does,
    # and downloads nothing.
    THIRD_PARTY = "android-emulator-runner"
    PINNED = re.compile(r"^[^@]+@[0-9a-f]{40}(\s|$)")

    def rendered(node) -> str:
        return yaml.safe_dump(node or {}, default_flow_style=False, sort_keys=False)

    def needs_of(job: dict) -> list[str]:
        needs = job.get("needs") or []
        return [needs] if isinstance(needs, str) else [str(item) for item in needs]

    for name in ("ci.yml", "nightly.yml"):
        doc = workflow_doc(name)
        jobs = {jn: job for jn, job in (doc.get("jobs") or {}).items() if isinstance(job, dict)}
        # Guarded before it is read. A loop over no jobs runs no checks and reports a pass.
        check(f"W12 {name} has jobs to examine", bool(jobs), str(list(jobs)))
        bodies = {jn: rendered(job) for jn, job in jobs.items()}
        runners = sorted(jn for jn, body in bodies.items() if THIRD_PARTY in body)
        holders = {jn for jn, body in bodies.items() if SECRETS_CONTEXT.search(body)}
        # Both asserted present, or every rule below passes on a file that stopped running the action or
        # renamed the credential.
        check(f"W12 {name} runs the third-party emulator action", bool(runners), str(list(jobs)))
        check(f"W12 {name} has a job holding the card reader credential",
              any("PAYABLI_MAVEN_PW_PROD" in bodies[jn] for jn in holders), str(sorted(holders)))

        # Inherited by every job while appearing in none of them.
        workflow_env = rendered(doc.get("env"))
        check(f"W12 {name} names no secret in its workflow-level env",
              not SECRETS_CONTEXT.search(workflow_env), workflow_env.strip())

        for jn in runners:
            check(f"W12 the {name} job {jn}, which runs {THIRD_PARTY}, never mentions the secrets context",
                  jn not in holders,
                  " | ".join(line.strip() for line in bodies[jn].splitlines() if SECRETS_CONTEXT.search(line)))
            upstream, pending = set(), list(needs_of(jobs[jn]))
            while pending:
                needed = pending.pop()
                if needed not in upstream:
                    upstream.add(needed)
                    pending.extend(needs_of(jobs.get(needed) or {}))
            check(f"W12 and {jn} needs no job that holds a secret, directly or through another",
                  not upstream & holders, " | ".join(sorted(upstream & holders)))
            downloads = [str(step.get("name") or step.get("uses")) for step in jobs[jn].get("steps") or []
                         if isinstance(step, dict) and "download-artifact" in str(step.get("uses", ""))]
            check(f"W12 and {jn} downloads no artifact", not downloads, " | ".join(downloads))

        # Everything that runs in a job holding a secret can reach what an earlier step leaves behind, so a
        # moving tag there is a standing offer to whoever can retag. Asked of every job that mentions the
        # context at all, including one that scopes its secret to a single step.
        for jn in sorted(holders):
            uses = [str(jobs[jn].get("uses"))] if jobs[jn].get("uses") else []
            uses += [str(step.get("uses")).strip() for step in jobs[jn].get("steps") or []
                     if isinstance(step, dict) and step.get("uses")]
            # A reference beginning `./` is a workflow in this repository, versioned with the commit that
            # runs it. There is no tag to move and no third party to move it, so a SHA would name the
            # commit it already is.
            unpinned = [ref for ref in uses if not ref.startswith("./") and not PINNED.match(ref)]
            check(f"W12 every action in the {name} job {jn}, which holds a secret, is pinned to a commit",
                  not unpinned, " | ".join(unpinned))

    # W13 the results archive a test job hands to `verdict`. The collector globs module paths, so the archive
    # has to keep them, and a job that wrote nothing still has to hand over an archive rather than fail.
    tree = Path(tempfile.mkdtemp(dir=SCRATCH))
    kept = ("core/build/test-results/testDebugUnitTest/TEST-a.xml",
            "payin/build/outputs/androidTest-results/connected/debug/TEST-b.xml",
            "taptopay/build/reports/jacoco/report.xml")
    for rel in kept + (".gradle/build/reports/cache.xml",):
        (tree / rel).parent.mkdir(parents=True, exist_ok=True)
        (tree / rel).write_text("x")

    def packed(cwd: Path) -> tuple[subprocess.CompletedProcess, set[str]]:
        archive = SCRATCH / f"{cwd.name}.tgz"
        proc = subprocess.run(["bash", str(PACK), str(archive)], cwd=cwd, capture_output=True, text=True)
        listing = subprocess.run(["tar", "-tzf", str(archive)], capture_output=True, text=True).stdout
        return proc, {line.removeprefix("./") for line in listing.split()} if archive.exists() else set()

    proc, names = packed(tree)
    check("W13 the pack script exits zero", proc.returncode == 0, proc.stderr[-300:])
    for rel in kept:
        check(f"W13 the archive keeps {rel}", rel in names, str(sorted(names)))
    check("W13 and leaves Gradle's own directory out", not any(n.startswith(".gradle") for n in names),
          str(sorted(names)))
    proc, names = packed(Path(tempfile.mkdtemp(dir=SCRATCH)))
    check("W13 a job that wrote nothing still yields an archive", proc.returncode == 0 and names == set(),
          proc.stderr[-300:] + str(sorted(names)))

    # W14 Each module is counted under the job that runs it.
    #
    # The collector keeps one glob set per test job so that a job which wrote nothing is visible: results
    # from another job cannot make its total non-zero. That only holds while the sets match the workflow,
    # and nothing checked it -- :example moved into card-present with the job split and stayed in the unit
    # set, where its results would have stood in for a unit step that wrote none.
    #
    # Containment rather than equality: a pattern for a module that writes no results is harmless, a module
    # counted under a job that does not run it is not.
    report_src = ast.parse(COLLECTOR.read_text())
    sets = {name: {ast.literal_eval(elt) for elt in node.value.generators[0].iter.elts}
            for node in ast.walk(report_src)
            if isinstance(node, ast.Assign)
            and (name := getattr(node.targets[0], "id", "")) in ("unit_patterns", "card_patterns")
            and isinstance(node.value, ast.ListComp)}
    check("W14 the collector defines a module set per test job", set(sets) == {"unit_patterns", "card_patterns"},
          str(sorted(sets)))

    nightly_jobs = (workflow_doc("nightly.yml").get("jobs") or {})
    # The collector is also told which modules each step ran, so it can say a module wrote nothing where the
    # suite total cannot. That is the same fact a third time, so it is held to the gradle command too --
    # exactly, not by containment: a module missing from the list is one whose silence nobody notices.
    collect_env = (collect.get("env") or {}) if collect is not None else {}
    for job_name, own, other, named in (("nightly", "unit_patterns", "card_patterns", "UNIT_MODULES"),
                                        ("card-present", "card_patterns", "unit_patterns", "CARD_PRESENT_MODULES")):
        runs = " ".join(str(step.get("run", "")) for step in (nightly_jobs.get(job_name) or {}).get("steps") or [])
        modules = set(re.findall(r":([A-Za-z0-9_-]+):[A-Za-z]", runs))
        check(f"W14 the {job_name} job names modules to count", bool(modules), runs[:120])
        check(f"W14 every module {job_name} runs is counted under it",
              modules <= sets.get(own, set()), " | ".join(sorted(modules - sets.get(own, set()))))
        check(f"W14 and none of them is counted under the other job",
              not (modules & sets.get(other, set())), " | ".join(sorted(modules & sets.get(other, set()))))
        listed = {m.strip() for m in str(collect_env.get(named, "")).split(",") if m.strip()}
        check(f"W14 {named} names exactly the modules {job_name} runs",
              listed == modules, f"listed={sorted(listed)} runs={sorted(modules)}")

    # W15 Every mutation still anchors to the file it breaks.
    #
    # sabotage.py reports an anchor that matches nothing as INVALID, which is correct and costs a full
    # sweep to learn: the rows that still match are all caught, so the run looks healthy until the summary.
    # Editing the file a mutation quotes is what breaks one, and that is an ordinary thing to do -- three
    # rows went invalid when the collector's per-module check moved into a shared helper, and three more
    # when a path filter grew an entry. Asked here because it is a second's work and answers the same
    # question.
    sab = ast.parse(SABOTAGE.read_text())
    sources = {}
    for node in ast.walk(sab):
        if isinstance(node, ast.Assign) and any(getattr(t, "id", "") == "SOURCE" for t in node.targets):
            for key, value in zip(node.value.keys, node.value.values):
                if isinstance(key, ast.Name) and isinstance(value, ast.BinOp) and isinstance(value.right, ast.Constant):
                    sources[key.id] = value.right.value
    literals = {node.targets[0].id: node.value.value for node in ast.walk(sab)
                if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Name)
                and isinstance(node.value, ast.Constant) and isinstance(node.value.value, str)}

    # The pin resolver is sabotage.py's own, compiled from its source rather than copied, so the two cannot
    # disagree about what an anchor reads.
    pin_nodes = [node for node in sab.body
                 if (isinstance(node, ast.FunctionDef) and node.name == "with_pins")
                 or (isinstance(node, ast.Assign) and getattr(node.targets[0], "id", "") == "PIN_TOKEN")]
    pin_scope = {"re": re}
    exec(compile(ast.Module(body=pin_nodes, type_ignores=[]), str(SABOTAGE), "exec"), pin_scope)
    with_pins = pin_scope.get("with_pins", lambda text, source: text)

    def text_of(node):
        if isinstance(node, ast.Name):
            return literals.get(node.id)
        try:
            return ast.literal_eval(node)
        except ValueError:
            return None

    rows = next((n.value for n in ast.walk(sab)
                 if isinstance(n, ast.Assign) and any(getattr(t, "id", "") == "MUTATIONS" for t in n.targets)), None)
    check("W15 sabotage.py declares its mutations and their sources", rows is not None and bool(sources),
          f"sources={sorted(sources)}")
    if rows is not None and sources:
        unreadable, broken = [], []
        for row in rows.elts:
            key = getattr(row.elts[1], "id", "")
            desc, before, after = (text_of(row.elts[0]), text_of(row.elts[3]), text_of(row.elts[4]))
            if key not in sources or before is None or after is None:
                unreadable.append(desc or "<unnamed>")
                continue
            # A target the tree under test does not carry is reported rather than raised: a raised
            # check stops the run before every later one, which reads like a clean run.
            try:
                target = (SDK / sources[key]).read_text()
                before, after = with_pins(before, target), with_pins(after, target)
                found = target.count(before)
            except OSError:
                broken.append(f"{desc or '<unnamed>'}: target {sources[key]} unreadable")
                continue
            if found != 1 or before == after:
                broken.append(f"{desc}: matched {found}x" + (" and changes nothing" if before == after else ""))
        # Not fatal on its own: a row may build its anchor in a way this cannot read. It is reported so the
        # number is visible rather than assumed, and so a growing one is noticed.
        check("W15 every mutation this can read anchors exactly once, and changes something",
              not broken, " | ".join(broken))
        check("W15 and the ones it cannot read stay few", len(unreadable) <= 4, " | ".join(unreadable))

    # Shared by W16 and W17, which ask the same questions of a shell step: which commands it runs, what a
    # value was read from, and whether a test opens a guard that refuses.
    def job_steps(job: dict) -> list[dict]:
        return [step for step in (job.get("steps") or []) if isinstance(step, dict)]

    def condition(job: dict) -> str:
        return " ".join(str(job.get("if", "")).split())

    def env_of(step: dict, var: str) -> str:
        return " ".join(str((step.get("env") or {}).get(var, "")).split())

    # A guard is its predicate, not its words: `-lt 0` for `-lt 1`, or a dropped `!`, keeps every word and
    # refuses nothing. So the exact test has to open an `if` that ends in `exit 1`.
    # Read as commands rather than as text, so an `if` echoed or quoted inside another command is not a
    # guard. Up to the guard's own `fi`, so a later guard's `exit 1` cannot vouch for this one; guards here
    # are never nested, so the first `fi` after the `if` closes it.
    def refuses(step: dict, predicate: str) -> bool:
        commands = [" ".join(command) for command in commands_of(step)]
        tests = predicate.split(" && ")
        tests[0] = f"if {tests[0]}"
        opened = next((i for i in range(len(commands)) if commands[i:i + len(tests)] == tests), None)
        if opened is None:
            return False
        body = commands[opened + len(tests):]
        body = body[:body.index("fi")] if "fi" in body else body
        return body[:1] == ["then"] and "exit 1" in body

    # The notes step's own shape: the create is the `else` of a test on what the lookup found.
    def refuses_else(step: dict) -> bool:
        commands = [" ".join(command) for command in commands_of(step)]
        if "if [ -n $existing ]" not in commands:
            return False
        at = commands.index("if [ -n $existing ]")
        body = commands[at + 1:]
        body = body[:body.index("fi")] if "fi" in body else body
        return (body[:1] == ["then"] and "else" in body
                and any(c.startswith("gh release create") for c in body[body.index("else"):]))

    # Commands with whatever is assigned in front of them, which `commands_of` drops: GIT_SSH_COMMAND on
    # the push is the part that makes it use the key. Read as commands, an echo of the same words is an
    # echo and not a push.
    def full_commands(step: dict) -> list[list[str]]:
        found = []
        for line in logical_lines(str(step.get("run", ""))):
            try:
                words = shell_words(line)
            except ValueError:
                continue
            command: list[str] = []
            for word in [*words, ";"]:
                if word not in OPERATORS and word not in GROUPING:
                    command.append(word)
                    continue
                if command:
                    found.append(command)
                command = []
        return found

    # A value read by a command, as commands: `var=$(command)` once, and nothing else in the step that
    # could set var another way. That is an allowlist rather than a list of setters, because the setters
    # have no end: `export`, `printf -v`, `eval`, then `command export`, `builtin`, a function. Besides
    # the read, a read step may only assign other names, test and refuse, echo, and append to a file.
    PLAIN = ("if", "then", "fi", "echo", "exit", ">>")

    def reads(step: dict, var: str, command: list[str]) -> bool:
        commands = full_commands(step)
        at = [i for i, words in enumerate(commands) if words == [f"{var}=$"]]
        if len(at) != 1 or commands[at[0] + 1:at[0] + 2] != [command]:
            return False
        for i, words in enumerate(commands):
            if i in (at[0], at[0] + 1):
                continue
            head = program_index(words)
            if any(word.startswith(f"{var}=") for word in words[:head]):
                return False
            if words[head:] and words[head] not in PLAIN:
                return False
        return True

    # The subject a job in an environment presents. The trust policies are Terraform in another repository
    # and grant exactly this, so the check compares for equality: a prefix would pass a subject the role
    # refuses, and the assume would then fail naming IAM, which is the failure the check exists to explain.
    SUBJECT_REPO = "repo:payabli@139794672/sdk-android@1311286517"

    def subject_checked(steps: list[dict], environment: str) -> tuple[int | None, str]:
        at = next((i for i, step in enumerate(steps) if "ACTIONS_ID_TOKEN_REQUEST_URL" in step_text(step)), None)
        if at is None:
            return None, ""
        expected = env_of(steps[at], "EXPECTED")
        exact = (expected == f"{SUBJECT_REPO}:environment:{environment}"
                 and refuses(steps[at], "[ $sub != $EXPECTED ]"))
        return (at if exact else None), expected

    # A role ARN is an identifier rather than a credential, and masking it makes every AccessDenied
    # unreadable. Written inline it would put the AWS account id in a public repository instead. On the
    # step that assumes it rather than on the file: the provisioning check names the same variable, so a
    # file-wide search for `vars.` is satisfied while the assume reads a secret.
    def assumed_role(steps: list[dict]) -> tuple[int | None, str]:
        at = next((i for i, step in enumerate(steps)
                   if "configure-aws-credentials" in str(step.get("uses", ""))), None)
        role = str(((steps[at].get("with") or {}) if at is not None else {}).get("role-to-assume", ""))
        return at, " ".join(role.split())

    def group_of(value) -> str:
        # An absent block is an absent group. `str(None)` is `"None"`, which is truthy and carries no
        # `${{`, so a guard asking whether a group is there passed on the block having been deleted --
        # which is the state it exists to refuse. The default never applied: the key was present and
        # held null.
        if isinstance(value, dict):
            value = value.get("group")
        return "" if value is None else str(value)

    # A guard that exits before its body refuses nothing and reports success. Every check above reads the
    # guard's words, which an `exit 0` in front of them leaves in place. Nothing in these workflows exits
    # but to refuse, so any other exit is a finding.
    def early_exits(steps) -> list[str]:
        return [f"{step.get('name') or step.get('uses')}: {' '.join(command)}"
                for step in steps for command in commands_of(step)
                if command[0] in ("exit", "return") and command[1:] != ["1"]]

    def cancels_of(value) -> str:
        return "" if isinstance(value, str) else " ".join(str((value or {}).get("cancel-in-progress", "")).split())

    # The suites ci.yml runs, read off it rather than listed here: a suite added there and not here would
    # otherwise be one this never notices, and naming them twice is how the two lists drift.
    # Off what Gradle is given, not off what the step mentions. `run_commands` flattens a step, so
    # `echo ./gradlew :core:test` puts every task name where a search for them finds them while the
    # suites run nowhere: the names are the argument of an echo.
    ci_doc = workflow_doc("ci.yml")
    ci_runs = " ".join(gradle_arguments(step) for step in steps_of(ci_doc))
    ci_suites = set(re.findall(r":([A-Za-z0-9_-]+):test\b", ci_runs))
    check("W16 ci.yml names the suites to match", bool(ci_suites), ci_runs[:120])

    # W16 the QA snapshot's properties, each of which is green while wrong.
    #
    # The channel, the trigger and the identifier are the three that cannot be caught downstream. A run
    # that uploads a correct tree to the wrong prefix succeeds; one publishing the committed property
    # rather than a unique identifier replaces the build somebody is testing, on the one prefix where
    # overwrite is allowed; and one that publishes on a merge publishes what nobody asked for.
    qa = workflow_doc(QA_WORKFLOW)
    qa_on = (qa.get(True) if True in qa else qa.get("on")) or {}
    qa_jobs = {name: job for name, job in (qa.get("jobs") or {}).items() if isinstance(job, dict)}
    # Named by what it is granted rather than by what it is called: the publishing job is the one that
    # mints the identity that writes the bucket, and renaming a job must not move these checks off it.
    publishing = {name: job for name, job in qa_jobs.items() if mints(job.get("permissions"))}
    check(f"W16 {QA_WORKFLOW} has one publishing job", len(publishing) == 1, f"{sorted(publishing)}")
    qa_job_name = next(iter(publishing), "")
    qa_job = publishing.get(qa_job_name, {})
    # Two lists, because the questions differ. `qa_steps` is every step of every job in this workflow and
    # is what a "nothing anywhere does this" check reads: a credential held by the check job, or a command
    # masked there, is as much a finding as one here. `publishing_steps` is the publishing job's own, and
    # is what finds the build and the upload, because a step that does either has to be in the job that
    # holds the token and the staging tree.
    qa_steps = steps_of(qa)
    publishing_steps = job_steps(qa_job)
    qa_text = workflow_text(QA_WORKFLOW)

    # Dispatched and nothing else. A push, a tag, a schedule or a call is a run nobody asked for, and a
    # merge to main publishing a snapshot is the behaviour this workflow was changed to stop.
    check("W16 it is dispatched and has no other trigger", set(qa_on) == {"workflow_dispatch"}, f"{sorted(qa_on)}")
    qa_commit = (((qa_on.get("workflow_dispatch") or {}).get("inputs") or {}).get("commit")) or {}
    check("W16 and the dispatch names the commit to publish", qa_commit.get("required") is True, f"{qa_commit}")

    # Who may publish. The snapshot role trusts the environment's subject and no ref, so the environment
    # on the publishing job is the approval and the only identity that can assume the role. Exact, because
    # a near name is an environment with no reviewer and a subject the role refuses.
    check("W16 the publishing job runs in the qa-snapshot environment",
          str(qa_job.get("environment", "")) == "qa-snapshot", str(qa_job.get("environment", "")))
    # A condition on the publish is how the check's refusal is stepped around: `always()` publishes through it.
    check("W16 and it carries no condition of its own", "if" not in qa_job, condition(qa_job))

    # The check: before the approval, holding nothing, so a wrong commit is refused without anyone asked.
    # Then the suites and the build, each its own job so that a re-run of the failed job repeats only what
    # failed, and the publish waits for all three. Found by what they run, so renaming one does not move
    # the checks off it.
    qa_checker_name = "check"
    qa_checker = qa_jobs.get(qa_checker_name, {})
    qa_checker_steps = job_steps(qa_checker)
    qa_tester_name = next((name for name, job in qa_jobs.items()
                           if any(re.search(r":[A-Za-z0-9_-]+:test\b", gradle_arguments(step)) for step in job_steps(job))), "")
    qa_builder_name = next((name for name, job in qa_jobs.items()
                            if any("gradlew publish" in run_commands(step) for step in job_steps(job))), "")
    # The suites and the build hold the Maven credential, which is released only to a run on main or
    # release/*. The check holds nothing and names nothing.
    check("W16 and the suites and the build run in ci-protected, and no other job names an environment",
          {name: job.get("environment") for name, job in qa_jobs.items() if job.get("environment")}
          == {qa_job_name: "qa-snapshot", qa_tester_name: "ci-protected", qa_builder_name: "ci-protected"},
          f"{[(name, job.get('environment')) for name, job in qa_jobs.items()]}")
    qa_tester, qa_builder = qa_jobs.get(qa_tester_name, {}), qa_jobs.get(qa_builder_name, {})
    qa_builder_steps = job_steps(qa_builder)
    check("W16 the suites and the build are separate jobs, neither of them the publish",
          bool(qa_tester_name) and bool(qa_builder_name) and len({qa_tester_name, qa_builder_name, qa_job_name}) == 3,
          f"test={qa_tester_name} build={qa_builder_name} publish={qa_job_name}")
    check("W16 the publish needs the check, the suites and the build",
          bool(qa_checker) and sorted(needs_of(qa_job)) == sorted([qa_checker_name, qa_tester_name, qa_builder_name]),
          f"{qa_job.get('needs')}")
    check("W16 and the suites and the build each need the check and nothing else",
          needs_of(qa_tester) == [qa_checker_name] and needs_of(qa_builder) == [qa_checker_name],
          f"test={qa_tester.get('needs')} build={qa_builder.get('needs')}")
    check("W16 and the check mints no token", not mints(qa_checker.get("permissions")),
          f"{qa_checker.get('permissions')}")
    check("W16 and holds no secret", not SECRETS_CONTEXT.search(yaml.safe_dump(qa_checker)))
    check("W16 and runs whenever the workflow does", "if" not in qa_checker, condition(qa_checker))
    check("W16 and publishes the named commit",
          " ".join(str((qa_checker.get("outputs") or {}).get("commit", "")).split()) == "${{ inputs.commit }}",
          f"{qa_checker.get('outputs')}")
    qa_named = "${{ inputs.commit }}"
    qa_in_full = [step for step in qa_checker_steps if "^[0-9a-f]{40}$" in run_commands(step)]
    check("W16 and refuses a commit not named in full",
          len(qa_in_full) == 1 and env_of(qa_in_full[0], "COMMIT") == qa_named
          and refuses(qa_in_full[0], "[[ ! $COMMIT =~ ^[0-9a-f]{40}$ ]]"),
          f"{[env_of(step, 'COMMIT') for step in qa_in_full]}")
    # The head of the dispatched branch, so the workflow that runs and the uploader that receives the role
    # are the revision the reviewer is shown. A commit that is merely on the branch would let later commits
    # run with the role unseen.
    qa_at_head = [step for step in qa_checker_steps if refuses(step, "[ $GITHUB_SHA != $COMMIT ]")]
    check("W16 and one that is not the head of the branch dispatched",
          len(qa_at_head) == 1 and env_of(qa_at_head[0], "COMMIT") == qa_named, f"{len(qa_at_head)} steps")
    # A tag's head is a commit too, and the reviewer is approving a branch's.
    check("W16 and a dispatch that is not from a branch",
          len(qa_at_head) == 1 and refuses(qa_at_head[0], "[[ $GITHUB_REF != refs/heads/* ]]"))
    # main declares the version last released, so a snapshot of it would sort below what shipped.
    check("W16 and a dispatch from main",
          len(qa_at_head) == 1 and refuses(qa_at_head[0], "[ $GITHUB_REF = refs/heads/main ]"))
    # Maven and Gradle sort a snapshot below the version it names, so one at or below the newest release sorts below what
    # shipped, from any branch. Run against a synthetic repository: 0.1.1 and 0.2.0 are releases, and
    # qa-probe-1 is a tag that is not one, which a version comparison would otherwise sort above every number.
    qa_name_step = next((step for step in qa_checker_steps if "%Y%m%d%H%M%S" in run_commands(step)), None)
    qa_above = next((step for step in qa_checker_steps
                     if step.get("name") == "Check the version is above the newest release"), None)
    check("W16 and a version not above the newest release is refused, read from the version it publishes",
          qa_above is not None and qa_name_step is not None
          and env_of(qa_above, "VERSION") == "${{ steps." + str(qa_name_step.get("id", "")) + ".outputs.version }}"
          and qa_checker_steps.index(qa_above) > qa_checker_steps.index(qa_name_step),
          f"{qa_above.get('env') if qa_above else None}")
    qa_checkouts = [(step.get("with") or {}) for step in qa_checker_steps
                    if str(step.get("uses", "")).startswith("actions/checkout@")]
    # Full history is what fetches the tags: any other depth fetches none, and every version passes.
    check("W16 and the check fetches the tags it compares against",
          len(qa_checkouts) == 1 and qa_checkouts[0].get("fetch-depth") == 0, f"{qa_checkouts}")
    if qa_above is not None:
        try:
            tagged = make_repo({"gradle.properties": "payabli.version=0.1.1\n"})
            untagged = make_repo({"gradle.properties": "payabli.version=0.1.1\n"})
            for name in ("0.1.1", "0.2.0", "qa-probe-1"):
                subprocess.run(["git", "-c", "tag.gpgSign=false", "tag", name], cwd=tagged, check=True,
                               capture_output=True)
            answers = {version: run_step(qa_above, {"VERSION": f"{version}-QA.20261218120000" if version else ""},
                                         cwd=tagged)[0]
                       for version in ("0.1.2", "0.2.0", "0.3.0", "", "banana", "0.2.1-rc1", "0.3.00",
                                       "0.3.0-QA.preview", "0.10.0")}
            first = run_step(qa_above, {"VERSION": "0.1.0-QA.20261218120000"}, cwd=untagged)[0]
            # Releases whose order a text sort reverses: 0.10.0 is the newest, and a text sort picks 0.9.0.
            wide = make_repo({"gradle.properties": "payabli.version=0.1.1\n"})
            for name in ("0.9.0", "0.10.0"):
                subprocess.run(["git", "-c", "tag.gpgSign=false", "tag", name], cwd=wide, check=True,
                               capture_output=True)
            widely = {version: run_step(qa_above, {"VERSION": f"{version}-QA.20261218120000"}, cwd=wide)[0]
                      for version in ("0.9.5", "0.11.0")}
        except (subprocess.CalledProcessError, OSError) as error:
            answers, first, widely = {}, None, {}
            check("W16 the snapshot version fixture builds", False, f"{error}")
        check("W16 and a version below the newest release is refused", answers.get("0.1.2") == 1, f"{answers}")
        check("W16 and so is the newest release itself, whose snapshot sorts below it", answers.get("0.2.0") == 1,
              f"{answers}")
        check("W16 and a version above it passes, a tag that is not a release not counted",
              answers.get("0.3.0") == 0, f"{answers}")
        check("W16 and a branch that names no version is refused", answers.get("") == 1, f"{answers}")
        check("W16 and so is a version that is not a plain x.y.z, which a version sort would place anywhere",
              [answers.get(v) for v in ("banana", "0.2.1-rc1", "0.3.00")] == [1, 1, 1], f"{answers}")
        check("W16 and with no release yet, any version passes", first == 0, f"{first}")
        # Only the suffix this workflow adds is removed, so a qualifier already in the property is still read.
        check("W16 and so is a version already carrying a QA qualifier, which stripping to the first would pass",
              answers.get("0.3.0-QA.preview") == 1, f"{answers}")
        # Versions compare by number, not by text: a text sort places 0.10.0 below 0.2.0 and 0.9.0 above 0.10.0.
        check("W16 and a version above the newest release by a multi-digit number passes",
              answers.get("0.10.0") == 0, f"{answers}")
        check("W16 and the newest release is found by number among multi-digit releases",
              (widely.get("0.9.5"), widely.get("0.11.0")) == (1, 0), f"{widely}")

    # The same refusal again in the publishing job, after the approval: a release cut while this one waited has
    # tagged a newer version since the check ran. The check job's script word for word, before the upload,
    # reading the version the check named, with full history so the tags are there to read.
    qa_again = [i for i, step in enumerate(publishing_steps)
                if step.get("name") == "Check again that the version is above the newest release"]
    qa_upload_at = next((i for i, step in enumerate(publishing_steps) if "publish_staging.py" in run_commands(step)), None)
    qa_publish_checkout = next((i for i, step in enumerate(publishing_steps)
                                if str(step.get("uses", "")).startswith("actions/checkout@")), None)
    check("W16 and the publish refuses a version not above the newest release again, before it uploads",
          len(qa_again) == 1 and qa_upload_at is not None and qa_again[0] < qa_upload_at
          and env_of(publishing_steps[qa_again[0]], "VERSION") == "${{ needs.check.outputs.version }}",
          f"at={qa_again} upload={qa_upload_at}")
    check("W16 and its copy runs the check job's script unchanged",
          len(qa_again) == 1 and qa_above is not None
          and publishing_steps[qa_again[0]].get("run") == qa_above.get("run"), f"{len(qa_again)}")
    check("W16 and the publish fetches the tags it compares against, before it compares",
          len(qa_again) == 1 and qa_publish_checkout is not None and qa_publish_checkout < qa_again[0]
          and (publishing_steps[qa_publish_checkout].get("with") or {}).get("fetch-depth") == 0,
          f"checkout={qa_publish_checkout} at={qa_again}")

    # A missing environment is created on first use with no reviewer, and the role trusts its subject, so
    # the check refuses unless the environment exists and requires one. Read off the API rather than
    # assumed, because the setting is the repository's and nothing in this file can hold it.
    REVIEWERS = ["gh", "api", "repos/$GITHUB_REPOSITORY/environments/qa-snapshot",
                 "--jq", '[.protection_rules[] | select(.type == "required_reviewers")] | length']
    reviewed = [step for step in qa_checker_steps
                if reads(step, "reviewers", REVIEWERS) and refuses(step, "[ $reviewers -lt 1 ]")]
    check("W16 and refuses an environment that requires no reviewer",
          len(reviewed) == 1 and env_of(reviewed[0], "GH_TOKEN") == "${{ github.token }}",
          f"{len(reviewed)} steps")

    # Each checkout names the commit, never the branch's head: that is where a push between the decision and
    # the dispatch would land. Neither names another repository, whose default branch it would take.
    checkouts = {name: [step.get("with") or {} for step in job_steps(job) if "actions/checkout" in str(step.get("uses", ""))]
                 for name, job in qa_jobs.items()}
    check("W16 the check reads the named commit",
          [" ".join(str(w.get("ref", "")).split()) for w in checkouts.get(qa_checker_name, [])] == [qa_named],
          f"{checkouts.get(qa_checker_name)}")
    for name in (qa_tester_name, qa_builder_name):
        check(f"W16 and the {name or '?'} job checks out the commit the check passed",
              [" ".join(str(w.get("ref", "")).split()) for w in checkouts.get(name, [])]
              == ["${{ needs.check.outputs.commit }}"], f"{checkouts.get(name)}")
    # The uploader is this workflow's, the commit the run was dispatched on, and the checkout leaves no
    # credential beside the publishing token.
    check("W16 and the publish checks out this workflow's own commit, with no credential left behind",
          len(checkouts.get(qa_job_name, [])) == 1 and not checkouts[qa_job_name][0].get("ref")
          and checkouts[qa_job_name][0].get("persist-credentials") is False, f"{checkouts.get(qa_job_name)}")
    elsewhere = [str(w) for found in checkouts.values() for w in found if w.get("repository")]
    check("W16 and no checkout names another repository", not elsewhere, " | ".join(elsewhere))

    # Every action in this file, because W12 reads ci.yml and nightly.yml only.
    unpinned = [ref for ref in (str(step.get("uses")).strip() for step in qa_steps if step.get("uses"))
                if not PINNED.match(ref)]
    check("W16 and every action it runs is pinned to a commit", not unpinned, " | ".join(unpinned))

    # Nothing in ci.yml publishes. A merge to main is not a dispatch, and the token that writes the bucket
    # belongs to the environment's job alone, so no job here calls the publisher or mints one, at either
    # level: a workflow-level grant is inherited by every job that does not replace it.
    callers = [name for name, job in (ci_doc.get("jobs") or {}).items()
               if isinstance(job, dict) and QA_WORKFLOW in str(job.get("uses", ""))]
    check("W16 ci.yml does not call the publisher", not callers, f"{callers}")
    check("W16 and grants no token for a job to inherit", not mints(ci_doc.get("permissions")),
          f"{ci_doc.get('permissions')}")
    minting = [name for name, job in (ci_doc.get("jobs") or {}).items()
               if isinstance(job, dict) and mints(job.get("permissions"))]
    check("W16 and no job in it is granted one", not minting, f"{minting}")

    # A dispatch answers to no CI run, so it carries the unit suites itself. It does not carry the
    # instrumented ones, ktlint or lint, and the workflow says so where it runs them.
    tested = next((step for step in job_steps(qa_tester)
                   if re.search(r":[A-Za-z0-9_-]+:test\b", gradle_arguments(step))), None)
    check("W16 a snapshot runs the suites", tested is not None,
          " | ".join(str(step.get("name", "")) for step in qa_steps))
    if tested is not None:
        run = gradle_arguments(tested)
        missing = ci_suites - set(re.findall(r":([A-Za-z0-9_-]+):test\b", run))
        check("W16 and every suite ci.yml runs", not missing, f"missing={sorted(missing)}")
        # An included build, so no task in the main build reaches it and it needs its own invocation.
        check("W16 and the convention plugin tests", "-p build-logic test" in run, run[:200])

    # Nothing but the workflow's own code runs beside the publishing token: no toolchain and no Gradle, so a
    # build script or a dependency cannot reach it. The tree it uploads is the one the build kept.
    publish_body = " ".join(step_text(step) for step in publishing_steps)
    check("W16 the publish runs no Gradle and sets up no toolchain",
          not any(term in publish_body for term in ("gradlew", "setup-java", "setup-gradle")))
    kept = [step.get("with") or {} for step in qa_builder_steps if "actions/upload-artifact" in str(step.get("uses", ""))]
    fetched = [step.get("with") or {} for step in publishing_steps if "actions/download-artifact" in str(step.get("uses", ""))]
    check("W16 and it uploads the tree the build kept",
          len(kept) == 1 and len(fetched) == 1 and kept[0].get("name") == fetched[0].get("name") == "staging-repo",
          f"kept={kept} fetched={fetched}")

    # One publish at a time across every ref. Keyed by ref, two refs stamping in the same UTC second
    # against the same base reach one identifier, and the first writer keeps the coordinate.
    group = group_of(qa_job.get("concurrency"))
    check("W16 one publish runs at a time across refs", bool(group) and "${{" not in group, group)
    # And the queued run waits rather than replacing the running one. The upload is object by object and
    # the keys it has already written stay written, so cancelling one mid-flight strands a partial tree
    # under an identifier nothing will complete. Written out rather than left to the default, because a
    # group is edited by someone reading this file and not GitHub's table of defaults.
    check("W16 and a queued one waits rather than cancelling it",
          cancels_of(qa_job.get("concurrency")) == "False", cancels_of(qa_job.get("concurrency")) or "not set")
    # On the publishing job and not on the workflow, so a dispatch being checked does not queue behind one
    # waiting for its reviewer.
    check("W16 and the check holds no publishing slot", not qa.get("concurrency"), f"{qa.get('concurrency')}")

    assume_at, role = assumed_role(publishing_steps)
    check("W16 the role the run assumes comes from a variable", role == "${{ vars.AWS_MAVEN_QA_PUBLISH_ROLE_ARN }}", role)
    check("W16 and no role ARN is written inline", "arn:aws:iam:" not in qa_text)
    check("W16 and no AWS access key is named",
          "AWS_ACCESS_KEY_ID" not in qa_text and "AWS_SECRET_ACCESS_KEY" not in qa_text)

    # The card reader credential belongs to the steps that resolve it. Job-level it reaches every step,
    # including the checkout and the upload, and a dispatched run carries branch-controlled code.
    # The same shape one level up: a workflow-level env reaches every step of every job, so asking only
    # about the job leaves the declaration that does the damage unexamined.
    check("W16 no credential is declared for the whole workflow", not (qa.get("env") or {}),
          f"{sorted(qa.get('env') or {})}")
    check("W16 nor for any job",
          not any(job.get("env") for job in qa_jobs.values()),
          f"{[(name, sorted(job.get('env') or {})) for name, job in qa_jobs.items() if job.get('env')]}")
    # A suites step skipped by a condition is a snapshot published untested, so nothing is allowed one.
    masked = unstoppable(qa_steps)
    check("W16 and no step of it can fail without failing the job", not masked, " | ".join(masked))

    # A guard that does not run refuses nothing, and a YAML condition skips one without touching a word the
    # checks above read. So no step carries anything but these keys, the rule W17 holds for the release.
    qa_extra = [f"{step.get('name') or step.get('uses')}: {sorted(set(step) - {'name', 'id', 'uses', 'with', 'env', 'run'})}"
                for step in qa_steps if set(step) - {"name", "id", "uses", "with", "env", "run"}]
    check("W16 no step carries a condition, a shell, or anything but name, id, uses, with, env and run",
          not qa_extra, " | ".join(qa_extra))

    check("W16 and no step exits except to refuse", not early_exits(qa_steps), " | ".join(early_exits(qa_steps)))

    # The jobs, pinned exactly, as W17 pins the release's. Every check above reads steps; these keys are
    # how a job steps around them without touching a step. `continue-on-error` on the check lets the
    # publish run behind a refusal, a job-level `defaults` shell drops `-e` from every guard, and a
    # `container` or a `services` block runs an image of somebody else's beside the token.
    qa_shape = {
        qa_checker_name: ({"concurrency", "name", "outputs", "permissions", "runs-on", "steps"}, {"contents": "read"}),
        qa_tester_name: ({"environment", "name", "needs", "permissions", "runs-on", "steps"}, {"contents": "read"}),
        qa_builder_name: ({"environment", "name", "needs", "permissions", "runs-on", "steps"}, {"contents": "read"}),
        qa_job_name: ({"concurrency", "environment", "name", "needs", "permissions", "runs-on", "steps"},
                      {"contents": "read", "id-token": "write"}),
    }
    check("W16 its jobs are exactly the check, the suites, the build and the publish",
          len(qa_shape) == 4 and set(qa_jobs) == set(qa_shape), f"{sorted(qa_jobs)} vs {sorted(qa_shape)}")
    for name, (keys, grant) in qa_shape.items():
        job = qa_jobs.get(name, {})
        check(f"W16 the {name or '?'} job carries exactly its keys", set(job) == keys, f"{sorted(set(job) ^ keys)}")
        check(f"W16 and exactly its permissions", job.get("permissions") == grant, f"{job.get('permissions')}")
        check(f"W16 and runs on a GitHub-hosted runner", job.get("runs-on") == "ubuntu-latest", f"{job.get('runs-on')}")
    qa_top = {"on" if key is True else key for key in qa}
    check("W16 the workflow carries exactly its keys", qa_top == {"name", "on", "permissions", "defaults", "jobs"},
          f"{sorted(qa_top)}")
    check("W16 and grants read at the top and nothing more", qa.get("permissions") == {"contents": "read"},
          f"{qa.get('permissions')}")

    # `bash` and not merely any value: an unset `shell:` runs `bash -e`, which leaves `-o pipefail` off,
    # so a pipeline reports the last command's status and `./gradlew test | tee log` is green after a red
    # suite. Naming bash is what turns it on.
    shell = ((qa.get("defaults") or {}).get("run") or {}).get("shell")
    check(f"W16 and {QA_WORKFLOW} runs its steps under a shell with pipefail", shell == "bash", f"{shell}")

    wanted = {"PAYABLI_MAVEN_USER", "PAYABLI_MAVEN_PASSWORD"}
    # By the name or by the value, because each misses what the other catches. A name the step chooses is
    # the step's own, so reading names alone asks whether a holder declared itself one and `TOKEN: ${{
    # secrets.… }}` on the upload is absent from a list keyed on `PAYABLI_MAVEN`. Reading values alone
    # drops the credential written in by hand, which carries the expected name and references no secret.
    #
    # And the whole step rather than its `env`, because `env` is one of three ways in. A secret expanded
    # straight into a `run:` line reaches the same process, and one handed to a pinned action through
    # `with:` reaches that action; neither declares an environment variable at all.
    #
    # Matched on the word rather than on `secrets.`, which is one spelling of it: `secrets['NAME']` is
    # the same reach and carries no dot. The same matcher the job-graph check uses, for the reason its
    # header gives.
    def holds_credential(step: dict) -> bool:
        env = step.get("env") or {}
        return (any(str(var).startswith("PAYABLI_MAVEN") for var in env)
                or bool(SECRETS_CONTEXT.search(json.dumps(step, default=str))))

    holding = [step for step in qa_steps if holds_credential(step)]
    gradle_steps = [step for step in qa_steps if "gradlew" in run_commands(step)]
    check("W16 and a step holds it", bool(holding),
          " | ".join(str(step.get("name", "")) for step in qa_steps))

    # Both ways. That every holder runs Gradle keeps it off the checkout, the OIDC check and the upload;
    # that every Gradle step holds it is what stops one losing the credential and failing to resolve the
    # card reader.
    def step_names(steps):
        return " | ".join(str(step.get("name", "")) for step in steps)

    check("W16 and only a step that runs Gradle does",
          all("gradlew" in run_commands(step) for step in holding), step_names(holding))
    check("W16 and every step that runs Gradle carries both names",
          bool(gradle_steps) and all(wanted <= set(step.get("env") or {}) for step in gradle_steps),
          step_names([step for step in gradle_steps if not wanted <= set(step.get("env") or {})]))

    # The publish and the upload are separate steps because Gradle's Maven publisher cannot set
    # If-None-Match, which the bucket policy requires on every write.
    upload = next((step for step in publishing_steps if "publish_staging.py" in run_commands(step)), None)
    check("W16 it uploads the staging tree with the publisher", upload is not None)
    if upload is not None:
        uploads = invocations(upload, "publish_staging.py")
        # Counted before the arguments are read. A step that uploads to the QA prefix and then runs the
        # uploader again with the release one satisfies every check below on its first command, while
        # /maven is written too and no argument anywhere is wrong.
        check("W16 and it runs the uploader once", len(uploads) == 1, f"{len(uploads)} invocations")
        # The same claim without reading shell grammar, and the reason the count above is not asked to
        # carry it alone. Each round of this found another form that parses as one command — an operator
        # written against a word, a subshell, a second wrapper, a wrapper's own options — and each fix
        # closed that form rather than the class. Naming the script is what a second upload cannot avoid,
        # whatever runs it, so this holds while the grammar is still incomplete.
        mentions = [word for step in qa_steps for word in run_commands(step).split()
                    if word.endswith("publish_staging.py")]
        check("W16 and the uploader is named once in the whole job", len(mentions) == 1, f"{mentions}")
        words = uploads[0] if uploads else []
        check("W16 and it publishes to the QA prefix",
              argument(words, "--prefix") == "maven-qa", " ".join(words) or str(upload.get("run"))[:160])
        # Block-buffered in a runner, so a cancelled upload leaves no line saying which keys it wrote. In
        # the step's env rather than as `python3 -u`, which would stand an option where the uploader is read.
        check("W16 and the uploader runs unbuffered", env_of(upload, "PYTHONUNBUFFERED") == "1",
              env_of(upload, "PYTHONUNBUFFERED") or "not set")

    naming = next((step for step in qa_checker_steps if "%Y%m%d%H%M%S" in run_commands(step)), None)
    check("W16 it stamps the identifier", naming is not None)

    # The committed property names the version under development, so publishing it gives every build
    # from every branch one coordinate and a tester cannot pin the build they tested. Overriding it with
    # a literal does the same, so the override has to reach the stamp: the step's env maps a variable to
    # the naming step's output, and the command interpolates that variable.
    gradle = next((step for step in qa_builder_steps if "gradlew publish" in run_commands(step)), None)
    check("W16 it builds the staging tree", gradle is not None)
    # The same shape as the uploader, and the reason the override is read off the publishing command
    # rather than off the step's first Gradle line: a second `gradlew publish` carrying no override
    # writes the committed coordinate, and both are true of a step whose first command is correct.
    publishes = [words for step in qa_steps for words in invocations(step, "gradlew")
                 if "publish" in words]
    check("W16 and it runs the publish task once", len(publishes) == 1, f"{len(publishes)} invocations")
    # The same backstop the uploader has, and for the same reason: the count above reads the executable
    # position, which a wrapper carrying its own command defeats. `bash -c './gradlew publish'` runs a
    # second, unstamped publication and the scan stops at `-c`. Naming the task is what a second publish
    # cannot avoid, so it is counted directly. `publish` is a whole word, which `publish_staging.py` is
    # not, so the uploader's own line is not one of these.
    named_publish = [word for step in qa_steps for word in run_commands(step).split() if word == "publish"]
    check("W16 and the publish task is named once in the whole job",
          len(named_publish) == 1, f"{named_publish}")
    # Every count above can only be as good as the reader's ability to name the program being run, and
    # a program written as a glob, a variable or a substitution names whatever it resolves to at run
    # time: `publish_*.py` matches the one file in that directory, and neither the invocation count nor
    # the name count sees an uploader. Expanding those is the list with no end again, so the
    # requirement is the other way round and every program in this job is written down.
    unresolved = [command for step in qa_steps for command in unresolved_programs(step)]
    check("W16 and every command it runs names the program it runs",
          not unresolved, " | ".join(unresolved))
    # Reading the command line is reading what the program receives only while the program accepts one
    # spelling of each option. argparse abbreviates long options by default, so `--prefix maven-qa
    # --pref maven` reaches `prefix=maven` and every check above still reports the QA prefix. The
    # uploader turns that off; asserted here because turning it back on would quietly make those checks
    # read something the program is not given.
    check("W16 and the uploader accepts no abbreviated option",
          "allow_abbrev=False" in publisher_source().read_text(),
          "publish_staging.py builds its parser without allow_abbrev=False")
    # The stamp crosses jobs: the check publishes it, and the build and the upload are each handed that
    # output and nothing else, so the tree and the upload name one version and a re-run of either reuses it.
    stamp_out = "${{ needs." + qa_checker_name + ".outputs.version }}"
    if gradle is not None and naming is not None:
        stamped = {var for var, value in (gradle.get("env") or {}).items()
                   if " ".join(str(value).split()) == stamp_out}
        given = argument(publishes[0] if publishes else [], "-Ppayabli.version")
        passed = re.fullmatch(r"\$\{?([A-Za-z_][A-Za-z0-9_]*)\}?", given or "")
        check("W16 and the version it publishes under is the stamp",
              bool(stamped) and passed is not None and passed.group(1) in stamped,
              f"env={sorted(stamped)} given={given}")
    if naming is not None and upload is not None:
        built = " ".join(str((qa_checker.get("outputs") or {}).get("version", "")).split())
        check("W16 and the version the upload is handed is the check's stamp",
              built == "${{ steps." + str(naming.get("id", "")) + ".outputs.version }}"
              and env_of(upload, "VERSION") == stamp_out
              and argument(invocations(upload, "publish_staging.py")[0] if invocations(upload, "publish_staging.py") else [], "--version") == "$VERSION",
              f"build output={built} upload VERSION={env_of(upload, 'VERSION')}")
    if naming is not None:
        run = run_commands(naming)
        # Year-first and UTC. A pre-release identifier of only digits is compared numerically and must
        # not carry a leading zero, which a day-first stamp does on the first nine days of every month.
        # The stamp's own command, not any `date -u` in the step: the hold below calls one too.
        stamped_by = [full_commands(naming)[i + 1] for i, c in enumerate(full_commands(naming)[:-1]) if c == ["stamp=$"]]
        check("W16 and the stamp is UTC", stamped_by == [["date", "-u", "+%Y%m%d%H%M%S"]], f"{stamped_by}")
        check("W16 and the qualifier is the ruled one", "-QA." in run, run[:160])
        # Taken one run at a time, and the slot held until the clock has left this second, so the next
        # run's stamp is a later one. Second precision is the ruled format, so this is what makes it unique.
        check("W16 and the stamp is taken one run at a time, in a group of its own",
              bool(group_of(qa_checker.get("concurrency"))) and "${{" not in group_of(qa_checker.get("concurrency"))
              and group_of(qa_checker.get("concurrency")) != group_of(qa_job.get("concurrency"))
              and cancels_of(qa_checker.get("concurrency")) == "False", f"{qa_checker.get('concurrency')}")
        held = [" ".join(command) for command in full_commands(naming)]
        check("W16 and held until the clock has left that second, for a bounded time",
              "stamp=$" in held and "for _ in 1 2 3 4 5 6 7 8 9 10" in held
              and "if [ $(date -u +%Y%m%d%H%M%S) != $stamp ]" in held and "break" in held and "sleep 0.2" in held,
              f"{held}")
        # The candidate names the version it is a candidate for, so a tester can tell which release it
        # precedes. A literal base stays unique and names nothing.
        base = full_commands(naming)
        check("W16 and its base is the committed version",
              base[:3] == [["base=$"], ["grep", "^payabli.version=", "gradle.properties"], ["cut", "-d=", "-f2"]]
              and sum(word.startswith("base=") for command in base for word in command) == 1, f"{base[:3]}")
        # The version is stamped at run time, so the run's title cannot carry it. The page is where the
        # approver reads what the approval publishes, and where a tester finds the coordinate later. Run
        # rather than read, so the version on the page is compared with the one the step hands on.
        head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=SDK, capture_output=True, text=True).stdout.strip()
        status, page, outputs = run_step(naming, {"COMMIT": head, "GITHUB_REF_NAME": "a-branch"})
        handed = re.findall(r"^version=(.*)$", outputs, re.M)
        check("W16 and the naming step runs", status == 0 and len(handed) == 1, f"status={status} outputs={outputs!r}")
        check("W16 and the run's page names the version it hands on, before the approval",
              len(handed) == 1 and bool(re.fullmatch(r"\d+\.\d+\.\d+-QA\.\d{14}", handed[0]))
              and f"`{handed[0]}`" in page, f"handed={handed} page={page!r}")
        check("W16 and the commit it names there is the one dispatched",
              env_of(naming, "COMMIT") == qa_named and bool(head) and f"`{head}`" in page,
              f"COMMIT={env_of(naming, 'COMMIT')} page={page!r}")

    # And says it was published, once the upload has finished: a run stopped part way through has named a
    # version on its page that nothing completed. Only steps handed the stamp are run, and none of them
    # holds a credential, which W16 checks above.
    upload_at = next((i for i, step in enumerate(publishing_steps) if invocations(step, "publish_staging.py")), None)
    after = publishing_steps[(upload_at + 1 if upload_at is not None else len(publishing_steps)):]
    sentinel = "0.0.0-QA.20000101000000"
    published = [step for step in after if env_of(step, "VERSION") == stamp_out and step.get("run")
                 and run_step(step, {"VERSION": sentinel})[1].count(f"`{sentinel}`") == 1]
    check("W16 and the publish names the published version on the run's page after the upload",
          len(published) == 1, step_names(publishing_steps))

    # The setting that decides the subject lives in a different system from the trust policies that
    # grant it, and a mismatch fails at the assume with an error naming IAM. Checked afterwards it would
    # report the thing it exists to explain.
    subject, expected = subject_checked(publishing_steps, "qa-snapshot")
    check("W16 it refuses any subject but the qa-snapshot environment's", subject is not None, expected)
    check("W16 and it authenticates to AWS", assume_at is not None, step_names(publishing_steps))
    if subject is not None and assume_at is not None:
        check("W16 and the subject check runs before the assume", subject < assume_at, f"{subject} vs {assume_at}")

    # W17 the release's properties. A key under /maven is written once, so each of these is a mistake
    # that cannot be taken back once it has run: a wrong version, a candidate on the immutable prefix, a
    # token beside Gradle, or a tag that nobody approved.
    rel = workflow_doc(RELEASE_WORKFLOW)
    rel_on = (rel.get(True) if True in rel else rel.get("on")) or {}
    rel_jobs = {name: job for name, job in (rel.get("jobs") or {}).items() if isinstance(job, dict)}
    rel_steps = steps_of(rel)
    rel_text = workflow_text(RELEASE_WORKFLOW)

    RELEASE_VERSION = "release=^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$"

    # Dispatched and nothing else. A tag push would be a person creating the release, and a schedule or a
    # pull request is a run nobody cut.
    check(f"W17 {RELEASE_WORKFLOW} is dispatched and has no other trigger",
          set(rel_on) == {"workflow_dispatch"}, f"{rel_on}")
    # The commit is named by whoever dispatches, so a merge between the decision and the click is not what
    # is released.
    named_commit = (((rel_on.get("workflow_dispatch") or {}).get("inputs") or {}).get("commit")) or {}
    check("W17 and the dispatch names the commit to release",
          named_commit.get("required") is True, f"{named_commit}")
    # The notes are written for the release. Generated ones list pull request titles, which carry tracker
    # references a public release page must not name.
    named_notes = (((rel_on.get("workflow_dispatch") or {}).get("inputs") or {}).get("release_notes")) or {}
    check("W17 and the dispatch carries the release notes",
          named_notes.get("required") is True and named_notes.get("type") == "string", f"{named_notes}")

    # One run: the release environment's job tags, uploads and writes the notes. The environment is who
    # may release, the only place the deploy key can be read, and the only subject the release role
    # trusts, so every authority that can publish is held by that one job and none by any other.
    gate = {name: job for name, job in rel_jobs.items() if str(job.get("environment", "")) == "release"}
    check("W17 exactly one job runs in the release environment", len(gate) == 1, f"{sorted(gate)}")
    # The suites and the build hold the Maven credential, released only to a run on main, release/* or hotfix/*.
    check("W17 and the suites and the build run in ci-protected, and no other job names an environment",
          {name: job.get("environment") for name, job in rel_jobs.items() if job.get("environment")}
          == {**{name: "release" for name in gate}, "test": "ci-protected", "build": "ci-protected"},
          f"{[(name, job.get('environment')) for name, job in rel_jobs.items()]}")
    gate_name = next(iter(gate), "")
    gate_job = gate.get(gate_name, {})
    gate_steps = job_steps(gate_job)
    key_readers = sorted(name for name, job in rel_jobs.items() if "RELEASE_DEPLOY_KEY" in yaml.safe_dump(job))
    check("W17 and only that job reads the deploy key", key_readers == [gate_name], f"{key_readers}")
    minting = sorted(name for name, job in rel_jobs.items() if mints(job.get("permissions")))
    check("W17 and only that job mints the publishing identity", minting == [gate_name], f"{minting}")
    check("W17 and the workflow grants no token for a job to inherit",
          not mints(rel.get("permissions")), f"{rel.get('permissions')}")
    writers = sorted(name for name, job in rel_jobs.items()
                     if isinstance(job.get("permissions"), dict) and job["permissions"].get("contents") == "write")
    check("W17 and only that job may write the repository", writers == [gate_name], f"{writers}")
    # Nothing but the workflow's own code runs beside the key and the token: no toolchain and no Gradle,
    # so a build script or a dependency cannot reach either.
    gate_body = " ".join(step_text(step) for step in gate_steps)
    check("W17 and it runs no Gradle and sets up no toolchain",
          not any(term in gate_body for term in ("gradlew", "setup-java", "setup-gradle")))
    # The uploader it runs is this workflow's, the commit the run was dispatched on, and not the commit
    # being released, which may carry an older one.
    gate_checkouts = [step.get("with") or {} for step in gate_steps if "actions/checkout" in str(step.get("uses", ""))]
    # By SHA: with a branch ref, the checkout fetches the dispatch-time commit into origin/main when main has
    # moved since (actions/checkout `testRef`, then `getRefSpec`), and the merge-back check reads a stale main.
    check("W17 and it checks out this workflow's own commit, by SHA so origin/main stays the fetched tip",
          len(gate_checkouts) == 1 and " ".join(str(gate_checkouts[0].get("ref", "")).split()) == "${{ github.sha }}"
          and not gate_checkouts[0].get("repository"),
          f"{gate_checkouts}")
    # Full history is what fetches the tags: any other depth fetches none, so the lookup below finds no tag,
    # a resume pushes it again, and a spent number is reported as a refused push rather than said.
    check("W17 and with its tags, and no credential left behind",
          len(gate_checkouts) == 1 and gate_checkouts[0].get("fetch-depth") == 0
          and gate_checkouts[0].get("persist-credentials") is False, f"{gate_checkouts}")
    # The release is the second run's no longer. A dispatch from inside this one is a run nobody approved.
    check("W17 and nothing starts another run", "gh workflow run" not in " ".join(run_commands(s) for s in rel_steps))

    checker_name = "check"
    checker = rel_jobs.get(checker_name, {})
    builder = next((name for name, job in rel_jobs.items()
                    if any("gradlew publish" in run_commands(step) for step in job_steps(job))), "")
    build_job = rel_jobs.get(builder, {})
    # The suites, a job of their own so a flaky one is re-run without rebuilding the tree.
    tester = next((name for name, job in rel_jobs.items()
                   if any(re.search(r":[A-Za-z0-9_-]+:test\b", gradle_arguments(step)) for step in job_steps(job))), "")
    test_job = rel_jobs.get(tester, {})
    test_steps = job_steps(test_job)
    check("W17 the suites and the build are separate jobs, neither of them the release",
          bool(tester) and bool(builder) and len({tester, builder, gate_name}) == 3,
          f"test={tester} build={builder} release={gate_name}")
    # Exactly, both ways: the release waits for the check that read the version and the build that made
    # the tree, and a condition on it is how either is stepped around.
    check("W17 and it needs the check, the suites and the build",
          sorted(needs_of(gate_job)) == sorted([checker_name, tester, builder]) and bool(builder) and bool(tester),
          f"{gate_job.get('needs')}")
    check("W17 and carries no condition of its own", "if" not in gate_job, condition(gate_job))
    # A dispatch off main fails as the check's first step, saying why. A job condition would skip the whole
    # run with no reason given, which reads as nothing having been asked.
    check("W17 the check carries no condition", bool(checker) and "if" not in checker, condition(checker))
    dispatched = job_steps(checker)[:1]
    check("W17 and its first step refuses a dispatch from any ref but main",
          len(dispatched) == 1 and refuses(dispatched[0], "[ $GITHUB_REF != refs/heads/main ]"),
          f"{[step.get('name') for step in job_steps(checker)[:1]]}")
    if dispatched:
        off = subprocess.run(["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", str(dispatched[0].get("run", ""))],
                             capture_output=True, text=True, timeout=60,
                             env={**os.environ, "GITHUB_REF": "refs/heads/feat/x"})
        on = run_step(dispatched[0], {"GITHUB_REF": "refs/heads/main"})[0]
        check("W17 and names the ref it refused, while main passes",
              off.returncode == 1 and "refs/heads/feat/x" in off.stdout and on == 0,
              f"off={off.returncode} {off.stdout!r} on={on}")
    check("W17 the build needs the check and nothing else, so it builds what the check passed",
          needs_of(build_job) == [checker_name], f"{build_job.get('needs')}")
    check("W17 and carries no condition of its own", "if" not in build_job, condition(build_job))
    check("W17 the suites need the check and nothing else, so they test what the check passed",
          needs_of(test_job) == [checker_name], f"{test_job.get('needs')}")
    check("W17 and carry no condition of their own", "if" not in test_job, condition(test_job))

    CI_QUERY = ["gh", "run", "list", "--repo", "$GITHUB_REPOSITORY", "--workflow", "ci.yml", "--commit", "$SHA",
                "--event", "push", "--branch", "$BRANCH", "--limit", "1", "--json", "conclusion",
                "--jq", '[.[] | select(.conclusion == "success")] | length']
    VERSION_READ = ["sed", "-n", "s/^payabli.version=//p", "gradle.properties"]

    checker_steps = job_steps(checker)
    # What the check publishes is what the release job tags and hands on, so the producer's side is held
    # as well as the readers': the named commit, and the version the version step read.
    outputs = {key: " ".join(str(value).split()) for key, value in (checker.get("outputs") or {}).items()}
    version_ids = [step.get("id") for step in checker_steps if reads(step, "version", VERSION_READ)]
    check("W17 and the check publishes the named commit and the version it read",
          outputs.get("commit") == "${{ inputs.commit }}" and len(version_ids) == 1 and bool(version_ids[0])
          and outputs.get("version") == "${{ steps." + str(version_ids[0]) + ".outputs.version }}",
          f"{outputs} version step id={version_ids}")
    gated = next((i for i, step in enumerate(checker_steps)
                  if reads(step, "passed", CI_QUERY) and refuses(step, "[ $passed -lt 1 ]")), None)
    branch_ids = [step.get("id") for step in checker_steps
                  if step.get("name") == "Check the commit is on its release or hotfix branch"]
    branch_out = "${{ steps." + str(branch_ids[0] if branch_ids else "") + ".outputs.branch }}"
    check("W17 and the check refuses a commit that has not passed CI on the branch it is on",
          gated is not None and env_of(checker_steps[gated], "SHA") == "${{ inputs.commit }}"
          and len(branch_ids) == 1 and bool(branch_ids[0]) and env_of(checker_steps[gated], "BRANCH") == branch_out,
          str(checker_steps[gated].get("env")) if gated is not None else "")
    named = "${{ inputs.commit }}"
    in_full = [step for step in checker_steps if "^[0-9a-f]{40}$" in run_commands(step)]
    check("W17 and a commit named in full",
          len(in_full) == 1 and env_of(in_full[0], "COMMIT") == named
          and refuses(in_full[0], "[[ ! $COMMIT =~ ^[0-9a-f]{40}$ ]]"),
          f"{[env_of(step, 'COMMIT') for step in in_full]}")
    # The guards that decide which commit may be released, run rather than read: each answer is the
    # repository's, so they run against a synthetic one. main is at 0.1.1, tagged; release/0.2.0 and
    # release/0.3.0 branch from it; hotfix/0.1.2 branches from the tag; main then moves on with a commit
    # of its own. 0.2.0 is tagged on its branch and has not merged back. qa-probe-1 is a tag that is not a
    # release, which a version comparison would otherwise sort above every number.
    def release_repo(merged: bool = False) -> tuple[Path, dict[str, str]]:
        root = Path(tempfile.mkdtemp(dir=SCRATCH))
        env = {**os.environ, "GIT_AUTHOR_NAME": "Dana Rivera", "GIT_AUTHOR_EMAIL": "dana@payabli.com",
               "GIT_COMMITTER_NAME": "Dana Rivera", "GIT_COMMITTER_EMAIL": "dana@payabli.com"}

        def git(*args: str) -> str:
            # Signing off, so a developer's global config cannot make a fixture tag or commit prompt or fail.
            return subprocess.run(["git", "-c", "commit.gpgSign=false", "-c", "tag.gpgSign=false", *args],
                                  cwd=root, capture_output=True, text=True, env=env, check=True).stdout.strip()

        # The message names the branch: two commits with one parent, tree and second are otherwise one SHA.
        def commit(version: str, branch: str) -> str:
            (root / "gradle.properties").write_text(f"payabli.version={version}\n")
            git("add", "-A")
            git("commit", "-qm", f"Work for {version} on {branch}")
            return git("rev-parse", "HEAD")

        git("init", "-q", "-b", "main")
        shas = {"base": commit("0.1.1", "main")}
        git("tag", "-a", "0.1.1", "-m", "0.1.1")
        for branch, version in (("release/0.2.0", "0.2.0"), ("release/0.3.0", "0.3.0")):
            git("checkout", "-q", "-b", branch, shas["base"])
            shas[branch] = commit(version, branch)
        git("tag", "-a", "0.2.0", "-m", "0.2.0", shas["release/0.2.0"])
        git("tag", "qa-probe-1", shas["release/0.3.0"])
        # A tag that shadows the short name of main's remote ref, on 0.2.0's commit: a guard that reads
        # `origin/main` finds 0.2.0 there and passes.
        git("tag", "origin/main", shas["release/0.2.0"])
        git("checkout", "-q", "-b", "hotfix/0.1.2", "0.1.1")
        shas["hotfix/0.1.2"] = commit("0.1.2", "hotfix/0.1.2")
        git("checkout", "-q", "main")
        shas["main"] = commit("0.2.0", "main")
        tips = dict(shas)
        # Merged: 0.2.0 merged back into main, then main merged into release/0.3.0, keeping its version.
        # The commit before that second merge stays on the branch without 0.2.0 in it.
        if merged:
            git("merge", "-q", "--no-ff", "-m", "Merge release/0.2.0", "release/0.2.0")
            tips["main"] = git("rev-parse", "HEAD")
            git("checkout", "-q", "release/0.3.0")
            git("merge", "-q", "--no-ff", "-X", "ours", "-m", "Merge main", "main")
            tips["release/0.3.0"] = shas["release/0.3.0+main"] = git("rev-parse", "HEAD")
        for branch in ("main", "release/0.2.0", "release/0.3.0", "hotfix/0.1.2"):
            git("update-ref", f"refs/remotes/origin/{branch}", tips[branch])
        # Named under release/0.4.0 without being it: a prefix match would take it for that branch.
        git("update-ref", "refs/remotes/origin/release/0.4.0/extra", shas["release/0.3.0"])
        return root, shas

    def checker_step(name: str) -> dict | None:
        return next((step for step in checker_steps if step.get("name") == name), None)

    # A fixture that cannot be built fails a check rather than raising, so every check after it still runs.
    try:
        repo, shas = release_repo()
        merged_repo, merged_shas = release_repo(merged=True)
    except (subprocess.CalledProcessError, OSError) as error:
        check("W17 the release fixture repository builds", False, f"{error}: {getattr(error, 'stderr', '')}")
        repo = merged_repo = SCRATCH
        shas = merged_shas = dict.fromkeys(("base", "main", "release/0.2.0", "release/0.3.0", "hotfix/0.1.2",
                                            "release/0.3.0+main"), "")

    # What a guard printed as well as its status, since its message names the release it refused for.
    def ran(step: dict, env: dict[str, str], cwd: Path) -> tuple[int, str]:
        done = subprocess.run(["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", str(step.get("run", ""))],
                              cwd=cwd, capture_output=True, text=True, timeout=60, env={**os.environ, **env})
        return done.returncode, done.stdout
    on_branch = checker_step("Check the commit is on its release or hotfix branch")
    check("W17 and a commit on the branch of the version it declares",
          on_branch is not None and env_of(on_branch, "COMMIT") == named
          and env_of(on_branch, "VERSION") == "${{ steps." + str((version_ids or [""])[0]) + ".outputs.version }}",
          f"{on_branch.get('env') if on_branch else None}")
    if on_branch is not None:
        def lands(sha: str, version: str) -> tuple[int, str]:
            status, _, outputs = run_step(on_branch, {"COMMIT": sha, "VERSION": version}, cwd=repo)
            return status, outputs.strip()
        check("W17 and a commit on release/<version> is accepted, naming that branch",
              lands(shas["release/0.2.0"], "0.2.0") == (0, "branch=release/0.2.0"),
              f"{lands(shas['release/0.2.0'], '0.2.0')}")
        check("W17 and a commit on hotfix/<version> is accepted, naming that branch",
              lands(shas["hotfix/0.1.2"], "0.1.2") == (0, "branch=hotfix/0.1.2"),
              f"{lands(shas['hotfix/0.1.2'], '0.1.2')}")
        check("W17 and a commit on another version's branch is refused",
              lands(shas["release/0.2.0"], "0.3.0")[0] == 1, f"{lands(shas['release/0.2.0'], '0.3.0')}")
        check("W17 and a commit only on main is refused, though its version's branch exists",
              lands(shas["main"], "0.2.0")[0] == 1, f"{lands(shas['main'], '0.2.0')}")
        check("W17 and a version with no branch of its own is refused, beside one whose name starts with it",
              lands(shas["release/0.3.0"], "0.4.0")[0] == 1, f"{lands(shas['release/0.3.0'], '0.4.0')}")

    # A spent number is refused before the approval: the version's tag names another commit. The same commit
    # is a resumed release and passes. 0.2.0 is tagged on release/0.2.0's commit in the fixture.
    spent = checker_step("Check the version's tag, if it exists, names this commit")
    check("W17 and the check refuses a version whose tag names another commit, before the suites run",
          spent is not None and env_of(spent, "COMMIT") == named
          and env_of(spent, "VERSION") == "${{ steps." + str((version_ids or [""])[0]) + ".outputs.version }}",
          f"{spent.get('env') if spent else None}")
    if spent is not None:
        other = ran(spent, {"VERSION": "0.2.0", "COMMIT": shas["release/0.3.0"]}, repo)
        resumed = ran(spent, {"VERSION": "0.2.0", "COMMIT": shas["release/0.2.0"]}, repo)[0]
        fresh = ran(spent, {"VERSION": "0.4.0", "COMMIT": shas["release/0.3.0"]}, repo)[0]
        check("W17 and refuses it naming the tag, while the same commit and an untagged version pass",
              other[0] == 1 and "tag 0.2.0 already names" in other[1] and (resumed, fresh) == (0, 0),
              f"other={other} resumed={resumed} fresh={fresh}")

    # A version below the newest release would be published after it. Equal is a resumed release, which the
    # tag step answers. Each version is run as the step would be handed it.
    newest = checker_step("Check the version is not below the newest release")
    check("W17 and a version not below the newest release",
          newest is not None and env_of(newest, "VERSION") == "${{ steps." + str((version_ids or [""])[0]) + ".outputs.version }}",
          f"{newest.get('env') if newest else None}")
    if newest is not None:
        below = run_step(newest, {"VERSION": "0.1.2"}, cwd=repo)[0]
        equal = run_step(newest, {"VERSION": "0.2.0"}, cwd=repo)[0]
        above = run_step(newest, {"VERSION": "0.3.0"}, cwd=repo)[0]
        check("W17 and a version below the newest release is refused", below == 1, f"{below}")
        check("W17 and the newest release itself, a resume, is not", equal == 0, f"{equal}")
        check("W17 and a tag that is not a release is not counted as one", above == 0, f"{above}")

    # main holds every release before the next is cut, and so does the commit cut. Unmerged, 0.2.0 is tagged
    # and not in main, so 0.3.0 is refused naming it, while 0.2.0 itself and a hotfix below it are not.
    # Merged, 0.2.0 is in main, and 0.3.0 is refused at a commit from before its branch merged main.
    merged = checker_step("Check every earlier release is in main and in the commit")
    check("W17 and every earlier release is in main and in the commit",
          merged is not None and env_of(merged, "VERSION") == "${{ steps." + str((version_ids or [""])[0]) + ".outputs.version }}"
          and env_of(merged, "COMMIT") == named,
          f"{merged.get('env') if merged else None}")
    if merged is not None:
        later, out = ran(merged, {"VERSION": "0.3.0", "COMMIT": shas["release/0.3.0"]}, repo)
        same = ran(merged, {"VERSION": "0.2.0", "COMMIT": shas["release/0.2.0"]}, repo)[0]
        lower = ran(merged, {"VERSION": "0.1.2", "COMMIT": shas["hotfix/0.1.2"]}, repo)[0]
        check("W17 and a release is refused while an earlier one is not in main, naming it",
              later == 1 and "release 0.2.0 is not in main" in out, f"status={later} out={out!r}")
        check("W17 and the unmerged release itself is not refused for being unmerged", same == 0, f"{same}")
        check("W17 and a lower version than the unmerged release is not either", lower == 0, f"{lower}")
        stale, stale_out = ran(merged, {"VERSION": "0.3.0", "COMMIT": merged_shas["release/0.3.0"]}, merged_repo)
        fresh = ran(merged, {"VERSION": "0.3.0", "COMMIT": merged_shas["release/0.3.0+main"]}, merged_repo)[0]
        check("W17 and a release is refused at a commit that lacks an earlier release main holds, naming it",
              stale == 1 and f"release 0.2.0 is not in {merged_shas['release/0.3.0']}" in stale_out,
              f"status={stale} out={stale_out!r}")
        check("W17 and accepted once its branch has merged main", fresh == 0, f"{fresh}")
    checked_out = [step.get("with") or {} for step in checker_steps if "actions/checkout" in str(step.get("uses", ""))]
    check("W17 and it reads the version at that commit",
          bool(checked_out) and " ".join(str(checked_out[0].get("ref", "")).split()) == "${{ inputs.commit }}",
          f"{checked_out}")
    # A release version only: a candidate belongs on the mutable channel. The step that reads it, alone.
    reading = [step for step in checker_steps if reads(step, "version", VERSION_READ)]
    check("W17 and it reads the version as <major>.<minor>.<patch> and nothing else",
          len(reading) == 1 and RELEASE_VERSION in run_commands(reading[0])
          and refuses(reading[0], "[[ ! $version =~ $release ]]"),
          run_commands(reading[0])[:200] if reading else "")

    approved = "${{ needs.check.outputs.commit }}"
    approved_version = "${{ needs.check.outputs.version }}"

    # The build: the commit the check passed, and the version it read, before Gradle runs at all.
    build_steps = job_steps(build_job)
    build_checkouts = [step.get("with") or {} for step in build_steps if "actions/checkout" in str(step.get("uses", ""))]
    check("W17 the build checks out the commit the check passed",
          [" ".join(str(w.get("ref", "")).split()) for w in build_checkouts] == [approved]
          and not any(w.get("repository") for w in build_checkouts), f"{build_checkouts}")
    # The version is read once, in the check, at the full SHA every later job checks out. A file at one commit
    # cannot change, so a later job re-reading it is a check that cannot fail. The artifact is what can differ,
    # and the uploader checks that.
    rereads = [f"{name}: {step.get('name')}" for name, job in rel_jobs.items() if name != checker_name
               for step in job_steps(job) if "payabli.version=" in run_commands(step)]
    check("W17 and no job after the check reads the version again", not rereads, f"{rereads}")
    test_checkouts = [step.get("with") or {} for step in test_steps if "actions/checkout" in str(step.get("uses", ""))]
    check("W17 the suites check out the commit the check passed",
          [" ".join(str(w.get("ref", "")).split()) for w in test_checkouts] == [approved]
          and not any(w.get("repository") for w in test_checkouts), f"{test_checkouts}")
    suites_run = set(re.findall(r":([A-Za-z0-9_-]+):test\b", " ".join(gradle_arguments(step) for step in test_steps)))
    check("W17 and run every suite ci.yml runs", bool(ci_suites) and ci_suites <= suites_run,
          f"missing={sorted(ci_suites - suites_run)}")
    check("W17 and the convention plugin tests",
          any("-p build-logic test" in gradle_arguments(step) for step in test_steps))
    publishes = [words for step in rel_steps for words in invocations(step, "gradlew") if "publish" in words]
    check("W17 and it runs the publish task once", len(publishes) == 1, f"{len(publishes)} invocations")
    check("W17 and publishes the committed version, with no override",
          bool(publishes) and not any(word.startswith("-Ppayabli.version") for word in publishes[0]),
          " ".join(publishes[0]) if publishes else "")
    # The tree a re-run completes from. A rebuild's bytes differ, and the uploader refuses those.
    kept = [step.get("with") or {} for step in build_steps if "actions/upload-artifact" in str(step.get("uses", ""))]
    check("W17 and keeps the tree it built", len(kept) == 1 and kept[0].get("name") == "staging-repo", f"{kept}")

    # The tag. Every check that needs no tag runs before it, so a missing setting spends no number.
    tagging = [step for step in gate_steps if "git tag -a" in run_commands(step)]
    tag_at = gate_steps.index(tagging[0]) if len(tagging) == 1 else None
    tag_commands = full_commands(tagging[0]) if len(tagging) == 1 else []
    pushed = run_commands(tagging[0]) if len(tagging) == 1 else ""
    ssh = ("GIT_SSH_COMMAND=ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes"
           " -o UserKnownHostsFile=$hosts")
    check("W17 exactly one step tags", len(tagging) == 1, f"{len(tagging)} tagging")
    # The key is what the ruleset admits, so the push has to go over SSH and authenticate with it alone,
    # against host keys read from GitHub rather than trusted on first use.
    pushes = [command for command in tag_commands if "git" in command and command[command.index("git"):][:2] == ["git", "push"]]
    check("W17 and it pushes the tag once, with the key and GitHub's host keys, and nothing else",
          pushes == [[ssh, "git", "push", "git@github.com:$GITHUB_REPOSITORY.git", "refs/tags/$VERSION"]],
          f"{pushes}")
    check("W17 and the key it pushes with is the deploy key",
          ["printf", "%s\\n", "$RELEASE_DEPLOY_KEY", ">", "$key"] in tag_commands, f"{tag_commands[:8]}")
    check("W17 and the host keys come from GitHub's API",
          ["gh", "api", "meta", "--jq", '.ssh_keys[] | "github.com " + .', ">", "$hosts"] in tag_commands,
          f"{tag_commands[:10]}")
    # A tag already on this commit is a resumed release: the tag and the push sit inside the guard that
    # skips them, so a re-run after a failed upload goes on to upload rather than failing at `git tag`.
    joined = [" ".join(command) for command in tag_commands]
    guard = joined.index("if [ -z $tagged ]") if "if [ -z $tagged ]" in joined else None
    close = joined.index("fi", guard) if guard is not None and "fi" in joined[guard:] else None
    inside = [i for i, command in enumerate(tag_commands)
              if command[:2] == ["git", "tag"] or (command[1:3] == ["git", "push"])]
    check("W17 and it tags and pushes only when the version is not yet tagged",
          guard is not None and close is not None and joined[guard + 1:guard + 2] == ["then"]
          and len(inside) == 2 and all(guard < i < close for i in inside),
          f"guard={guard} close={close} tag/push at {inside}")
    # A tag already on another commit is a spent number, and pushing over it is refused.
    check("W17 and it refuses a version already tagged on another commit",
          len(tagging) == 1 and refuses(tagging[0], "[ -n $tagged ] && [ $tagged != $COMMIT ]"), pushed[:200])
    # What the guard compares is read from the tag itself, and nowhere else. `tagged=$COMMIT` keeps every
    # word of the guard and refuses nothing, and a lookup under another name never finds the tag, so a
    # resume pushes it again and is refused.
    lookup = ["tagged=", "if [ -n $(git tag --list $VERSION) ]", "then", "tagged=$",
              "git rev-parse refs/tags/$VERSION^{commit}", "fi"]
    assigned = [word for command in tag_commands for word in command if word.startswith("tagged=")]
    check("W17 and what it compares is the commit the version's tag names",
          joined[:len(lookup)] == lookup and assigned == ["tagged=", "tagged=$"], f"{joined[:6]} {assigned}")
    # The named commit, never the run's own: the run's is main's head when the dispatch was made. Each
    # step's own env, because one step's correct value would otherwise stand in for another's.
    # The tag names the SDK, the version and the run, and no person: the repository is public and a tag is
    # permanent. The message is compared whole below; this says why when it fails.
    check("W17 and the tag names no person", "ACTOR" not in " ".join(" ".join(c) for c in tag_commands),
          f"{[c for c in tag_commands if c[:2] == ['git', 'tag']]}")
    check("W17 and it tags the commit and version the check approved, with the SDK, the version and the run",
          len(tagging) == 1 and env_of(tagging[0], "COMMIT") == approved
          and env_of(tagging[0], "VERSION") == approved_version
          and [command for command in tag_commands if command[:2] == ["git", "tag"]]
          == [["git", "tag", "-a", "$VERSION", "-m", "Payabli Android SDK $VERSION",
               "-m", "Released by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID", "$COMMIT"]],
          f"{[(env_of(step, 'COMMIT'), env_of(step, 'VERSION')) for step in tagging]}")
    # `gh` authenticates from GH_TOKEN and nothing else, so without it the host keys are never fetched.
    token = "${{ github.token }}"
    check("W17 and its gh command carries the job's token",
          len(tagging) == 1 and env_of(tagging[0], "GH_TOKEN") == token,
          f"{[env_of(step, 'GH_TOKEN') for step in tagging]}")

    # The newest-release refusal again, in the job that tags: a release cut while this one waited for its
    # approval has tagged a newer version since the check ran. Before the tag, and run on the fixture.
    again = [i for i, step in enumerate(gate_steps)
             if step.get("name") == "Check the version is not below the newest release"]
    check("W17 and the release job refuses a version below the newest release again, before it tags",
          len(again) == 1 and tag_at is not None and again[0] < tag_at
          and env_of(gate_steps[again[0]], "VERSION") == approved_version,
          f"at={again} tag={tag_at} {[env_of(gate_steps[i], 'VERSION') for i in again]}")
    if len(again) == 1:
        below = run_step(gate_steps[again[0]], {"VERSION": "0.1.2"}, cwd=repo)[0]
        above = run_step(gate_steps[again[0]], {"VERSION": "0.3.0"}, cwd=repo)[0]
        check("W17 and it refuses the version below and passes the one above", (below, above) == (1, 0),
              f"below={below} above={above}")

    # The merge-back check again, with refs fetched after the approval: a release cut while this one waited
    # is in neither main nor this commit. Before the tag, on the run's approved commit, run on both fixtures.
    regate = [i for i, step in enumerate(gate_steps)
              if step.get("name") == "Check again that every earlier release is in main and in the commit"]
    check("W17 and the release job checks every earlier release again, before it tags",
          len(regate) == 1 and tag_at is not None and regate[0] < tag_at
          and env_of(gate_steps[regate[0]], "VERSION") == approved_version
          and env_of(gate_steps[regate[0]], "COMMIT") == approved,
          f"at={regate} tag={tag_at}")
    if len(regate) == 1:
        step = gate_steps[regate[0]]
        unmerged = ran(step, {"VERSION": "0.3.0", "COMMIT": shas["release/0.3.0"]}, repo)[0]
        stale = ran(step, {"VERSION": "0.3.0", "COMMIT": merged_shas["release/0.3.0"]}, merged_repo)[0]
        fresh = ran(step, {"VERSION": "0.3.0", "COMMIT": merged_shas["release/0.3.0+main"]}, merged_repo)[0]
        check("W17 and it refuses an earlier release missing from main or the commit, and passes one in both",
              (unmerged, stale, fresh) == (1, 1, 0), f"unmerged={unmerged} stale={stale} fresh={fresh}")

    # Each guard the release job repeats is the check job's own script, word for word: two copies edited apart
    # leave the second refusing something else, or nothing, while every check above still finds its step.
    for first, again in (("Check the version is not below the newest release",
                          "Check the version is not below the newest release"),
                         ("Check every earlier release is in main and in the commit",
                          "Check again that every earlier release is in main and in the commit")):
        ours = checker_step(first)
        theirs = next((step for step in gate_steps if step.get("name") == again), None)
        check(f"W17 and the release job's copy of '{first}' runs the check job's script unchanged",
              ours is not None and theirs is not None and ours.get("run") == theirs.get("run"),
              f"check={ours is not None} release={theirs is not None}")

    # The subject, checked before the tag and before the assume. The role trusts the environment and the
    # setting that shapes the claim is GitHub's, so a mismatch found after the tag has spent the number.
    subject, expected = subject_checked(gate_steps, "release")
    assume_at, role = assumed_role(gate_steps)
    check("W17 it refuses any subject but the release environment's", subject is not None, expected)
    check("W17 and it authenticates to AWS", assume_at is not None, step_names(gate_steps))
    if subject is not None and tag_at is not None:
        check("W17 and the subject check runs before the tag", subject < tag_at, f"{subject} vs {tag_at}")
    if subject is not None and assume_at is not None:
        check("W17 and before the assume", subject < assume_at, f"{subject} vs {assume_at}")
    check("W17 the role it assumes comes from a variable", role == "${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}", role)
    check("W17 and no role ARN is written inline", "arn:aws:iam:" not in rel_text)

    uploader = next((i for i, step in enumerate(gate_steps) if "publish_staging.py" in run_commands(step)), None)
    uploads = [words for step in rel_steps for words in invocations(step, "publish_staging.py")]
    mentions = [word for step in rel_steps for word in run_commands(step).split()
                if word.endswith("publish_staging.py")]
    check("W17 it runs the uploader once", len(uploads) == 1 and len(mentions) == 1 and uploader is not None,
          f"{len(uploads)} invocations, {mentions}")
    words = uploads[0] if uploads else []
    check("W17 and to the release prefix", argument(words, "--prefix") == "maven", " ".join(words))
    if uploader is not None:
        given = argument(words, "--version") or ""
        source = env_of(gate_steps[uploader], given.lstrip("$").strip("{}"))
        check("W17 and the version it uploads is the one the check read", source == approved_version,
              f"--version {given} = {source}")
        check("W17 and the uploader runs unbuffered", env_of(gate_steps[uploader], "PYTHONUNBUFFERED") == "1",
              env_of(gate_steps[uploader], "PYTHONUNBUFFERED") or "not set")
    if uploader is not None and tag_at is not None:
        # The tag is the claim on the number. Uploading first writes keys under a version another commit
        # may yet take.
        check("W17 and the upload runs after the tag", tag_at < uploader, f"{tag_at} vs {uploader}")
    downloads = [step.get("with") or {} for step in gate_steps if "actions/download-artifact" in str(step.get("uses", ""))]
    check("W17 and it uploads the tree the build kept", len(downloads) == 1 and downloads[0].get("name") == "staging-repo",
          f"{downloads}")

    # One release at a time, and a running one is not cancelled: the keys it has written stay written.
    group = group_of(gate_job.get("concurrency"))
    check("W17 one release runs at a time", bool(group) and "${{" not in group, group)
    check("W17 and a running one is never cancelled", cancels_of(gate_job.get("concurrency")) == "False",
          cancels_of(gate_job.get("concurrency")) or "not set")

    # Notes and no assets, at the tag the check approved, after the upload. `--verify-tag` is what stops
    # `gh` creating the tag itself from main's head when the push above did not land.
    notes = [i for i, step in enumerate(gate_steps) if "gh release create" in run_commands(step)]
    created = [command for i in notes for command in full_commands(gate_steps[i]) if command[:3] == ["gh", "release", "create"]]
    check("W17 it creates the release once, with notes, at the tag it checked, and attaches nothing",
          created == [["gh", "release", "create", "$TAG", "--repo", "$GITHUB_REPOSITORY", "--verify-tag",
                       "--title", "Payabli Android SDK $TAG", "--notes-file", "$RUNNER_TEMP/release-notes.md"]]
          and len(notes) == 1 and env_of(gate_steps[notes[0]], "TAG") == approved_version,
          f"{created}")
    written = [command for i in notes for command in commands_of(gate_steps[i]) if command[:1] == ["printf"]]
    check("W17 and the notes it publishes are the ones the dispatch carried",
          written == [["printf", "%s\\n", "$RELEASE_NOTES", ">", "$RUNNER_TEMP/release-notes.md"]]
          and env_of(gate_steps[notes[0]], "RELEASE_NOTES") == "${{ inputs.release_notes }}",
          f"{written} {env_of(gate_steps[notes[0]], 'RELEASE_NOTES') if notes else ''}")
    # Before anything is tagged, so a blank body costs a re-dispatch rather than a spent number.
    checker_steps_all = job_steps(rel_jobs.get("check", {}))
    blank = next((i for i, step in enumerate(checker_steps_all)
                  if refuses(step, '[ -z ${RELEASE_NOTES//[[:space:]]/} ]')), None)
    check("W17 and the check refuses blank notes",
          blank is not None and env_of(checker_steps_all[blank], "RELEASE_NOTES") == "${{ inputs.release_notes }}",
          f"{blank}")
    if notes and uploader is not None:
        check("W17 and after the upload", uploader < notes[0], f"{uploader} vs {notes[0]}")
    check("W17 and nothing uploads a release asset", "gh release upload" not in " ".join(run_commands(s) for s in rel_steps))
    # A re-run whose release already exists leaves it alone, so the lookup decides whether a release is
    # written at all. One that matches any release reports "already exists" for every version after the
    # first and finishes green having written nothing.
    listed = [command for i in notes for command in commands_of(gate_steps[i]) if command[:3] == ["gh", "release", "list"]]
    check("W17 and it skips only a release at that same tag",
          listed == [["gh", "release", "list", "--repo", "$GITHUB_REPOSITORY", "--limit", "1000", "--json", "tagName",
                      "--jq", '.[] | select(.tagName == "$TAG") | .tagName']]
          and len(notes) == 1 and refuses_else(gate_steps[notes[0]]), f"{listed}")

    unpinned = [ref for ref in (str(step.get("uses")).strip() for step in rel_steps if step.get("uses"))
                if not PINNED.match(ref)]
    check("W17 every action it runs is pinned to a commit", not unpinned, " | ".join(unpinned))
    masked = unstoppable(rel_steps)
    check("W17 no step of it can fail without failing the job", not masked, " | ".join(masked))
    shell = ((rel.get("defaults") or {}).get("run") or {}).get("shell")
    check("W17 it runs its steps under a shell with pipefail", shell == "bash", f"{shell}")
    # The card reader credential goes to the steps that run Gradle, and the deploy key to the release
    # environment's job, each as one named secret in the step's env. Any other reach into the secrets
    # context is refused, `toJSON(secrets)` included: in a Gradle step it hands every repository secret to
    # build code.
    maven = {"${{ secrets.PAYABLI_MAVEN_US_PROD }}", "${{ secrets.PAYABLI_MAVEN_PW_PROD }}"}
    deploy_key = {"${{ secrets.RELEASE_DEPLOY_KEY }}"}
    stray, holding, granted = [], [], 0
    for name, job in rel_jobs.items():
        for step in job_steps(job):
            if not SECRETS_CONTEXT.search(json.dumps(step, default=str)):
                continue
            holding.append(step)
            env = {var: " ".join(str(value).split()) for var, value in (step.get("env") or {}).items()}
            reached = {value for value in env.values() if SECRETS_CONTEXT.search(value)}
            outside = {key: value for key, value in step.items() if key != "env"}
            allowed = (maven if "gradlew" in run_commands(step)
                       else deploy_key if name == gate_name else set())
            if reached - allowed or SECRETS_CONTEXT.search(json.dumps(outside, default=str)):
                stray.append(f"{step.get('name', '')}: {sorted(reached - allowed)}")
            granted += sum(1 for value in env.values() if value in allowed)
    # And nowhere but those step envs: a job- or workflow-level env, a `with:`, or anything else a job
    # carries reaches every step beneath it. Every mention in the document has to be one of the grants.
    mentions = len(SECRETS_CONTEXT.findall(json.dumps(rel, default=str)))
    check("W17 only a Gradle step or the release job's key holds a secret, each by name",
          bool(holding) and not stray and mentions == granted,
          " | ".join(stray) + f" | {mentions} mentions, {granted} granted")
    check("W17 no credential is declared for the whole workflow", not (rel.get("env") or {}),
          f"{sorted(rel.get('env') or {})}")

    check("W17 no step exits except to refuse", not early_exits(rel_steps), " | ".join(early_exits(rel_steps)))

    # The structure, pinned exactly. Each checks above reads words; these keys are how a job or step steps
    # around them without touching those words. A step `if:` skips a guard, `continue-on-error` or
    # `shell:` masks one, a job-level `env` or `defaults` reaches every step beneath it, a wider grant or
    # another runner changes what the job can do, and `$GITHUB_ENV` rewrites a later step's environment.
    # So a change to any of these is made here as well as in the workflow.
    shape = {
        checker_name: ({"name", "outputs", "permissions", "runs-on", "steps"},
                       {"contents": "read", "actions": "read"}),
        tester: ({"environment", "name", "needs", "permissions", "runs-on", "steps"}, {"contents": "read"}),
        builder: ({"environment", "name", "needs", "permissions", "runs-on", "steps"}, {"contents": "read"}),
        gate_name: ({"concurrency", "environment", "name", "needs", "permissions", "runs-on", "steps"},
                    {"contents": "write", "id-token": "write"}),
    }
    check("W17 its jobs are exactly the check, the suites, the build and the release",
          len(shape) == 4 and set(rel_jobs) == set(shape), f"{sorted(rel_jobs)} vs {sorted(shape)}")
    for name, (keys, grant) in shape.items():
        job = rel_jobs.get(name, {})
        check(f"W17 the {name or '?'} job carries exactly its keys", set(job) == keys, f"{sorted(set(job) ^ keys)}")
        check(f"W17 and exactly its permissions", job.get("permissions") == grant, f"{job.get('permissions')}")
        check(f"W17 and runs on a GitHub-hosted runner", job.get("runs-on") == "ubuntu-latest", f"{job.get('runs-on')}")
    top = {"on" if key is True else key for key in rel}
    check("W17 the workflow carries exactly its keys", top == {"name", "on", "permissions", "defaults", "jobs"},
          f"{sorted(top)}")
    check("W17 and grants read at the top and nothing more", rel.get("permissions") == {"contents": "read"},
          f"{rel.get('permissions')}")
    extra = [f"{step.get('name') or step.get('uses')}: {sorted(set(step) - {'name', 'id', 'uses', 'with', 'env', 'run'})}"
             for step in rel_steps if set(step) - {"name", "id", "uses", "with", "env", "run"}]
    check("W17 no step carries a condition, a shell, or anything but name, id, uses, with, env and run",
          not extra, " | ".join(extra))
    check("W17 no step rewrites a later step's environment or path",
          "GITHUB_ENV" not in rel_text and "GITHUB_PATH" not in rel_text)

    # A release names a commit that passed ci.yml on main, and reads only the run's conclusion. So what
    # makes that conclusion honest is part of the release: a job or a step allowed to fail leaves the run
    # green behind a red suite, a run cancelled by the next merge is one that never passed, and a suite
    # piped without pipefail reports the pipe.
    #
    # On the steps as well as the job, and on what those steps run as well as on how they are declared.
    # `continue-on-error` on a unit-test step keeps its job green after a failure, and so does
    # `|| echo ignored` after the command, with nothing declared at all.
    soft = []
    for name, job in sorted((ci_doc.get("jobs") or {}).items()):
        if not isinstance(job, dict):
            continue
        if job.get("continue-on-error"):
            soft.append(name)
        # The one deliberate skip among the suites: the card-present reports need the card reader
        # credential, which a fork's pull request never receives, so they are skipped there rather than
        # failing on an authentication error.
        soft.extend(unstoppable(job.get("steps") or [], f"{name}: ",
                                allowed_if=("env.PAYABLI_MAVEN_PASSWORD != ''",)))
    check("W17 nothing in ci.yml is allowed to fail without failing the run", not soft, " | ".join(soft))
    # The allowed expression, not "anything but the word true": `${{ true }}` and
    # `${{ github.ref == github.ref }}` both cancel and both survive an inequality. `concurrency` may also
    # be a bare string, which is a group with no cancellation to read.
    ci_cancels = cancels_of(ci_doc.get("concurrency"))
    check("W17 and ci.yml cancels no running push, which is what a release names",
          ci_cancels in ("", "False", "${{ github.event_name == 'pull_request' }}"), ci_cancels)
    # A group holds one waiting run and a newer one replaces it, whatever cancel-in-progress says, so a
    # push run grouped with another push can be dropped before it runs. The same commit pushed to two
    # branches is two pushes, so the group is the run itself.
    ci_group = " ".join(group_of(ci_doc.get("concurrency")).split())
    check("W17 and ci.yml puts each push run in a group of its own, so none is replaced while it waits",
          ci_group == "ci-${{ github.event_name == 'pull_request' && github.ref || github.run_id }}", ci_group)
    # A release is cut from its release or hotfix branch, so CI runs on pushes there as well as on main.
    ci_on = (ci_doc.get(True) if True in ci_doc else ci_doc.get("on")) or {}
    for event in ("push", "pull_request"):
        check(f"W17 and ci.yml runs on {event} to main, release and hotfix branches",
              ((ci_on.get(event) or {}).get("branches")) == PROTECTED_BRANCHES,
              f"{(ci_on.get(event) or {}).get('branches')}")
    ci_shell = ((ci_doc.get("defaults") or {}).get("run") or {}).get("shell")
    check("W17 and ci.yml runs its steps under a shell with pipefail", ci_shell == "bash", f"{ci_shell}")
    # A skipped job is not a failed one, so the run concludes success with that job's suite never run. The
    # one condition in the file is the fork and Dependabot gate, which a push to main always passes; any
    # other is a finding. And one job's `defaults` shell replaces the workflow's for every step in it.
    FORK_GATE = ("github.event_name != 'pull_request' || (github.event.pull_request.head.repo.full_name"
                 " == github.repository && github.event.pull_request.user.login != 'dependabot[bot]')")
    ci_jobs = {name: job for name, job in (ci_doc.get("jobs") or {}).items() if isinstance(job, dict)}
    # By key and not by value: YAML reads `if: false` as the boolean, which is falsy.
    skipped = {name: condition(job) for name, job in ci_jobs.items() if "if" in job and condition(job) != FORK_GATE}
    check("W17 and no ci.yml job can be skipped on a push to main", not skipped, f"{skipped}")
    overridden = sorted(name for name, job in ci_jobs.items() if job.get("defaults"))
    check("W17 and no ci.yml job replaces the workflow's shell", not overridden, f"{overridden}")
    ci_exits = early_exits([step for job in ci_jobs.values() for step in job_steps(job)])
    check("W17 and no ci.yml step exits except to refuse", not ci_exits, " | ".join(ci_exits))

    # The signature gate is the pull request's own guarantee, and a release names a commit that
    # passed CI on main, so a gate inside CI is one a release depends on through CI. The gate runs
    # in a workflow of its own, CI carries none of it, and the release carries its own copy before
    # the publish. The four commands are compared parsed and in order, because a flattened
    # substring match passes an echo carrying the words and a diff run before the regeneration.
    def gate_commands(modules):
        records = [f"{module}/api/release.txt" for module in modules]
        return [["rm", *records],
                ["./gradlew", *[f":{module}:metalavaGenerateSignatureRelease" for module in modules]],
                ["git", "ls-files", "--error-unmatch", *records],
                ["git", "diff", "--exit-code", "--", *records]]
    # Every published module that declares code. :taptopay needs the card reader credential to compile, so
    # the pull request checks it in a job of its own; the release, which holds the credential, checks all four.
    GATE_FREE = gate_commands(["core", "payin", "telemetry"])
    GATE_CARD = gate_commands(["taptopay"])
    GATE_COMMANDS = gate_commands(["core", "payin", "taptopay", "telemetry"])
    gate_doc = workflow_doc(GATE_WORKFLOW)
    gate_on = (gate_doc.get(True) if True in gate_doc else gate_doc.get("on")) or {}
    gate_jobs = {name: job for name, job in (gate_doc.get("jobs") or {}).items()
                 if isinstance(job, dict)}
    gate_steps = [step for job in gate_jobs.values() for step in job_steps(job)]
    gate = [step for step in gate_steps if step.get("name") == "Public surface"]
    check("W17 the gate workflow runs on pull requests to main, release and hotfix branches, and nothing else",
          set(gate_on) == {"pull_request"}
          and (gate_on.get("pull_request") or {}).get("branches") == PROTECTED_BRANCHES,
          f"{sorted(gate_on)}")
    check("W17 and it is two jobs, each holding the gate as its one step",
          set(gate_jobs) == {"gate", "card-present"} and len(gate) == 2
          and all([step.get("name") for step in job_steps(job) if step.get("run")] == ["Public surface"]
                  for job in gate_jobs.values()),
          f"{sorted(gate_jobs)} {[step.get('name') for step in gate_steps]}")
    def gate_of(job_name):
        return next((step for step in job_steps(gate_jobs.get(job_name, {})) if step.get("name") == "Public surface"), {})
    check("W17 and the credential-free job checks :core, :payin and :telemetry",
          commands_of(gate_of("gate")) == GATE_FREE, f"{commands_of(gate_of('gate'))}")
    check("W17 and the card-present job checks :taptopay",
          commands_of(gate_of("card-present")) == GATE_CARD, f"{commands_of(gate_of('card-present'))}")
    check("W17 and CI carries no gate, so a release never depends on it through CI",
          not [step for job in ci_jobs.values() for step in job_steps(job)
               if step.get("name") == "Public surface"], "")
    release_build_steps = job_steps(
        (workflow_doc(RELEASE_WORKFLOW).get("jobs") or {}).get("build") or {})
    release_gate = [i for i, step in enumerate(release_build_steps)
                    if step.get("name") == "Public surface"]
    release_publish = [i for i, step in enumerate(release_build_steps)
                       if step.get("name") == "Publish to the staging directory"]
    check("W17 and the release runs the gate's four commands before the publish",
          len(release_gate) == 1 and len(release_publish) == 1
          and release_gate[0] < release_publish[0]
          and commands_of(release_build_steps[release_gate[0]]) == GATE_COMMANDS,
          f"{[step.get('name') for step in release_build_steps]}")
    # Every Gradle step in the suites and the build resolves :taptopay, which needs the card reader credential,
    # so one that lacks the pair fails on a clean runner and stops the release.
    release_jobs = workflow_doc(RELEASE_WORKFLOW).get("jobs") or {}
    release_gradle = [step for name in ("test", "build") for step in job_steps(release_jobs.get(name) or {})
                      if "gradlew" in run_commands(step)]
    lacking = [str(step.get("name", "")) for step in release_gradle
               if not {"PAYABLI_MAVEN_USER", "PAYABLI_MAVEN_PASSWORD"} <= set(step.get("env") or {})]
    check("W17 and every Gradle step in the suites and the build holds the card reader credential",
          bool(release_gradle) and not lacking, " | ".join(lacking))


    # main takes pull requests from release, hotfix, Dependabot and ci branches only. A ruleset cannot name a
    # source branch, so this job is the rule, and it is run on the names it decides rather than read.
    source_doc = workflow_doc(SOURCE_WORKFLOW)
    source_on = (source_doc.get(True) if True in source_doc else source_doc.get("on")) or {}
    source_pr = source_on.get("pull_request_target") or {}
    # main's copy judges the pull request, so one that edits this file is judged by what it would replace.
    # Safe only while the job checks nothing out and holds no token, which the next checks hold.
    check("W18 the source-branch workflow runs main's copy on pull requests to main, and nothing else",
          set(source_on) == {"pull_request_target"} and source_pr.get("branches") == ["main"], f"{source_on}")
    # The default types miss a pull request retargeted to main, which arrives as `edited`.
    check("W18 and on a pull request retargeted to main",
          {"opened", "synchronize", "reopened", "edited"} <= set(source_pr.get("types") or []),
          f"{source_pr.get('types')}")
    check("W18 and it holds no token", source_doc.get("permissions") == {}, f"{source_doc.get('permissions')}")
    source_steps = steps_of(source_doc)
    sourced = [step for step in source_steps if step.get("run")]
    check("W18 and it is one step, with no checkout", len(source_steps) == 1 and len(sourced) == 1,
          f"{[step.get('name') or step.get('uses') for step in source_steps]}")
    # Through the environment: a branch name interpolated into the script is parsed as shell.
    source_env = {key: " ".join(str(value).split()) for key, value in ((sourced[0].get("env") or {}) if sourced else {}).items()}
    check("W18 and the branch and its repository reach the script through the environment",
          len(sourced) == 1 and source_env.get("HEAD_REF") == "${{ github.head_ref }}"
          and source_env.get("HEAD_REPO") == "${{ github.event.pull_request.head.repo.full_name }}"
          and "${{" not in str(sourced[0].get("run", "")), f"{sourced[0] if sourced else ''}")
    if len(sourced) == 1:
        # A fork's branch can carry any name, so a release branch from a fork is refused.
        forked = run_step(sourced[0], {"HEAD_REF": "release/0.2.0", "HEAD_REPO": "someone/sdk-android",
                                       "GITHUB_REPOSITORY": "payabli/sdk-android"})[0]
        check("W18 and a release branch from a fork is refused", forked == 1, f"status={forked}")
        for branch, status in (("release/0.2.0", 0), ("hotfix/0.2.1", 0), ("dependabot/github_actions/actions-1", 0),
                               ("ci/release-workflow", 0), ("ci/", 1),
                               ("feat/ci-release-branches", 1), ("release", 1), ("release/", 1),
                               ("dependabot/", 1), ("main", 1), ("x/release/0.2.0", 1)):
            ran = run_step(sourced[0], {"HEAD_REF": branch, "HEAD_REPO": "payabli/sdk-android",
                                        "GITHUB_REPOSITORY": "payabli/sdk-android"})[0]
            check(f"W18 and a pull request from {branch} is {'accepted' if status == 0 else 'refused'}",
                  ran == status, f"status={ran}")

    # W19 no secret reaches code nobody has reviewed. A pull request runs its own copy of a workflow and a
    # dispatch runs the chosen branch's, so a job that names a secret is one a branch author can rewrite to
    # print it. Every secret is an environment secret, and a job reads one only from an environment that
    # releases it to main, release/* and hotfix/* (ci-protected), to the release or the mirror after a reviewer, or,
    # for the one job that builds a pull request's code with the card reader credential, after a reviewer
    # approves that run (ci-pull-request). A job calling a reusable workflow cannot name an environment, and
    # the called job can read an environment secret only when the caller passes it by name, so the caller
    # passes exactly its own set and the called job, in ci-protected, resolves them.
    # A qa run reading the sandbox credentials would authenticate against the wrong service, and a secret not
    # passed reads as an empty string with no error, which is how run 40999428148 lost its entry point.
    for name, job_name, suffix in (("live-qa.yml", "qa", "QA"), ("live-sandbox.yml", "sandbox", "SBX")):
        caller = ((workflow_doc(name).get("jobs") or {}).get(job_name) or {})
        own = [f"PAYABLI_CLIENT_ID_{suffix}", f"PAYABLI_CLIENT_SECRET_{suffix}", f"PAYABLI_ENTRY_{suffix}",
               "SLACK_BOT_TOKEN"]
        expected = {key: "${{ secrets.%s }}" % key for key in own}
        check(f"W19 {name} passes the {suffix} credentials by name, and no other secret",
              caller.get("secrets") == expected and (caller.get("with") or {}).get("secrets-suffix") == suffix,
              f"secrets={caller.get('secrets')} suffix={(caller.get('with') or {}).get('secrets-suffix')}")
    CARD_PRESENT_ENV = "${{ github.event_name == 'pull_request' && 'ci-pull-request' || 'ci-protected' }}"
    allowed = {"ci-protected", "release", "card-reader-mirror"}
    for path in sorted(WORKFLOWS.glob("*.yml")):
        doc = workflow_doc(path.name)
        for name, job in ((doc.get("jobs") or {}).items()):
            if not isinstance(job, dict):
                continue
            dumped = yaml.safe_dump(job)
            # A secret named by expression, `secrets[format(...)]`, is still a secret this job reads.
            held = sorted((set(re.findall(r"secrets\.([A-Za-z0-9_]+)", dumped)) - {"GITHUB_TOKEN"})
                          | ({"secrets[...]"} if "secrets[" in dumped else set()))
            if not held and job.get("secrets") != "inherit":
                continue
            # The two live callers are held by the row above, and the jobs they call by this loop, which reads
            # them in their own file. Any other job passing secrets to a workflow is held here, where it fails:
            # a caller cannot name an environment, so nothing has decided which branches its secrets reach.
            if (path.name, name) in (("live-qa.yml", "qa"), ("live-sandbox.yml", "sandbox")):
                continue
            environment = " ".join(str(job.get("environment", "")).split())
            # The two jobs that build a pull request's code with the card reader credential.
            expected = (CARD_PRESENT_ENV if (path.name, name) in (("ci.yml", "card-present"),
                                                                ("public-surface.yml", "card-present")) else None)
            check(f"W19 {path.name} {name} reads {', '.join(held) or 'inherited secrets'} only from an environment",
                  environment == expected if expected else environment in allowed,
                  f"environment={environment or 'none'}")

    # W20 the analysis runs from main's copy on `workflow_run`, builds and runs nothing from the tree it reads,
    # and forces where the token goes: a branch's `sonar-project.properties` chooses what is measured, never
    # the server, the organization or the project.
    sonar_doc = workflow_doc("sonar.yml")
    sonar_on = (sonar_doc.get(True) if True in sonar_doc else sonar_doc.get("on")) or {}
    check("W20 sonar.yml runs after CI completes, and on nothing else",
          set(sonar_on) == {"workflow_run"} and (sonar_on.get("workflow_run") or {}).get("workflows") == ["CI"]
          and (sonar_on.get("workflow_run") or {}).get("types") == ["completed"], f"{sonar_on}")
    sonar_steps = steps_of(sonar_doc)
    ran_tree = [str(step.get("name") or step.get("uses")) for step in sonar_steps
                if any(word in run_commands(step) for word in ("gradlew", "./", "bash .", "python3 ."))]
    check("W20 and no step builds or runs anything from the tree", not ran_tree, f"{ran_tree}")
    sonar_checkouts = [step.get("with") or {} for step in sonar_steps if "actions/checkout" in str(step.get("uses", ""))]
    check("W20 and it checks out the revision the triggering run tested",
          [" ".join(str(w.get("ref", "")).split()) for w in sonar_checkouts] == ["${{ github.event.workflow_run.head_sha }}"],
          f"{sonar_checkouts}")
    # CI skips card-present by the pull request's author, so the analysis has to refuse by the same field: a
    # maintainer's push to a Dependabot pull request is triggered by the maintainer, and its card-present
    # reports were never built.
    newest_run = " ".join(str(next((step for step in sonar_steps if step.get("id") == "newest"), {}).get("run", "")).split())
    check("W20 and a Dependabot pull request is refused by its author, the field CI skips card-present by",
          "--jq '\"\\(.head.sha) \\(.user.login)\"'" in newest_run
          and 'if [ "$author" = "dependabot[bot]" ]; then echo "newest=false" >> "$GITHUB_OUTPUT"' in newest_run
          and "github.event.pull_request.user.login != 'dependabot[bot]'"
          in " ".join(str((((workflow_doc("ci.yml").get("jobs") or {}).get("card-present")) or {}).get("if", "")).split()),
          newest_run[:300])
    identify = next((step for step in sonar_steps if step.get("id") == "pr"), {})
    forced = run_commands(identify)
    check("W20 and the server, organization and project are forced on the command line",
          "-Dsonar.host.url=https://sonarcloud.io" in forced and "-Dsonar.organization=payabli" in forced
          and "-Dsonar.projectKey=payabli_sdk-android" in forced, forced[:200])
    # The configuration is main's: written from the commit this workflow was read from to a path outside the
    # workspace, with every copy the branch carries deleted, and handed to the scanner by name.
    config = next((step for step in sonar_steps if step.get("name") == "Take the configuration from main"), {})
    check("W20 and the scanner's configuration is read from main, outside the workspace",
          (config.get("env") or {}).get("MAIN_SHA") == "${{ github.sha }}"
          and "git --no-replace-objects show $MAIN_SHA:sonar-project.properties > $RUNNER_TEMP/sonar-project.properties"
          in run_commands(config), f"{config}")
    check("W20 and every copy the branch carries is deleted before the scan",
          "find . -name sonar-project.properties -not -path */.git/* -delete" in run_commands(config),
          run_commands(config)[:200])
    check("W20 and the scanner is pointed at that copy",
          "-Dproject.settings=$RUNNER_TEMP/sonar-project.properties" in forced, forced[:300])
    # The artifacts were built by the pull request's own CI. They unpack outside the workspace, after the
    # configuration is read, and only files under a module's reports or classes are copied in, so nothing in
    # one reaches `.git` or a configuration file.
    downloads = [step for step in sonar_steps if "download-artifact" in str(step.get("uses", ""))]
    check("W20 and the configuration is read before any artifact arrives",
          config in sonar_steps and bool(downloads)
          and all(sonar_steps.index(config) < sonar_steps.index(step) for step in downloads), "")
    check("W20 and every artifact unpacks outside the workspace",
          bool(downloads) and all(" ".join(str((step.get("with") or {}).get("path", "")).split())
                                  == "${{ runner.temp }}/artifacts" for step in downloads),
          f"{[(step.get('with') or {}).get('path') for step in downloads]}")
    intake = next((step for step in sonar_steps if step.get("name") == "Take the reports and classes in"), {})
    intake_run = run_commands(intake)
    check("W20 and the intake refuses a symbolic link",
          "find $STAGED -type l -print -quit" in intake_run and "exit 1" in intake_run, intake_run[:200])
    check("W20 and refuses a symbolic link anywhere in the checkout it copies into",
          "find $GITHUB_WORKSPACE -path $GITHUB_WORKSPACE/.git -prune -o -type l -print -quit" in intake_run
          and intake_run.index("$GITHUB_WORKSPACE -path") < intake_run.index("cp --parents"), intake_run[:300])
    check("W20 and copies only a module's reports and classes, file by file",
          "find . -type f -printf %P\\0" in intake_run
          and "^[A-Za-z0-9_-]+/build/ ( reports | intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes ) /"
          in intake_run and "cp --parents $file $GITHUB_WORKSPACE" in intake_run, intake_run[:400])
    check("W20 and the intake runs after every download and before anything reads the workspace",
          intake in sonar_steps and bool(downloads) and identify in sonar_steps
          and all(sonar_steps.index(step) < sonar_steps.index(intake) for step in downloads)
          and sonar_steps.index(intake) < sonar_steps.index(identify), "")
    scanning = [step for step in sonar_steps if "sonarqube-scan-action" in str(step.get("uses", ""))]
    check("W20 and the scanner is handed exactly those arguments, once the revision is still the newest",
          len(scanning) == 1 and " ".join(str((scanning[0].get("with") or {}).get("args", "")).split())
          == "${{ steps.pr.outputs.args }}" and " ".join(str(scanning[0].get("if", "")).split())
          == "steps.newest.outputs.newest == 'true'", f"{scanning}")
    check("W20 and ci.yml no longer holds SONAR_TOKEN", "SONAR_TOKEN" not in workflow_text("ci.yml"), "")

    # W21 every third-party action is pinned to a full commit SHA, with the version it stands for in a
    # trailing comment, and every workflow declares its own token and its own shell. A tag runs whatever its
    # owner points it at on the day; `defaults: run: shell: bash` is what turns on pipefail. Read off the text,
    # since YAML drops the comment. Local `./` actions are exempt.
    PINNED = re.compile(r"^\s*(?:-\s*)?uses:\s*[^\s.][^\s@]*@[0-9a-f]{40} # v\d+(?:\.\d+)*\s*$")
    for path in sorted(WORKFLOWS.glob("*.yml")):
        text = workflow_text(path.name)
        loose = [line.strip() for line in text.splitlines()
                 if re.match(r"^\s*(?:-\s*)?uses:\s*[^\s.]", line) and not PINNED.match(line)]
        check(f"W21 {path.name} pins every third-party action to a commit, its version in a comment",
              not loose, " | ".join(loose))
        doc = workflow_doc(path.name)
        check(f"W21 {path.name} declares its own token", "permissions" in doc, f"{sorted(map(str, doc))}")
        shell = ((doc.get("defaults") or {}).get("run") or {}).get("shell")
        check(f"W21 {path.name} runs its steps under bash, so pipefail is on", shell == "bash", f"{shell}")
    # The matcher, both ways: a tag fails it and a pin with its version passes, so the check is not vacuous.
    check("W21 the pin matcher refuses a tag", not PINNED.match("      - uses: actions/checkout@v7"))
    check("W21 and refuses a pin with no version comment",
          not PINNED.match("      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1"))
    check("W21 and accepts a pin with its version",
          bool(PINNED.match("      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1")))

    # W22 the sabotage run is split across a matrix, and each job takes the shard of its own index, so the
    # jobs cover every row whatever the matrix lists. A shard numbered by hand can be listed twice and leave
    # another's rows untested while every job passes.
    sabotage_job = (workflow_doc("scripts.yml").get("jobs") or {}).get("sabotage") or {}
    runs = [" ".join(str(step.get("run", "")).split()) for step in job_steps(sabotage_job)
            if "sabotage.py" in str(step.get("run", ""))]
    check("W22 each sabotage job runs the shard of its own index",
          runs == ["python3 .github/scripts/tests/sabotage.py --shard ${{ strategy.job-index }}/${{ strategy.job-total }}"],
          f"{runs}")
    # W23 a pull request's CI builds the pull request's head, which is the one revision the Sonar run is
    # handed, so the classes and coverage it reads come from the tree it analyses. A push run has no merge
    # commit and builds `github.sha`.
    ci_checkouts = [(jn, step.get("with") or {}) for jn, job in (workflow_doc("ci.yml").get("jobs") or {}).items()
                    for step in job_steps(job) if "actions/checkout" in str(step.get("uses", ""))]
    check("W23 every ci.yml checkout builds a pull request's head",
          bool(ci_checkouts) and all(str(with_.get("ref", "")).strip()
                                     == "${{ github.event.pull_request.head.sha || github.sha }}"
                                     for _, with_ in ci_checkouts), f"{ci_checkouts}")

    # The split itself is sabotage.py's own, compiled from its source as W15 does the pin resolver.
    shard_nodes = [node for node in ast.parse(SABOTAGE.read_text()).body
                   if isinstance(node, ast.FunctionDef) and node.name == "shard"]
    shard_scope = {"re": re}
    exec(compile(ast.Module(body=shard_nodes, type_ignores=[]), str(SABOTAGE), "exec"), shard_scope)
    split = shard_scope.get("shard", lambda rows, spec: None)
    rows = list(range(23))
    covered = [sorted(sum((split(rows, f"{i}/{n}") or [] for i in range(n)), [])) for n in range(1, 8)]
    check("W22 and the shards together take every row exactly once", all(c == rows for c in covered), "")
    check("W22 and a shard past the total, or a malformed one, is refused",
          all(split(rows, spec) is None for spec in ("6/6", "1/0", "x", "1", "-1/3", "")), "")


def mirror_script_source() -> Path:
    """Where the mirror script being tested is: the harness's copy while `sabotage.py` is driving."""
    return Path(os.environ.get("NIGHTLY_MIRROR_SCRIPT", SDK / ".github/scripts/mirror_card_reader.py"))


def test_mirror_script():
    """The mirror script's own decisions, none of which needs the vendor or the bucket.

    `--propose` writes into a file whose blocks are permanent once published, so what it may change is
    checked against the source rather than trusted: one new entry, and every byte already there kept.
    """
    source_path = mirror_script_source()
    spec = importlib.util.spec_from_file_location("mirror_card_reader", source_path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    source = source_path.read_text()

    def refused(fn, *args) -> bool:
        try:
            with redirect_stdout(io.StringIO()):
                fn(*args)
        except SystemExit:
            return True
        except Exception:  # a refusal is an exit with a reason; a traceback is not one
            return False
        return False

    check("M1 RELEASES read from the source is the RELEASES the script runs with",
          mod.pinned(source) == mod.RELEASES)

    coords = [("com/fiserv/ch", "ttp-payment", "9.9.9", {"pom": "a" * 64, "aar": "b" * 64, "module": "c" * 64}),
              ("com", "magiccube", "8.8", {"pom": "d" * 64, "aar": "e" * 64})]
    edited = mod.insert(source, "9.9.9", coords)
    check("M2 a proposed version adds exactly its own entry",
          mod.pinned(edited) == {**mod.RELEASES, "9.9.9": coords})
    check("M2 and every line already there is kept as it was",
          edited.replace(mod.render("9.9.9", coords), "", 1) == source)
    check("M2 and the block renders back to the coordinates it was given",
          mod.pinned("RELEASES = {\n" + mod.render("9.9.9", coords) + "}\n") == {"9.9.9": coords})
    check("M3 a source without the marker is refused", refused(mod.insert, source.replace(mod.MARKER, ""), "9.9.9", coords))
    check("M3 and a source with it twice", refused(mod.insert, source + mod.MARKER, "9.9.9", coords))
    outside = source.replace(mod.MARKER, "").replace("\n}\n", "\n}\n" + mod.MARKER, 1)
    check("M3 and a marker outside RELEASES, where the block would pin nothing",
          refused(mod.insert, outside, "9.9.9", coords))

    # A transitive two reader versions share is one published path, so the new block has to agree with the old.
    reused = [c for c in mod.RELEASES[min(mod.RELEASES)] if c[1] == "magiccube"][0]
    same = [coords[0], ("com", "magiccube", reused[2], dict(reused[3]))]
    check("M3 a block reusing a pinned transitive at its pinned digests is accepted",
          mod.pinned(mod.insert(source, "9.9.9", same))["9.9.9"] == same)
    other = [coords[0], ("com", "magiccube", reused[2], {**reused[3], "aar": "f" * 64})]
    check("M3 and one reusing it at other digests is refused", refused(mod.insert, source, "9.9.9", other))
    check("M3 and the refusal names only the path that differs",
          mod.conflicts(mod.RELEASES, other) == [mod.rel_path("com", "magiccube", reused[2], "aar")],
          f"{mod.conflicts(mod.RELEASES, other)}")

    pom = ('<project xmlns="http://maven.apache.org/POM/4.0.0"><dependencies>'
           "<dependency><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-stdlib</artifactId>"
           "<version>1.9.0</version></dependency>{}</dependencies></project>")
    cube = "<dependency><groupId>com</groupId><artifactId>magiccube</artifactId><version>{}</version></dependency>"
    check("M4 the transitive's version is read from a namespaced POM",
          mod.magiccube_version(pom.format(cube.format("3.5.1"))) == "3.5.1")
    check("M4 and a property in its place is refused",
          refused(mod.magiccube_version, pom.format(cube.format("${mc.version}"))))
    check("M4 and so is a POM declaring it twice",
          refused(mod.magiccube_version, pom.format(cube.format("3.5.1") + cube.format("3.5.2"))))
    check("M4 and one not declaring it", refused(mod.magiccube_version, pom.format("")))

    check("M5 a version is digits and dots", bool(mod.VERSION.fullmatch("1.1.5.1")))
    for bad in ('1.1"; import os', "1.1.5.1\n", "", "1..1"):
        check(f"M5 and {bad!r} is refused", not mod.VERSION.fullmatch(bad))

    env = {k: v for k, v in os.environ.items() if k != "GPR_TOKEN"}
    def run(*args):
        r = subprocess.run([sys.executable, str(source_path), *args], capture_output=True, text=True, env=env)
        return r.returncode, r.stdout + r.stderr
    code, out = run("--version", "1.1.4.1", "--propose")
    check("M6 --propose refuses a version already pinned, before any network", code != 0 and "already pinned" in out, out[-200:])
    code, out = run("--version", "1.1;x", "--propose")
    check("M6 and a dispatch input that is not a version", code != 0 and "not a version" in out, out[-200:])
    code, out = run("--all", "--propose")
    check("M6 and --propose with --all", code != 0 and "--propose" in out, out[-200:])
    code, out = run("--all", "--version", "1.1.4.1")
    check("M7 --all and --version are one or the other", code != 0 and "one of" in out, out[-200:])
    code, out = run()
    check("M7 and one of them is required", code != 0 and "one of" in out, out[-200:])
    code, out = run("--all")
    check("M7 --all accepts every pinned version and reaches the credential check",
          code != 0 and "GPR_TOKEN is not set" in out, out[-200:])

    def drive(script_text: str, argv: list[str], bodies: dict[str, bytes], fail: str = ""):
        """Run `main()` on a copy of the script, with the vendor, the token check and the bucket stubbed.

        @param script_text the copy's source.
        @param argv the arguments after the script name.
        @param bodies the bytes the stub vendor serves per registry path; any other path serves its own name.
        @param fail a fragment of the registry path whose fetch fails, as the real fetch does, by exiting.
        @return the exit code, the copy's text afterwards, every path fetched and every path published.
        """
        fetched, published = [], []
        with tempfile.TemporaryDirectory(prefix="mirror-drive-") as tmp:
            copy = Path(tmp) / "mirror_card_reader.py"
            copy.write_text(script_text)
            spec = importlib.util.spec_from_file_location("mirror_card_reader_driven", copy)
            driven = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(driven)

            def stub_fetch(_cfg, pairs, out):
                got = []
                for rel, want in pairs:
                    if fail and fail in rel:
                        sys.exit(f"stub: {rel} failed to fetch")
                    dest = out / "maven" / rel
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    dest.write_bytes(bodies.get(rel, rel.encode()))
                    fetched.append(rel)
                    got.append((rel, dest, want))
                return got

            def stub_publish(files, _bucket, _account):
                published.extend(rel for rel, _path, _want in files)
                return 0

            driven.fetch, driven.publish = stub_fetch, stub_publish
            driven.check_token, driven.check_aws = (lambda _cfg: None), (lambda _account: "stub")
            saved_env, saved_argv = dict(os.environ), sys.argv
            os.environ.update({"GPR_TOKEN": "stub", "AWS_SDK_CDN_BUCKET": "stub",
                               "AWS_SDK_CDN_ACCOUNT": "stub", "AWS_REGION": "stub"})
            sys.argv = [str(copy), *argv]
            try:
                with redirect_stdout(io.StringIO()):
                    code = driven.main()
            except SystemExit as exit_:
                code = exit_.code if isinstance(exit_.code, int) else 1
            finally:
                os.environ.clear()
                os.environ.update(saved_env)
                sys.argv = saved_argv
            return code, copy.read_text(), fetched, published

    def sha(data: bytes) -> str:
        return hashlib.sha256(data).hexdigest()

    reader_pom = mod.rel_path("com/fiserv/ch", "ttp-payment", "9.9.9", "pom")
    bodies = {reader_pom: pom.format(cube.format("7.7")).encode()}
    reader_rels = [mod.rel_path("com/fiserv/ch", "ttp-payment", "9.9.9", ext) for ext in ("pom", "aar", "module")]
    cube_rels = [mod.rel_path("com", "magiccube", "7.7", ext) for ext in ("pom", "aar")]
    expected = [
        ("com/fiserv/ch", "ttp-payment", "9.9.9",
         {ext: sha(bodies.get(rel, rel.encode())) for ext, rel in zip(("pom", "aar", "module"), reader_rels)}),
        ("com", "magiccube", "7.7", {ext: sha(rel.encode()) for ext, rel in zip(("pom", "aar"), cube_rels)}),
    ]
    code, text, fetched, published = drive(source, ["--version", "9.9.9", "--propose"], bodies)
    check("M8 --propose pins the reader and the transitive its POM declares, at the digests of the bytes fetched",
          code == 0 and mod.pinned(text) == {**mod.RELEASES, "9.9.9": expected}, f"exit {code}")
    check("M8 and fetches the reader, then the transitive at the version its POM declares",
          fetched == reader_rels + cube_rels, f"{fetched}")
    check("M8 and publishes nothing", published == [], f"{published}")
    code, text, fetched, published = drive(source, ["--version", "9.9.9", "--propose"], bodies, fail="magiccube")
    check("M8 a transitive that fails to fetch leaves the script as it was",
          code != 0 and text == source, f"exit {code}")

    two = mod.insert(source, "9.9.9", coords)
    every = [mod.rel_path(group, artifact, ver, ext) for version in sorted(mod.pinned(two))
             for group, artifact, ver, digests in mod.pinned(two)[version] for ext in digests]
    code, _text, fetched, published = drive(two, ["--all"], {})
    check("M8 --all fetches every key of every pinned version", code == 0 and fetched == every, f"{fetched}")
    check("M8 and publishes every one of them", published == every, f"{published}")
    code, _text, fetched, published = drive(two, ["--all"], {}, fail="9.9.9")
    check("M8 a later version that fails to fetch publishes nothing, the earlier one included",
          code != 0 and published == [] and fetched, f"exit {code}, published {published}")

    with tempfile.TemporaryDirectory(prefix="mirror-contained-") as tmp:
        base = Path(tmp)
        inside = mod.contained(base, "com/fiserv/ch/ttp-payment/1.1.5.1/ttp-payment-1.1.5.1.pom")
        check("M9 a registry path lands under the tree it is written into",
              inside.is_relative_to(base.resolve()), str(inside))
        for bad in ("../escaped.pom", "com/../../escaped.pom", "/etc/escaped.pom"):
            check(f"M9 and {bad!r} is refused", refused(mod.contained, base, bad))

    test_propose_pr_step()


# The stub `gh` for M10. Creating the branch answers by case; every call is logged, one line each.
STUB_GH = r"""#!/bin/bash
echo "$*" >> "$GH_LOG"
case "$*" in
  "api repos/"*"/git/refs -f ref="*)
    case "$GH_CASE" in
      stranded|open) echo 'gh: Reference already exists (HTTP 422)' >&2; exit 1 ;;
      denied) echo 'gh: Resource not accessible by integration (HTTP 403)' >&2; exit 1 ;;
    esac ;;
  "pr list "*) [[ "$GH_CASE" == open ]] && echo "https://github.com/o/r/pull/9" ;;
  "api graphql "*) cat >/dev/null; echo "0123abc" ;;
esac
exit 0
"""


def test_propose_pr_step():
    """The propose workflow's pull request step, run under bash against a stub `gh`.

    A run can create the branch and then fail, and the rerun meets that branch. These are the four answers
    the step can get from creating it.
    """
    pr_job = ((workflow_doc(PROPOSE_WORKFLOW).get("jobs") or {}).get("pr") or {})
    script = next((step.get("run", "") for step in pr_job.get("steps") or []
                   if "createCommitOnBranch" in str(step.get("run", ""))), "")
    check("M10 the propose pr job has the step that commits the block", bool(script))
    if not script:
        return
    with tempfile.TemporaryDirectory(prefix="propose-pr-") as tmp:
        work = Path(tmp)
        bin_dir = work / "bin"
        bin_dir.mkdir()
        (bin_dir / "gh").write_text(STUB_GH)
        # GNU's flag; the stub keeps BSD base64 from refusing it on a workstation.
        (bin_dir / "base64").write_text("#!/bin/bash\necho cGlu\n")
        for tool in ("gh", "base64"):
            (bin_dir / tool).chmod(0o755)
        (work / "pin").mkdir()
        (work / "pin" / "mirror_card_reader.py").write_text("pin\n")
        (work / "step.sh").write_text(script)

        def run_step(case: str):
            log = work / f"{case}.log"
            log.write_text("")
            env = {**os.environ, "PATH": f"{bin_dir}{os.pathsep}{os.environ.get('PATH', '')}",
                   "GH_CASE": case, "GH_LOG": str(log), "GH_TOKEN": "stub", "VERSION": "1.1.5.1",
                   "BASE": "release/0.3.0", "BASE_SHA": "f" * 40, "GITHUB_REPOSITORY": "o/r",
                   "GITHUB_SERVER_URL": "https://github.com", "GITHUB_RUN_ID": "1"}
            r = subprocess.run(["bash", "-e", str(work / "step.sh")], cwd=work, env=env,
                               capture_output=True, text=True)
            return r.returncode, log.read_text().splitlines(), r.stdout + r.stderr

        def called(lines, prefix):
            return [i for i, line in enumerate(lines) if line.startswith(prefix)]

        code, calls, out = run_step("fresh")
        check("M10 a new branch is committed to and proposed without being reset",
              code == 0 and not called(calls, "api -X PATCH") and called(calls, "pr create"), out[-300:])
        code, calls, out = run_step("stranded")
        patched, committed = called(calls, "api -X PATCH"), called(calls, "api graphql")
        check("M10 a branch a failed run left is reset to the base, then committed to and proposed",
              code == 0 and patched and committed and patched[0] < committed[0] and called(calls, "pr create")
              and any(f"sha={'f' * 40}" in calls[i] and "force=true" in calls[i] for i in patched), out[-300:])
        code, calls, out = run_step("open")
        check("M10 a branch with an open pull request is refused and left as it is",
              code != 0 and not called(calls, "api -X PATCH") and not called(calls, "api graphql")
              and "already proposed" in out, out[-300:])
        code, calls, out = run_step("denied")
        check("M10 any other refusal to create the branch stops the run",
              code != 0 and not called(calls, "pr list") and not called(calls, "api graphql"), out[-300:])


def load_publisher():
    """The uploader, imported from the working tree."""
    source = publisher_source()
    spec = importlib.util.spec_from_file_location("publish_staging", source)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class FakeRun:
    """What subprocess.run returns, as publish() reads it."""

    def __init__(self, returncode=0, stderr=""):
        self.returncode = returncode
        self.stderr = stderr


def test_publisher():
    """publish()'s branches, which W16 cannot reach: it reads the workflow, never the uploader.

    Every case here ends in a coordinate that is written, refused or reported present, and each is an
    outcome the origin can produce. A 412 says the key is occupied and nothing about what occupies it,
    so the digest decides, and a read that fails is not an answer.
    """
    pub = load_publisher()

    root = Path(tempfile.mkdtemp(prefix="publisher-", dir=SCRATCH))
    version = "0.1.0-QA.20260201143000"
    artifact = root / "com/payabli/sdk-android-core" / version / f"sdk-android-core-{version}.pom"
    artifact.parent.mkdir(parents=True)
    artifact.write_text("<project/>")
    files = pub.collect(root, version)
    check("U1 the tree collects one publishable file", len(files) == 1, f"{files}")

    def refusal(staging, want):
        """What collect() exits with, or None when it returned instead of refusing."""
        out = io.StringIO()
        try:
            with redirect_stdout(out):
                pub.collect(staging, want)
        except SystemExit as stop:
            return str(stop)
        return None

    # Gradle writes into this tree and never cleans it, so a failed build, or one at another version,
    # leaves artifacts that would be published as though this run had produced them.
    stale = root / "com/payabli/sdk-android-core/0.0.9/sdk-android-core-0.0.9.pom"
    stale.parent.mkdir(parents=True)
    stale.write_text("<project/>")
    said = refusal(root, version)
    check("U9 a file at another version refuses the whole tree", said is not None and version in said,
          f"{said}")
    check("U9 and the refusal names the stray file", said is not None and "0.0.9" in said, f"{said}")
    stale.unlink()

    # Gradle writes a maven-metadata.xml per artifact and the uploader leaves it behind, so a tree
    # holding nothing else has produced no artifact rather than a publishable one.
    bare = Path(tempfile.mkdtemp(prefix="publisher-bare-", dir=SCRATCH))
    metadata = bare / "com/payabli/sdk-android-core/maven-metadata.xml"
    metadata.parent.mkdir(parents=True)
    metadata.write_text("<metadata/>")
    said = refusal(bare, version)
    check("U10 a tree holding only maven-metadata is empty, not publishable",
          said is not None and "is empty" in said, f"{said}")

    said = refusal(bare / "absent", version)
    check("U11 a staging tree that was never written refuses",
          said is not None and "does not exist" in said, f"{said}")

    def run_publish(put_results, remote_digest="__same__"):
        """publish() against scripted put/read_back answers, returning (exit, printed)."""
        calls = []
        local = hashlib.sha256(artifact.read_bytes()).hexdigest()

        def fake_put(bucket, account, key, path, cache_control):
            calls.append(key)
            return put_results[min(len(calls) - 1, len(put_results) - 1)]

        def fake_read_back(bucket, account, key):
            return local if remote_digest == "__same__" else remote_digest

        pub.put, pub.read_back = fake_put, fake_read_back
        out = io.StringIO()
        try:
            with redirect_stdout(out):
                code = pub.publish(files, "bucket", "123456789012", "maven-qa")
        except Exception as error:
            # A raising uploader publishes nothing and reports nothing, so it is a failure rather than
            # something for the caller's assertions to miss while the traceback escapes the harness.
            return 1, f"{out.getvalue()}\nraised {type(error).__name__}: {error}", calls
        return code, out.getvalue(), calls

    code, out, calls = run_publish([FakeRun()])
    check("U2 an ordinary upload succeeds", code == 0 and "uploaded" in out, f"{code} {out[-120:]}")
    check("U2 and it puts once", len(calls) == 1, f"{calls}")

    # The steady state of a re-run on the immutable prefix, and the one case that must not fail.
    code, out, _ = run_publish([FakeRun(1, "An error occurred (PreconditionFailed)")])
    check("U3 a key already holding these bytes is present, not a failure",
          code == 0 and "present" in out, f"{code} {out[-160:]}")

    # A coordinate populated by a bad run. Reporting it present would leave it wrong for ever, because
    # --if-none-match means no later run can replace it.
    code, out, _ = run_publish([FakeRun(1, "An error occurred (PreconditionFailed)")], remote_digest="beef")
    check("U4 a key holding different bytes fails",
          code == 1 and "present with different bytes" in out, f"{code} {out[-160:]}")

    # The publishing role is granted GetObject for exactly this read. Without it the digest cannot be
    # compared, and an unverified key is not a published one.
    code, out, _ = run_publish([FakeRun(1, "An error occurred (PreconditionFailed)")], remote_digest=None)
    check("U5 a key that cannot be read back fails rather than passing",
          code == 1 and "could not be read back" in out, f"{code} {out[-160:]}")

    # S3 documents this as retryable, and it is reachable because a by-hand run is not serialised against
    # the workflow's concurrency group.
    code, out, calls = run_publish([FakeRun(1, "(ConditionalRequestConflict)"), FakeRun()])
    check("U6 a concurrent write is retried once and then succeeds",
          code == 0 and len(calls) == 2 and "uploaded" in out, f"{code} {calls} {out[-160:]}")

    code, out, _ = run_publish([FakeRun(1, "An error occurred (AccessDenied)")])
    check("U7 an ordinary refusal fails the run", code == 1 and "FAILED" in out, f"{code} {out[-160:]}")

    # A read-only identity in the right account passes the account check and then fails every upload, so
    # a run that uploaded nothing must never exit 0.
    check("U8 and a failed run never reports success", code != 0, f"{code}")

HALVES = ("both", "collector", "poster", "workflows", "live", "publisher", "mirror")


def main():
    # A typo selects no half at all, and a run of nothing prints "0 passed, 0 failed" and exits 0. That is
    # the vacuous green this whole harness exists to make impossible, so it is rejected rather than run.
    if ONLY not in HALVES:
        print(f"NIGHTLY_ONLY={ONLY!r} is not one of {', '.join(HALVES)}")
        return 2

    server = ThreadingHTTPServer(("127.0.0.1", 0), FakeSlack)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}/api"
    try:
        if ONLY in ("both", "collector"):
            test_collector()
        if ONLY in ("both", "poster"):
            test_poster(load_poster(base))
        if ONLY in ("both", "workflows"):
            test_workflows()
        if ONLY in ("both", "publisher"):
            test_publisher()
        if ONLY in ("both", "mirror"):
            test_mirror_script()
        if ONLY in ("both", "live"):
            live = load_live_poster(base)
            test_live_summary(live)
            test_live_reporting(live, load_poster(base))
    finally:
        server.shutdown()

    print(f"\n{len(PASS)} passed, {len(FAIL)} failed")
    for name in FAIL:
        print(f"  FAILED: {name}")
    # The same guard one level down, for any other route to running nothing: a half that raises before its
    # first check, an accidental early return. Zero checks is never a pass.
    if not PASS and not FAIL:
        print("  FAILED: no checks ran at all")
        return 1
    return 1 if FAIL else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    finally:
        shutil.rmtree(SCRATCH, ignore_errors=True)
