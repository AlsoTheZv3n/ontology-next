"""What the evaluations need of the API."""
import json
import os
import sys
import urllib.error
import urllib.request
from decimal import Decimal


class Client:
    def __init__(self, url=None, key=None):
        self.url = (url or os.environ.get("NEXO_URL", "http://localhost:8081")).rstrip("/")
        self.key = key or os.environ.get("NEXO_API_KEY") or sys.exit("Set NEXO_API_KEY")

    def call(self, method, path, body=None):
        request = urllib.request.Request(self.url + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                         headers={"Authorization": "Bearer " + self.key, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=300) as response:
                text = response.read().decode()
        except urllib.error.HTTPError as e:
            raise SystemExit(f"{method} {path}: {e.code} {e.read().decode()[:500]}")
        return json.loads(text, parse_float=Decimal) if text else None

    def graphql(self, query, **variables):
        result = self.call("POST", "/graphql", {"query": query, "variables": variables})
        if result.get("errors"):
            raise RuntimeError(result["errors"][0]["message"])
        return result["data"]
