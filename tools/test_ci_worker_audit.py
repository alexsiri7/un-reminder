"""`worker-checks` must fail on high or critical advisories in the Worker's production deps (#525).

Today's only production finding is moderate, so dropping the audit step or
raising its threshold would leave CI green and the signal silently gone until
the next real vulnerability shipped. `--omit=dev` keeps dev-only tooling, which
never ships, from failing the build. The command is pinned whole, and
`continue-on-error` refused, because a trailing `|| true` or either key would
keep every flag in place while the audit stopped failing anything.
"""

from pathlib import Path

import yaml

CI_WORKFLOW = Path(__file__).resolve().parents[1] / ".github" / "workflows" / "ci.yml"
DOCS_ONLY_GATE = "needs.changes.outputs.docs_only != 'true'"


def worker_job() -> dict:
    return yaml.safe_load(CI_WORKFLOW.read_text())["jobs"]["worker-checks"]


def test_worker_checks_audits_production_dependencies_at_high() -> None:
    job = worker_job()
    (step,) = [s for s in job["steps"] if "npm audit" in s.get("run", "")]
    assert step["run"].strip() == "npm audit --omit=dev --audit-level=high"
    assert step.get("if") == DOCS_ONLY_GATE
    assert "continue-on-error" not in step
    assert "continue-on-error" not in job

