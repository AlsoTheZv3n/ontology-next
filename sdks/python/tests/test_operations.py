"""Every GraphQL operation has to fit the schema of the server in this repository."""
from pathlib import Path

import pytest
from graphql import build_schema, parse, validate

from nexo_ontology import operations

SCHEMA = Path(__file__).parents[3] / "backend/src/main/resources/graphql"


@pytest.fixture(scope="module")
def schema():
    return build_schema("\n".join(f.read_text(encoding="utf-8") for f in sorted(SCHEMA.glob("*.graphqls"))))


@pytest.mark.parametrize("name", operations.ALL)
def test_operation_fits_the_schema(schema, name):
    assert validate(schema, parse(operations.ALL[name])) == []
