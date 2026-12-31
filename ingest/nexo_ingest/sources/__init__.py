"""All sources, in the order in which they are loaded: the ones that create companies come first."""
from ..source import Source
from .edgar import Edgar
from .finnhub import Finnhub
from .fred import Fred

SOURCES: dict[str, type[Source]] = {s.name: s for s in (Edgar, Fred, Finnhub)}
