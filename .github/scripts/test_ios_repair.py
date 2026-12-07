"""Check the request and evidence contract without starting a simulator."""

from copy import deepcopy
import hashlib
import json
import unittest

from ios_repair import parse_request, read_result, require_small_edit


FIRST = "NutriUITests/NutriUITests/testToday"
SECOND = "NutriUITests/NutriUITests/testRecipe"
URL = "test://com.apple.xcode/Nutri/"
DEVICE = "22EE1BCD-EFC6-4214-9DEA-60173889856F"
REQUEST = {
    "base_sha": "0" * 40,
    "variant": "baseline",
    "test_ids": json.dumps([FIRST, SECOND]),
    "correlation": "a" * 64,
    "original_run_id": "47630509377",
    "original_run_attempt": "1",
}


class RepairCheckTests(unittest.TestCase):
    def test_candidate_attests_exact_input_and_requires_a_presentation_file(self):
        patch = {
            "path": "macos/Sources/NutriApp/TodayView.swift",
            "before": "Anterior",
            "after": 'Nuevo "$(example)"',
        }
        raw = json.dumps(patch, ensure_ascii=False, indent=2)
        evidence, ids, change = parse_request(dict(REQUEST, variant="candidate", change=raw))
        self.assertEqual(ids, [FIRST, SECOND])
        self.assertEqual(change, patch)
        self.assertEqual(evidence["change_sha256"], hashlib.sha256(raw.encode()).hexdigest())
        with self.assertRaises(ValueError):
            parse_request(dict(REQUEST, change=raw))
        patch["path"] = "ios/NutriUITests/NutriUITests.swift"
        with self.assertRaises(ValueError):
            parse_request(dict(REQUEST, variant="candidate", change=json.dumps(patch)))

    def test_reindentation_keeps_the_edit_budget_for_source_changes(self):
        path = "macos/Sources/NutriApp/TodayView.swift"
        lines = [f"    Text({index})" for index in range(20)]
        before = "\n".join(lines)
        after = "ScrollViewReader { proxy in\n" + "\n".join("    " + line for line in lines) + "\n}"
        patch = dict(path=path, before=before, after=after)
        parse_request(dict(REQUEST, variant="candidate", change=json.dumps(patch)))

        # If source context could be a literal, its indentation counts as content.
        with self.assertRaisesRegex(ValueError, "18 edited lines"):
            require_small_edit(before, after, prefix='let literal = """\n')
        with self.assertRaisesRegex(ValueError, "18 edited lines"):
            require_small_edit(before, before.replace("Text", "Label"))
        with self.assertRaisesRegex(ValueError, "more than whitespace"):
            require_small_edit(before, "\n".join("  " + line + " " for line in lines) + "\n")

    def test_rejects_bad_selection(self):
        for ids in ([], [FIRST, FIRST], [FIRST, SECOND, FIRST], [FIRST + ";whoami"]):
            with self.subTest(ids=ids), self.assertRaises(ValueError):
                parse_request(dict(REQUEST, test_ids=json.dumps(ids)))

    def test_accepts_exact_results_and_rejects_partial_or_infrastructure_failure(self):
        first = {"nodeType": "Test Case", "nodeIdentifierURL": URL + FIRST + "()", "result": "Failed"}
        second = {"nodeType": "Test Case", "nodeIdentifierURL": URL + SECOND, "result": "Passed"}
        tree = {"testNodes": [{"nodeType": "Test Suite", "children": [first, second]}]}
        summary = {
            "devicesAndConfigurations": [{
                "device": {"deviceId": DEVICE, "osVersion": "18.5", "platform": "iOS Simulator"},
            }],
            "totalTestCount": 2, "failedTests": 1, "passedTests": 1,
            "skippedTests": 0, "expectedFailures": 0, "result": "Failed",
            "testFailures": [{
                "testIdentifierURL": URL + FIRST + "()",
                "failureText": "XCTAssertTrue failed",
            }],
        }
        self.assertEqual(read_result([FIRST, SECOND], tree, summary, DEVICE, 65),
                         [{"id": FIRST, "status": "failed"}, {"id": SECOND, "status": "passed"}])

        with self.assertRaises(ValueError):
            read_result([FIRST, SECOND], {"testNodes": [first]}, summary, DEVICE, 65)
        with self.assertRaises(ValueError):
            read_result([FIRST, SECOND], tree, summary, "different", 65)
        with self.assertRaises(ValueError):
            read_result([FIRST, SECOND], tree, summary, DEVICE, 70)
        crash = deepcopy(summary)
        crash["testFailures"][0]["failureText"] = "Lost connection to test runner"
        with self.assertRaises(ValueError):
            read_result([FIRST, SECOND], tree, crash, DEVICE, 65)

        first["result"] = "Passed"
        summary.update(result="Passed", passedTests=2, failedTests=0, testFailures=[])
        self.assertEqual(read_result([FIRST, SECOND], tree, summary, DEVICE, 0),
                         [{"id": FIRST, "status": "passed"}, {"id": SECOND, "status": "passed"}])


if __name__ == "__main__":
    unittest.main()
