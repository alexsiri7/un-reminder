"""The `Unit tests` step in ci.yml retries when Robolectric cannot download its SDK jar.

A retry that fired on any failure would hide real test failures and Paparazzi
diffs, so the step's script is run here against a fake Gradle to prove it only
retries on Robolectric's fetch-failure signature.
"""

import os
import subprocess
from pathlib import Path

import yaml

CI_WORKFLOW = Path(__file__).resolve().parents[1] / ".github" / "workflows" / "ci.yml"

PASS = "<testsuite/>"
FETCH_FAILURE = (
    '<testsuite><testcase name="t"><failure>java.lang.AssertionError: Failed to fetch maven'
    " artifact org.robolectric:android-all-instrumented:jar:14-robolectric-10818077-i6\n"
    "Caused by: java.io.IOException: Server returned HTTP response code: 429 for URL: x"
    "</failure></testcase></testsuite>"
)
REAL_FAILURE = (
    '<testsuite><testcase name="t"><failure>java.lang.AssertionError: expected 1 but was 2'
    "</failure></testcase></testsuite>"
)

# Each call pops the next outcome, writes its JUnit XML and exits as Gradle would.
FAKE_GRADLEW = """#!/bin/bash
echo call >> calls
outcome=$(head -n1 outcomes)
sed -i 1d outcomes
mkdir -p app/build/test-results/testDebugUnitTest
cp "xml/$outcome" app/build/test-results/testDebugUnitTest/TEST-x.xml
[ "$outcome" = pass ]
"""


def unit_tests_script() -> str:
    (step,) = [s for s in yaml.safe_load(CI_WORKFLOW.read_text())["jobs"]["build"]["steps"]
               if s.get("id") == "unit_tests"]
    return step["run"]


def run_step(tmp_path: Path, *outcomes: str) -> tuple[int, int, list[str]]:
    """Runs the step with Gradle returning `outcomes` in order.

    Returns (exit code, Gradle calls, seconds slept between attempts).
    """
    xml = tmp_path / "xml"
    xml.mkdir()
    (xml / "pass").write_text(PASS)
    (xml / "fetch").write_text(FETCH_FAILURE)
    (xml / "real").write_text(REAL_FAILURE)
    (tmp_path / "outcomes").write_text("".join(f"{o}\n" for o in outcomes))
    (tmp_path / "calls").write_text("")
    (tmp_path / "sleeps").write_text("")
    gradlew = tmp_path / "gradlew"
    gradlew.write_text(FAKE_GRADLEW)
    gradlew.chmod(0o755)
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    sleep = bin_dir / "sleep"
    sleep.write_text(f"#!/bin/bash\necho \"$1\" >> {tmp_path / 'sleeps'}\n")
    sleep.chmod(0o755)
    # GitHub runs `run:` scripts with `bash -e`.
    result = subprocess.run(
        ["bash", "-e", "-c", unit_tests_script()],
        cwd=tmp_path,
        capture_output=True,
        env={**os.environ, "PATH": f"{bin_dir}:{os.environ['PATH']}"},
    )
    return (
        result.returncode,
        len((tmp_path / "calls").read_text().splitlines()),
        (tmp_path / "sleeps").read_text().splitlines(),
    )


def test_real_failure_is_not_retried(tmp_path: Path) -> None:
    code, calls, sleeps = run_step(tmp_path, "real")
    assert code != 0
    assert calls == 1
    assert sleeps == []


def test_fetch_failure_then_pass_succeeds(tmp_path: Path) -> None:
    assert run_step(tmp_path, "fetch", "pass") == (0, 2, ["30"])


def test_persistent_fetch_failure_gives_up_after_three_attempts(tmp_path: Path) -> None:
    code, calls, sleeps = run_step(tmp_path, "fetch", "fetch", "fetch", "pass")
    assert code != 0
    assert calls == 3
    # Backing off further each time gives a rate-limited Maven Central longer to recover.
    assert sleeps == ["30", "60"]


def test_fetch_failure_then_real_failure_fails(tmp_path: Path) -> None:
    code, calls, _ = run_step(tmp_path, "fetch", "real")
    assert code != 0
    assert calls == 2
