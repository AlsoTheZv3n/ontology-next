"""Runs sources one after the other and writes what they deliver. A source that fails does not stop the others."""
from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterable, Optional

from nexo_ontology import NexoApiError, NexoClient

from .http import Fetcher, SourceError
from .source import Scope, Source

log = logging.getLogger("nexo_ingest")
TEMPLATE = "finance"


@dataclass
class Report:
    source: str
    objects: dict[str, int] = field(default_factory=dict)
    observations: dict[str, int] = field(default_factory=dict)
    problems: list[str] = field(default_factory=list)
    error: Optional[str] = None
    seconds: float = 0.0
    requests: int = 0

    @property
    def changes(self) -> int:
        """How much was written."""
        return sum(self.objects.get(k, 0) for k in ("created", "updated", "deleted", "changedLinks")) + sum(self.observations.get(k, 0) for k in ("created", "restated"))

    def line(self) -> str:
        o, v = self.objects, self.observations
        text = (f"{self.source}: {'FAILED, ' + self.error if self.error else 'ok'}; objects {o.get('created', 0)} new, {o.get('updated', 0)} changed, {o.get('unchanged', 0)} unchanged; "
                f"links {o.get('changedLinks', 0)}; values {v.get('created', 0)} new, {v.get('restated', 0)} restated, {v.get('unchanged', 0)} unchanged; "
                f"{o.get('rejected', 0) + v.get('rejected', 0)} rejected; {len(self.problems)} problems; {self.requests} requests, {self.seconds:.0f} s")
        return text


async def connector(nexo: NexoClient, source: type[Source]) -> dict[str, Any]:
    """The data source of the workspace for this source. It is created on the first run and then belongs to the workspace."""
    for existing in await nexo.rest("/api/v1/connectors"):
        if existing["apiName"] == source.name:
            return existing
    return await nexo.rest("/api/v1/connectors", method="POST", json={
        "apiName": source.name, "displayName": source.display_name, "connectorType": "PUSH", "priority": source.priority,
        "terms": {"attribution": source.attribution, "url": source.terms_url, "expectedIntervalHours": source.expected_interval_hours}})


async def run(nexo: NexoClient, sources: Iterable[Source], scope: Scope, *, replay: Optional[Path] = None, record: Optional[Path] = None,
              fetcher: Callable[..., Fetcher] = Fetcher) -> list[Report]:
    await nexo.install_template(TEMPLATE)
    return [await _run(nexo, source, scope, replay, record, fetcher) for source in sources]


async def _run(nexo: NexoClient, source: Source, scope: Scope, replay: Optional[Path], record: Optional[Path], fetcher: Callable[..., Fetcher]) -> Report:
    report, started = Report(source.name), time.monotonic()
    reader: Optional[Fetcher] = None
    run_id = connector_id = None
    try:
        target = await connector(nexo, type(source))
        if not target["isActive"]:
            report.problems.append("The data source is switched off in the workspace")
            return report
        connector_id = target["id"]
        run_id = await nexo.start_run(connector_id)
        reader = fetcher(source.per_second, headers={} if replay else source.headers(), replay=replay / source.name if replay else None,
                         record=record / source.name if record else None)

        async for batch in source.load(reader, scope, report.problems.append):
            if batch.objects:
                _add(report.objects, report.problems, await nexo.push_objects(batch.objects, source=source.name, run=run_id, replace_links=True))
            if batch.observations:
                _add(report.observations, report.problems, await nexo.push_observations(batch.observations, source=source.name, run=run_id))
        if not report.objects and not report.observations:
            raise SourceError("nothing was delivered. " + "; ".join(report.problems[:3]))
    except (SourceError, NexoApiError) as e:
        report.error = str(e)
    except Exception as e:   # a source with a mistake in it must not stop the others either
        log.exception("The source %s failed", source.name)
        report.error = f"unexpected {type(e).__name__}"
    finally:
        if reader:
            report.requests = reader.requests
            await reader.aclose()
        if run_id:
            try:
                await nexo.finish_run(connector_id, run_id, error=report.error)
            except NexoApiError as e:
                report.error = report.error or f"the run could not be closed: {e}"
        report.seconds = time.monotonic() - started
    return report


def _add(total: dict[str, int], problems: list[str], result: dict[str, Any]) -> None:
    for name, value in result.items():
        if name != "rejections":
            total[name] = total.get(name, 0) + value
    for r in result["rejections"][:20]:
        problems.append(f"{r.get('externalId') or r.get('metric')} was rejected: " + "; ".join(f"{x['field']} {x['message']}" for x in r["reasons"]))
