"""Command line, see README.md."""
from __future__ import annotations

import argparse
import asyncio
import logging
import os
import sys
from datetime import date, datetime, timezone
from importlib.resources import files
from pathlib import Path

import httpx
from nexo_ontology import NexoApiError, NexoClient

from .runner import run
from .source import Scope, Source
from .sources import SOURCES

log = logging.getLogger("nexo_ingest")
UNITS = {"m": 60, "h": 3600, "d": 86400}


def lines(text: str) -> tuple[str, ...]:
    return tuple(line.split("#")[0].strip() for line in text.splitlines() if line.split("#")[0].strip())


def listed(value: str | None, default: str) -> tuple[str, ...]:
    """Names separated by commas, or a file with one per line."""
    if value is None:
        return lines(files("nexo_ingest").joinpath(default).read_text(encoding="utf-8"))
    return lines(Path(value).read_text(encoding="utf-8")) if Path(value).is_file() else tuple(v.strip() for v in value.split(",") if v.strip())


def seconds(text: str) -> int:
    if len(text) < 2 or text[-1] not in UNITS or not text[:-1].isdigit() or int(text[:-1]) == 0:
        raise argparse.ArgumentTypeError("write it as 30m, 12h or 1d")
    return int(text[:-1]) * UNITS[text[-1]]


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="nexo-ingest", description="Loads finance data into a workspace. NEXO_URL and NEXO_API_KEY name the workspace.")
    p.add_argument("--sources", default=os.environ.get("INGEST_SOURCES") or None, help=f"names separated by commas; default all that have what they need. Known: {', '.join(SOURCES)}")
    p.add_argument("--companies", default=os.environ.get("INGEST_COMPANIES") or None, help="ticker symbols or CIK numbers separated by commas, or a file; default 50 large companies")
    p.add_argument("--series", default=os.environ.get("INGEST_SERIES") or None, help="series of FRED separated by commas, or a file; default ten")
    p.add_argument("--years", type=int, default=int(os.environ.get("INGEST_YEARS") or 5), help="how many years back, default 5")
    p.add_argument("--every", type=seconds, default=os.environ.get("INGEST_EVERY") or None, help="repeat after this time, such as 12h")
    p.add_argument("--accept-terms", default=os.environ.get("INGEST_ACCEPT_TERMS", ""),
                   help="names of sources whose terms you have read and accept, separated by commas; needed for: " + ", ".join(n for n, s in SOURCES.items() if not s.terms_checked))
    p.add_argument("--record", type=Path, help="keep the answers of the sources in this directory")
    p.add_argument("--replay", type=Path, help="read the answers from this directory instead of asking the sources")
    p.add_argument("--today", type=date.fromisoformat, help=argparse.SUPPRESS)
    return p


def choose(names: str | None, environment: dict[str, str], replay: bool, accepted: str = "") -> tuple[list[Source], list[str]]:
    """The sources to run, and why others are left out. A source that was named has to be able to run."""
    wanted = [n.strip() for n in names.split(",") if n.strip()] if names else list(SOURCES)
    unknown = [n for n in wanted if n not in SOURCES]
    if unknown:
        raise SystemExit(f"Unknown source {', '.join(unknown)}. Known are {', '.join(SOURCES)}.")
    chosen, skipped = [], []
    for name in wanted:
        source = SOURCES[name]
        missing = [v for v in source.required if not environment.get(v)]
        reason = None
        if missing:
            reason = f"{', '.join(missing)} is not set"
        elif not source.terms_checked and name not in [n.strip() for n in accepted.split(",")]:
            reason = f"read its terms ({source.terms_url}, docs/data-sources.md) and accept them with --accept-terms {name}"
        if reason and not replay:
            if names:
                raise SystemExit(f"{source.display_name} cannot run: {reason}.")
            skipped.append(f"{source.display_name} is left out: {reason}")
            continue
        chosen.append(source({**{v: "replay" for v in source.required}, **environment}))
    if not chosen:
        raise SystemExit("There is nothing to load. " + ". ".join(skipped))
    return chosen, skipped


async def execute(options: argparse.Namespace) -> int:
    environment = dict(os.environ)
    if not environment.get("NEXO_API_KEY"):
        raise SystemExit("Set NEXO_API_KEY to an API key with the scopes schema:read, schema:write, objects:write, connectors:read and connectors:manage.")
    sources, skipped = choose(options.sources, environment, options.replay is not None, options.accept_terms)
    for reason in skipped:
        log.info(reason)
    while True:
        scope = Scope(listed(options.companies, "companies.txt"), listed(options.series, "series.txt"), options.years, options.today or datetime.now(timezone.utc).date())
        try:
            async with NexoClient(environment.get("NEXO_URL", "http://localhost:8081"), environment["NEXO_API_KEY"]) as nexo:
                reports = await run(nexo, sources, scope, replay=options.replay, record=options.record)
        except (NexoApiError, httpx.HTTPError) as e:
            log.error("The platform cannot be reached or refuses the request: %s", e or type(e).__name__)
            failed = True
        else:
            for report in reports:
                for problem in report.problems[:50]:
                    log.warning("%s: %s", report.source, problem)
                (log.error if report.error else log.info)(report.line())
            failed = any(r.error for r in reports)
        if options.every is None:
            return 1 if failed else 0
        log.info("Next run in %d minutes", options.every // 60)
        await asyncio.sleep(options.every)


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stdout)
    logging.getLogger("httpx").setLevel(logging.WARNING)   # would write addresses with keys
    options = parser().parse_args()
    if isinstance(options.every, str):
        options.every = seconds(options.every)
    try:
        sys.exit(asyncio.run(execute(options)))
    except KeyboardInterrupt:
        sys.exit(130)


if __name__ == "__main__":
    main()
