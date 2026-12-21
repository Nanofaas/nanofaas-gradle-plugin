"""Look up successful code verification for this exact release commit."""
import json
import os
import subprocess


def api(endpoint):
    return json.loads(subprocess.check_output(["gh", "api", endpoint], timeout=15))


def verified_main(repo, sha):
    actions = f"repos/{repo}/actions"
    try:
        runs = api(f"{actions}/workflows/ci.yml/runs?branch=main&event=push&head_sha={sha}&per_page=1")
        run = runs["workflow_runs"][0]
        expected = dict(head_sha=sha, head_branch="main", event="push", path=".github/workflows/ci.yml",
                        status="completed", conclusion="success")
        if not expected.items() <= run.items():
            return False
        # A docs-only run is also green. Require the explicit code check in this same attempt.
        jobs = api(f"{actions}/runs/{int(run['id'])}/attempts/{int(run['run_attempt'])}/jobs")
        return any(job["name"] == "verify" and job["conclusion"] == "success"
                   and any(step["name"] == "Record verified main code" and step["conclusion"] == "success"
                           for step in job["steps"]) for job in jobs["jobs"])
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError, IndexError, AttributeError):
        return False


if __name__ == "__main__":
    verified = verified_main(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"])
    print("Reusing verified main commit" if verified else "No matching main evidence. Running full checks")
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print("verified=" + str(verified).lower(), file=output)
