"""The contract tests of the client libraries, against this platform."""
import os
import shutil
import subprocess
import sys

import pytest
from conftest import E2E, URL, new_workspace

SDKS = E2E.parent / "sdks"


def run(command, directory):
    result = subprocess.run(command, cwd=directory, env={**os.environ, "NEXO_URL": URL, "NEXO_API_KEY": new_workspace("sdk").key}, capture_output=True, text=True, encoding="utf-8")
    assert result.returncode == 0, (result.stdout + result.stderr)[-4000:]
    assert "skipped" not in result.stdout, "the contract tests did not run"


def test_python():
    run([sys.executable, "-m", "pytest", "-q", "-p", "no:cacheprovider", "tests/test_contract.py"], SDKS / "python")


@pytest.mark.skipif(not (SDKS / "typescript" / "node_modules").exists() or not shutil.which("npm"), reason="run npm ci in sdks/typescript first")
def test_typescript():
    run([shutil.which("npm"), "run", "test:contract"], SDKS / "typescript")
