import subprocess
import unittest
from unittest.mock import patch

import tag_evidence


class TagEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.repo = "Nanofaas/nanofaas-gradle-plugin"
        self.sha = "a" * 40
        self.run = dict(id=14, run_attempt=2, head_sha=self.sha, head_branch="main", event="push",
                        path=".github/workflows/ci.yml", status="completed", conclusion="success")
        self.step = dict(name="Record verified main code", conclusion="success")
        self.job = dict(name="verify", conclusion="success", steps=[self.step])
        self.api = self.enterContext(patch.object(tag_evidence, "api"))

    def verified(self):
        self.api.side_effect = [{"workflow_runs": [self.run]}, {"jobs": [self.job]}]
        return tag_evidence.verified_main(self.repo, self.sha)

    def test_exact_push_and_attempt(self):
        self.assertTrue(self.verified())
        self.assertIn(f"repos/{self.repo}/actions/workflows/ci.yml/runs?", self.api.call_args_list[0].args[0])
        self.assertIn("head_sha=" + self.sha, self.api.call_args_list[0].args[0])
        self.assertEqual(self.api.call_args.args[0], f"repos/{self.repo}/actions/runs/14/attempts/2/jobs")

    def test_reject_other_evidence(self):
        for field, value in (("head_sha", "b" * 40), ("head_branch", "other"), ("event", "pull_request"),
                             ("path", "other.yml"), ("status", "in_progress"), ("conclusion", "failure")):
            with self.subTest(field=field), patch.dict(self.run, {field: value}):
                self.assertFalse(self.verified())
        for record, change in [(self.job, {"name": "publish"}), (self.job, {"conclusion": "skipped"}),
                               (self.job, {"steps": []}), (self.step, {"conclusion": "skipped"}),
                               (self.step, {"name": "Only checked docs"})]:
            with self.subTest(change=change), patch.dict(record, change):
                self.assertFalse(self.verified())

    def test_no_evidence_or_failed_lookup_runs_full_checks(self):
        for reply in [[], {}, {"workflow_runs": []}, {"workflow_runs": [None]}, ValueError(), OSError(),
                      subprocess.TimeoutExpired("gh", 10), subprocess.CalledProcessError(1, "gh")]:
            with self.subTest(reply=reply):
                self.api.side_effect = [reply]
                self.assertFalse(tag_evidence.verified_main(self.repo, self.sha))
