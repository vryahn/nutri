"""Run selected synthetic UI tests at an exact main commit and attest their results."""

import difflib
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

TEST_SOURCE = "ios/NutriUITests/NutriUITests.swift"
TEST_PREFIX = "NutriUITests/NutriUITests/"
TEST_NAME = r"test[A-Za-z0-9_]{1,80}"
PRESENTATION_PATHS = {
    f"macos/Sources/NutriApp/{name}.swift"
    for name in (
        "BodyView", "DashboardView", "DesignSystem", "FoodsView", "RecipesView",
        "SettingsView", "SharedViews", "TargetsView", "TodayView",
    )
}
RUNTIME = "com.apple.CoreSimulator.SimRuntime.iOS-18-5"
MODEL = "iPhone SE (3rd generation)"


def capture(*args):
    return subprocess.check_output(args, text=True)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def require_small_edit(before, after, prefix=""):
    require(re.sub(r"\s+", "", before) != re.sub(r"\s+", "", after),
            "Candidate must change more than whitespace")
    old_lines, new_lines = before.splitlines(), after.splitlines()
    # Indentation can be meaningful inside a multiline literal or comment.
    # An earlier delimiter is enough to keep the stricter count.
    if not any(marker in excerpt for marker in ('"""', "/*", "*/")
               for excerpt in (prefix, before, after)):
        partial_first_line = bool(prefix.rsplit("\n", 1)[-1].strip(" \t\r"))
        old_lines, new_lines = (
            [line if index == 0 and partial_first_line else line.lstrip(" \t")
             for index, line in enumerate(lines)]
            for lines in (old_lines, new_lines)
        )
    edits = sum(line.startswith(("+ ", "- ")) for line in difflib.ndiff(old_lines, new_lines))
    require(edits <= 18, "Change exceeds 18 edited lines")


def parse_request(inputs):
    base = inputs["base_sha"]
    variant = inputs["variant"]
    correlation = inputs["correlation"]
    original_run_id = inputs["original_run_id"]
    original_run_attempt = inputs["original_run_attempt"]
    raw_change = inputs.get("change", "")
    require(re.fullmatch(r"[0-9a-f]{40}", base), "Invalid base SHA")
    require(re.fullmatch(r"[0-9a-f]{64}", correlation), "Invalid correlation ID")
    require(re.fullmatch(r"[1-9][0-9]{0,19}", original_run_id), "Invalid original run ID")
    require(re.fullmatch(r"[1-9][0-9]{0,9}", original_run_attempt), "Invalid original attempt")
    require(variant in {"baseline", "candidate"}, "Invalid variant")
    require(len(inputs["test_ids"]) <= 256, "Test selection is too long")
    tests = json.loads(inputs["test_ids"])
    require(isinstance(tests, list) and 1 <= len(tests) <= 2, "Select one or two tests")
    require(all(isinstance(test, str) and re.fullmatch(TEST_PREFIX + TEST_NAME, test)
                for test in tests), "Invalid XCTest identifier")
    require(len(set(tests)) == len(tests), "Duplicate XCTest identifier")

    change = None
    if variant == "candidate":
        require(0 < len(raw_change.encode("utf-8")) <= 30_000, "Invalid change size")
        change = json.loads(raw_change)
        require(isinstance(change, dict) and set(change) == {"path", "before", "after"},
                "Invalid change shape")
        path, before, after = (change[key] for key in ("path", "before", "after"))
        require(all(isinstance(value, str) and "\0" not in value for value in (path, before, after)),
                "Invalid change text")
        require(path in PRESENTATION_PATHS, "Change is outside Swift presentation code")
        require(0 < len(before.encode("utf-8")) <= 2200 and len(after.encode("utf-8")) <= 2400,
                "Change must replace a small existing excerpt")
        require_small_edit(before, after)
    else:
        require(raw_change == "", "Baseline must use the unmodified source")

    evidence = {
        "version": 1,
        "base_sha": base,
        "variant": variant,
        "correlation": correlation,
        "original_run_id": original_run_id,
        "original_run_attempt": original_run_attempt,
        "change_sha256": hashlib.sha256(raw_change.encode("utf-8")).hexdigest(),
    }
    return evidence, tests, change


def prepare(base, tests, change):
    history = capture("git", "rev-list", "--first-parent", "HEAD").splitlines()
    require(base in history, "Base commit is outside dispatched main history")
    subprocess.run(("git", "checkout", "--quiet", "--detach", base), check=True)
    require(capture("git", "rev-parse", "HEAD").strip() == base, "Base SHA mismatch")
    source = Path(TEST_SOURCE).read_text(encoding="utf-8")
    known = set(re.findall(r"(?m)^\s*func (" + TEST_NAME + r")\(", source))
    require(all(test.removeprefix(TEST_PREFIX) in known for test in tests),
            "Selected method does not exist at the base SHA")

    if change is not None:
        path = Path(change["path"])
        require(path.is_file() and path.resolve() == Path.cwd() / path,
                "Candidate path must be a regular source file")
        original = path.read_bytes().decode("utf-8")
        before = change["before"]
        offset = original.find(before)
        require(offset >= 0 and offset == original.rfind(before), "Candidate excerpt must occur exactly once")
        require_small_edit(before, change["after"], prefix=original[:offset])
        path.write_bytes(original.replace(before, change["after"], 1).encode("utf-8"))


def test_cases(nodes):
    for node in nodes:
        if node["nodeType"] == "Test Case":
            yield node
        yield from test_cases(node.get("children", []))


def read_result(tests, tree, summary, device, exit_code):
    configured_devices = summary["devicesAndConfigurations"]
    require(len(configured_devices) == 1, "Unexpected XCTest destinations")
    recorded_device = configured_devices[0]["device"]
    require(recorded_device["deviceId"].upper() == device.upper()
            and recorded_device["osVersion"] == "18.5"
            and recorded_device["platform"] == "iOS Simulator", "Unexpected simulator in test results")
    observed = {}
    prefix = "test://com.apple.xcode/Nutri/"
    for case in test_cases(tree["testNodes"]):
        test = case["nodeIdentifierURL"].removeprefix(prefix).removesuffix("()")
        status = case["result"]
        require(test in tests and test not in observed and status in {"Passed", "Failed"},
                "XCTest ran an unexpected, repeated or incomplete test")
        observed[test] = status.lower()
    require(set(observed) == set(tests), "XCTest did not run every selected test")
    failed_tests = {test for test in tests if observed[test] == "failed"}
    require(summary["totalTestCount"] == len(tests)
            and summary["failedTests"] == len(failed_tests)
            and summary["passedTests"] == len(tests) - len(failed_tests)
            and summary["skippedTests"] == 0 and summary["expectedFailures"] == 0,
            "XCTest summary does not match the selected results")
    require(summary["result"] == ("Failed" if failed_tests else "Passed")
            and exit_code == (65 if failed_tests else 0), "Unexpected XCTest result or exit code")

    # A simulator/runner crash can produce a failed XCTest node. Require a named assertion.
    assertions = set()
    for failure in summary.get("testFailures", []):
        test = failure["testIdentifierURL"].removeprefix(prefix).removesuffix("()")
        require(test in failed_tests
                and re.search(r"\bXCT(?:Assert\w*|Unwrap|Fail)\b", failure["failureText"]),
                "XCTest failure was not a selected assertion")
        assertions.add(test)
    require(assertions == failed_tests, "Missing XCTest assertion evidence")
    return [{"id": test, "status": observed[test]} for test in tests]


def run_tests(tests, scratch):
    devices = json.loads(capture("xcrun", "simctl", "list", "devices", "available", "-j"))["devices"]
    device = next(item["udid"] for item in devices[RUNTIME] if item["name"] == MODEL)
    require(re.fullmatch(r"[0-9a-fA-F-]{36}", device), "Invalid simulator identifier")
    subprocess.run(("defaults", "write", "com.apple.iphonesimulator", "ConnectHardwareKeyboard",
                    "-bool", "false"), check=True)
    subprocess.run(("xcrun", "simctl", "boot", device), check=True)
    bundle = str(scratch / "Nutri-repair.xcresult")
    with (scratch / "xcodebuild.log").open("wb") as log:
        result = subprocess.run((
            "xcodebuild", "-quiet", "-project", "ios/Nutri.xcodeproj", "-scheme", "Nutri",
            "-configuration", "Debug", "-destination", f"id={device}", "-parallel-testing-enabled", "NO",
            "-test-timeouts-enabled", "YES", "-maximum-test-execution-time-allowance", "120",
            "-resultBundlePath", bundle, "NUTRI_IOS_UI_TESTING=YES",
            *(f"-only-testing:{test}" for test in tests), "test",
        ), stdout=log, stderr=subprocess.STDOUT)
    print(f"xcodebuild exit={result.returncode}; selected={', '.join(tests)}", flush=True)
    tree, summary = (
        json.loads(capture("xcrun", "xcresulttool", "get", "test-results", kind, "--path", bundle))
        for kind in ("tests", "summary")
    )
    try:
        return read_result(tests, tree, summary, device, result.returncode)
    except (ValueError, KeyError, TypeError):
        print(json.dumps({
            "summary": {key: summary.get(key) for key in (
                "result", "totalTestCount", "passedTests", "failedTests", "skippedTests", "expectedFailures",
            )},
            "destinations": [
                {key: item.get("device", {}).get(key) for key in ("platform", "osVersion")}
                for item in summary.get("devicesAndConfigurations", [])
            ],
            "nodes": [
                {key: node.get(key) for key in ("nodeIdentifierURL", "result")}
                for node in test_cases(tree.get("testNodes", []))
            ][:3],
        }), flush=True)
        raise



def main():
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    scratch = Path(os.environ["RUNNER_TEMP"])
    evidence, tests, change = parse_request(event["inputs"])
    prepare(evidence["base_sha"], tests, change)
    evidence["tests"] = run_tests(tests, scratch)
    (scratch / "evidence.json").write_text(json.dumps(evidence) + "\n", encoding="utf-8")
    return int(evidence["variant"] == "candidate"
               and any(test["status"] != "passed" for test in evidence["tests"]))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, KeyError, TypeError, OSError, StopIteration, subprocess.SubprocessError) as error:
        sys.exit(f"iPhone repair verification could not produce evidence: {error}")
