"""All GraphQL operations of this client. tests/test_operations.py checks them against the schema of the server."""

_OBJECT = "id objectType properties version createdAt updatedAt masked"

SEARCH_OBJECTS = f"""
query SearchObjects($objectType: String!, $filter: [FilterInput!], $sort: SortInput, $pagination: PaginationInput) {{
  searchObjects(objectType: $objectType, filter: $filter, sort: $sort, pagination: $pagination) {{
    items {{ {_OBJECT} }} hasNextPage cursor
  }}
}}"""

COUNT_OBJECTS = """
query CountObjects($objectType: String!, $filter: [FilterInput!]) {
  searchObjects(objectType: $objectType, filter: $filter, pagination: {limit: 1}) { totalCount }
}"""

AGGREGATE_OBJECTS = """
query AggregateObjects($objectType: String!, $operation: AggregateOperation!, $property: String, $groupBy: String, $filter: [FilterInput!]) {
  aggregateObjects(objectType: $objectType, operation: $operation, property: $property, groupBy: $groupBy, filter: $filter) { group value count }
}"""

LINKED_OBJECTS = f"""
query LinkedObjects($id: ID!, $linkType: String!, $direction: LinkDirection, $limit: Int) {{
  getObject(id: $id) {{ links(linkType: $linkType, direction: $direction, limit: $limit) {{ id linkType properties object {{ {_OBJECT} }} }} }}
}}"""

SEMANTIC_SEARCH = f"""
query SemanticSearch($query: String!, $objectType: String!, $limit: Int) {{
  semanticSearch(query: $query, objectType: $objectType, limit: $limit) {{ similarity object {{ {_OBJECT} }} }}
}}"""

AGENT_CHAT = """
mutation AgentChat($sessionId: ID, $message: String!) {
  agentChat(sessionId: $sessionId, message: $message) {
    sessionId message inputTokens outputTokens cost
    toolCalls { tool input error }
    pendingApprovals { id status }
  }
}"""

ALL = {name: value for name, value in dict(globals()).items() if name.isupper() and not name.startswith("_")}
