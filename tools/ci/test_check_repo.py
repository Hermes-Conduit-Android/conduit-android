#!/usr/bin/env python3
"""Unit tests for tools/ci/check_repo.py guardrails."""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_repo  # noqa: E402


class CheckRepoTest(unittest.TestCase):
    def test_count_placeholders_ignores_escaped_percent(self):
        self.assertEqual(check_repo.count_placeholders("100%% done"), 0)
        self.assertEqual(check_repo.count_placeholders("Step %s of %s"), 2)
        self.assertEqual(check_repo.count_placeholders("%1$s of %2$s (100%%)"), 2)

    def test_parse_l10n_xml_detects_duplicates_and_bad_xml(self):
        with tempfile.TemporaryDirectory() as tmp:
            dup_path = os.path.join(tmp, "dup.xml")
            with open(dup_path, "w", encoding="utf-8") as fh:
                fh.write('<resources><string name="a">One</string><string name="a">Two</string></resources>')
            errors = []
            entries = check_repo.parse_l10n_xml(dup_path, errors)
            self.assertEqual(entries, {"a": "One"})
            self.assertTrue(any("duplicate" in e for e in errors))

            bad_path = os.path.join(tmp, "bad.xml")
            with open(bad_path, "w", encoding="utf-8") as fh:
                fh.write("<resources><string>")
            bad_errors = []
            check_repo.parse_l10n_xml(bad_path, bad_errors)
            self.assertTrue(any("invalid XML" in e for e in bad_errors))

    def test_live_repo_passes_all_guardrails(self):
        errors = []
        check_repo.check_l10n_resources(errors)
        check_repo.check_manifest_invariants(errors)
        check_repo.check_workflows(errors)
        check_repo.check_ci_aggregator(errors)
        check_repo.check_tracked_secrets(errors)
        self.assertEqual(errors, [])

    def test_workflow_shape_rules(self):
        errors = check_repo._workflow_failures(
            "w.yml",
            {
                "on": {"pull_request": None},
                "jobs": {
                    "build": {"runs-on": "ubuntu-latest", "steps": [{"run": "make"}]},
                },
            },
        )
        self.assertEqual(errors, [])

        missing_runner = check_repo._workflow_failures(
            "w.yml", {"on": None, "jobs": {"build": {"steps": [{"run": "make"}]}}}
        )
        self.assertTrue(any("runs-on" in e for e in missing_runner))

        step_without_run = check_repo._workflow_failures(
            "w.yml", {"on": None, "jobs": {"build": {"runs-on": "ubuntu-latest", "steps": [{}]}}}
        )
        self.assertTrue(any("needs `run` or `uses`" in e for e in step_without_run))

        no_jobs = check_repo._workflow_failures("w.yml", {"on": None})
        self.assertTrue(any("jobs" in e for e in no_jobs))

        not_a_mapping = check_repo._workflow_failures("w.yml", ["nope"])
        self.assertTrue(any("mapping" in e for e in not_a_mapping))

    def test_workflow_structural_fallback_catches_tabs_and_duplicates(self):
        errors = check_repo._structural_failures(
            "w.yml", "on: push\njobs:\n\tbuild:\n    runs-on: ubuntu-latest\n"
        )
        self.assertTrue(any("tab character" in e for e in errors))

        duplicated = check_repo._structural_failures(
            "w.yml", "on: push\njobs:\n  a:\n    runs-on: x\non: pull_request\n"
        )
        self.assertTrue(any("duplicate top level key" in e for e in duplicated))

        missing_keys = check_repo._structural_failures("w.yml", "name: ci\n")
        self.assertTrue(any("`on:`" in e for e in missing_keys))
        self.assertTrue(any("`jobs:`" in e for e in missing_keys))
        self.assertTrue(any("runs-on" in e for e in missing_keys))

    def test_ci_aggregator_shape_is_enforced(self):
        errors = []
        check_repo.check_ci_aggregator(errors)
        self.assertEqual(errors, [])

        with tempfile.TemporaryDirectory() as tmp:
            good = os.path.join(tmp, "ci.yml")
            with open(good, "w", encoding="utf-8") as fh:
                fh.write("jobs:\n  ci:\n    name: CI\n    if: always()\n    runs-on: ubuntu-latest\n")
            ok = []
            check_repo.check_ci_aggregator(ok, directory=tmp)
            self.assertEqual(ok, [])

            # Renaming the job, or losing always(), must fail: a required `CI`
            # check would stop matching and every PR would wait forever.
            with open(good, "w", encoding="utf-8") as fh:
                fh.write("jobs:\n  ci:\n    name: Build\n    if: always()\n    runs-on: ubuntu-latest\n")
            renamed = []
            check_repo.check_ci_aggregator(renamed, directory=tmp)
            self.assertTrue(any("name: CI" in e for e in renamed))

            with open(good, "w", encoding="utf-8") as fh:
                fh.write("jobs:\n  ci:\n    name: CI\n    runs-on: ubuntu-latest\n")
            no_always = []
            check_repo.check_ci_aggregator(no_always, directory=tmp)
            self.assertTrue(any("always()" in e for e in no_always))

            missing = []
            check_repo.check_ci_aggregator(missing, directory=os.path.join(tmp, "nope"))
            self.assertTrue(any("missing" in e for e in missing))

    def test_check_workflows_reads_a_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            with open(os.path.join(tmp, "good.yml"), "w", encoding="utf-8") as fh:
                fh.write("on: push\njobs:\n  build:\n    runs-on: ubuntu-latest\n    steps:\n      - run: make\n")
            errors = []
            check_repo.check_workflows(errors, directory=tmp)
            self.assertEqual(errors, [])

            with open(os.path.join(tmp, "bad.yml"), "w", encoding="utf-8") as fh:
                fh.write("on: push\njobs:\n\tbuild:\n")
            bad = []
            check_repo.check_workflows(bad, directory=tmp)
            self.assertTrue(bad)


if __name__ == "__main__":
    unittest.main()