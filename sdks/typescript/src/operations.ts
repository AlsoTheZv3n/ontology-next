/** All GraphQL operations of this client. test/operations.test.ts checks them against the schema of the server. */
const OBJECT = "id objectType properties version createdAt updatedAt masked";

export const SEARCH_OBJECTS = `query SearchObjects($objectType: String!, $filter: [FilterInput!], $sort: SortInput, $pagination: PaginationInput) {
  searchObjects(objectType: $objectType, filter: $filter, sort: $sort, pagination: $pagination) { items { ${OBJECT} } hasNextPage cursor }
}`;

export const COUNT_OBJECTS = `query CountObjects($objectType: String!, $filter: [FilterInput!]) {
  searchObjects(objectType: $objectType, filter: $filter, pagination: {limit: 1}) { totalCount }
}`;

export const AGGREGATE_OBJECTS = `query AggregateObjects($objectType: String!, $operation: AggregateOperation!, $property: String, $groupBy: String, $filter: [FilterInput!]) {
  aggregateObjects(objectType: $objectType, operation: $operation, property: $property, groupBy: $groupBy, filter: $filter) { group value count }
}`;

export const LINKED_OBJECTS = `query LinkedObjects($id: ID!, $linkType: String!, $direction: LinkDirection, $limit: Int) {
  getObject(id: $id) { links(linkType: $linkType, direction: $direction, limit: $limit) { id linkType properties object { ${OBJECT} } } }
}`;

export const SEMANTIC_SEARCH = `query SemanticSearch($query: String!, $objectType: String!, $limit: Int) {
  semanticSearch(query: $query, objectType: $objectType, limit: $limit) { similarity object { ${OBJECT} } }
}`;

export const AGENT_CHAT = `mutation AgentChat($sessionId: ID, $message: String!) {
  agentChat(sessionId: $sessionId, message: $message) {
    sessionId message inputTokens outputTokens cost toolCalls { tool input error } pendingApprovals { id status }
  }
}`;
