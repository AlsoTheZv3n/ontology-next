"""Requests to a source: not faster than it allows, repeated after a failure, and optionally recorded."""
from __future__ import annotations

import asyncio
import hashlib
import json
import re
import time
from pathlib import Path
from typing import Any, Mapping, Optional
from urllib.parse import urlencode, urlsplit

import httpx

# Never written to a recording or a message
SECRET_PARAMETERS = {"api_key", "token", "apikey"}


class SourceError(Exception):
    """The source could not be read. The text can be shown to people and contains no key."""


class NotFound(SourceError):
    pass


def recording_name(url: str) -> str:
    """A file name for an address, readable and without the values of keys."""
    parts = urlsplit(url)
    query = "&".join(p for p in parts.query.split("&") if p and p.split("=")[0] not in SECRET_PARAMETERS)
    text = re.sub(r"[^A-Za-z0-9._=-]+", "_", f"{parts.netloc}{parts.path}{'_' + query if query else ''}")
    return text if len(text) <= 150 else text[:130] + "-" + hashlib.sha256(text.encode()).hexdigest()[:12]


class Fetcher:
    """
    :param per_second: highest number of requests per second; also limits how many run at once
    :param replay: directory with recorded answers; nothing is requested then
    :param record: directory to which answers are written
    """

    def __init__(self, per_second: float, *, headers: Optional[Mapping[str, str]] = None, replay: Optional[Path] = None, record: Optional[Path] = None,
                 transport: Optional[httpx.AsyncBaseTransport] = None, attempts: int = 5) -> None:
        self._pause = 1.0 / per_second
        self._replay, self._record, self._attempts = replay, record, attempts
        self._next = 0.0
        self._turn = asyncio.Lock()
        self._client = httpx.AsyncClient(headers=dict(headers or {}), timeout=60.0, follow_redirects=False, transport=transport)
        self.requests = 0

    async def aclose(self) -> None:
        await self._client.aclose()

    async def json(self, url: str, params: Optional[Mapping[str, Any]] = None) -> Any:
        text = await self.text(url, params)
        try:
            return json.loads(text)
        except ValueError:
            raise SourceError(f"{_shown(url)} did not answer with JSON") from None

    async def text(self, url: str, params: Optional[Mapping[str, Any]] = None) -> str:
        full = url + ("?" + urlencode(params) if params else "")
        name = recording_name(full)
        if self._replay:
            file = self._replay / name
            if not file.exists():
                raise NotFound(f"There is no recording {name}")
            return file.read_text(encoding="utf-8")
        text = await self._request(full)
        if self._record:
            self._record.mkdir(parents=True, exist_ok=True)
            (self._record / name).write_text(text, encoding="utf-8")
        return text

    async def _request(self, url: str) -> str:
        problem = ""
        for attempt in range(self._attempts):
            await self._wait_for_turn()
            self.requests += 1
            wait = float(2 ** attempt)
            try:
                response = await self._client.get(url)
            except httpx.TransportError as e:
                problem = type(e).__name__
            else:
                if response.is_success:
                    return response.text
                if response.status_code == 404:
                    raise NotFound(f"{_shown(url)} does not exist")
                problem = f"HTTP {response.status_code}"
                if response.status_code not in (429, 500, 502, 503, 504):
                    raise SourceError(f"{_shown(url)}: {problem}")
                try:
                    wait = min(300.0, float(response.headers.get("retry-after", wait)))
                except ValueError:
                    pass
            if attempt < self._attempts - 1:
                await asyncio.sleep(wait)
        raise SourceError(f"{_shown(url)}: {problem}, after {self._attempts} attempts")

    async def _wait_for_turn(self) -> None:
        async with self._turn:
            now = time.monotonic()
            if self._next > now:
                await asyncio.sleep(self._next - now)
            self._next = max(now, self._next) + self._pause


def _shown(url: str) -> str:
    return url.split("?")[0]
