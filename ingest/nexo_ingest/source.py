"""What every source has in common. docs in README.md, "Adding a source"."""
from __future__ import annotations

import abc
from dataclasses import dataclass, field
from datetime import date
from typing import Any, Callable, ClassVar, Optional

from .http import Fetcher


@dataclass
class Batch:
    """What a source delivers, in the form of docs/batch.md and docs/observations.md."""
    objects: list[dict[str, Any]] = field(default_factory=list)
    observations: list[dict[str, Any]] = field(default_factory=list)


@dataclass(frozen=True)
class Scope:
    """What to load. ``companies`` are ticker symbols or CIK numbers."""
    companies: tuple[str, ...]
    series: tuple[str, ...]
    years: int
    today: date


class Source(abc.ABC):
    name: ClassVar[str]
    display_name: ClassVar[str]
    attribution: ClassVar[str]
    terms_url: ClassVar[str]
    #: Day on which the terms were read and entered in docs/data-sources.md. Without it, the source runs only for someone who
    #: accepts its terms (``--accept-terms``).
    terms_checked: ClassVar[Optional[date]] = None
    expected_interval_hours: ClassVar[int]
    #: Where several sources have a value, the lowest number counts
    priority: ClassVar[int]
    per_second: ClassVar[float]
    #: Environment variables without which it cannot run
    required: ClassVar[tuple[str, ...]] = ()

    def __init__(self, environment: dict[str, str]) -> None:
        self.environment = environment

    def headers(self) -> dict[str, str]:
        return {}

    @abc.abstractmethod
    async def load(self, fetcher: Fetcher, scope: Scope, problem: Callable[[str], None]):
        """Yields :class:`Batch` objects. A record that cannot be read goes to ``problem``; an exception ends the source."""
        yield Batch()   # pragma: no cover
