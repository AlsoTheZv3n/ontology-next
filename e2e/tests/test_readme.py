"""The examples of the README, as they stand there."""
import ast
import re
from pathlib import Path

from conftest import URL, eventually, new_workspace

README = (Path(__file__).resolve().parents[2] / "README.md").read_text(encoding="utf-8")


def examples(language: str) -> list[str]:
    return re.findall(rf"^```{language}\n(.*?)^```", README, re.S | re.M)


async def test_the_examples_run(monkeypatch):
    workspace = new_workspace("readme")
    monkeypatch.setenv("NEXO_URL", URL)
    monkeypatch.setenv("NEXO_API_KEY", workspace.key)
    names: dict = {}
    assert len(examples("python")) == 1
    for code in examples("python"):
        await eval(compile(code, "README.md", "exec", flags=ast.PyCF_ALLOW_TOP_LEVEL_AWAIT), names)
    await names["nexo"].aclose()
    assert names["company"]["properties"]["ticker"] == "AAPL"

    search, meaning, agent = examples("graphql")
    [apple] = workspace.owner.gql(search)["searchObjects"]["items"]
    assert [(o["end"][:4], o["value"], o["currency"]) for o in apple["observations"]] == [("2023", 383_285_000_000, "USD"), ("2024", 391_035_000_000, "USD")]
    found = eventually(lambda: workspace.owner.gql(meaning)["semanticSearch"])
    assert found[0]["object"]["id"] == apple["id"]
    assert "not give investment advice" in workspace.owner.gql(agent)["agentChat"]["message"]


def test_every_file_that_is_named_exists():
    root = Path(__file__).resolve().parents[2]
    for file in (root / "README.md", root / "sdks" / "README.md", root / "ingest" / "README.md", root / "frontend" / "README.md", *(root / "docs").rglob("*.md")):
        for link in re.findall(r"\]\((?!https?:|#)([^)#\s]+)", file.read_text(encoding="utf-8")):
            assert (file.parent / link).exists(), f"{file.relative_to(root)} names {link}"
