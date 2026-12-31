"""Starts the platform with Docker, runs the end-to-end tests against it and removes it again.

    pip install -r e2e/requirements.txt
    python e2e/run.py                    everything
    python e2e/run.py -k finance         arguments go to pytest
    python e2e/run.py --medical          with 1000 invented patients from a FHIR server, which takes much longer
    python e2e/run.py --keep             leaves the platform running; run again to use it, or stop it with --down

The platform runs under its own name (nexo-e2e) with its own ports, secrets and data, next to one that is running already.
"""
import os
import secrets
import subprocess
import sys
from base64 import b64encode
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SETTINGS = ROOT / "e2e" / ".env"
PORTS = {"SERVER_PORT": 18081, "FRONTEND_PORT": 13005, "POSTGRES_PORT": 15434, "REDIS_PORT": 16379, "FHIR_PORT": 18090}


def settings() -> dict[str, str]:
    if not SETTINGS.exists():
        values = {"POSTGRES_PASSWORD": secrets.token_hex(24), "APP_DB_PASSWORD": secrets.token_hex(24), "REDIS_PASSWORD": secrets.token_hex(24),
                  "JWT_SECRET": b64encode(secrets.token_bytes(48)).decode(), "NEXO_ENCRYPTION_KEY": b64encode(secrets.token_bytes(32)).decode(),
                  "PLATFORM_ADMIN_EMAIL": "operator@example.com", "PLATFORM_ADMIN_PASSWORD": secrets.token_hex(12), "REGISTRATION_ENABLED": "true", "COOKIE_SECURE": "false",
                  "PUBLIC_URL": f"http://localhost:{PORTS['FRONTEND_PORT']}", "ENV_FILE": "e2e/.env", **{k: str(v) for k, v in PORTS.items()}}
        SETTINGS.write_text("".join(f"{k}={v}\n" for k, v in values.items()))
        SETTINGS.chmod(0o600)
    return dict(line.split("=", 1) for line in SETTINGS.read_text().splitlines() if line)


def compose(*arguments: str, check: bool = True) -> int:
    command = ["docker", "compose", "--project-name", "nexo-e2e", "--project-directory", str(ROOT), "--env-file", str(SETTINGS),
               "-f", str(ROOT / "docker-compose.yml"), "-f", str(ROOT / "e2e" / "docker-compose.yml"), *arguments]
    return subprocess.run(command, check=check, cwd=ROOT).returncode


def main() -> int:
    arguments = sys.argv[1:]
    values = settings()
    if "--down" in arguments:
        compose("--profile", "medical", "down", "--volumes")
        SETTINGS.unlink()
        return 0
    keep, medical = "--keep" in arguments, "--medical" in arguments
    arguments = [a for a in arguments if a not in ("--keep", "--medical")]
    profile = ("--profile", "medical") if medical else ()
    result = 1
    try:
        compose(*profile, "build")
        compose("up", "--detach", "--wait", "--wait-timeout", "300")
        if medical:
            compose(*profile, "run", "--rm", "synthea")   # starts the FHIR server and fills it
        environment = {**os.environ, "NEXO_URL": f"http://localhost:{values['SERVER_PORT']}", "NEXO_UI_URL": values["PUBLIC_URL"],
                       "NEXO_OPERATOR_EMAIL": values["PLATFORM_ADMIN_EMAIL"], "NEXO_OPERATOR_PASSWORD": values["PLATFORM_ADMIN_PASSWORD"],
                       **({"NEXO_FHIR_URL": f"http://localhost:{values['FHIR_PORT']}/fhir"} if medical else {})}
        result = subprocess.run([sys.executable, "-m", "pytest", str(ROOT / "e2e" / "tests"), *arguments], env=environment, cwd=ROOT / "e2e").returncode
    except subprocess.CalledProcessError as e:
        print(f"The platform did not start: {e}", file=sys.stderr)
    finally:
        if result:
            compose("logs", "--no-color", "--tail", "200", "backend", check=False)
        if not keep:
            compose("--profile", "medical", "down", "--volumes", check=False)
            SETTINGS.unlink(missing_ok=True)
    return result


if __name__ == "__main__":
    sys.exit(main())
