/**
 * Client for the NEXO Ontology platform. Uses fetch and has no dependencies; runs in Node 18 and later and in browsers.
 *
 *     const nexo = new NexoClient({ baseUrl: "http://localhost:8081", token: apiKey });
 *     await nexo.upsertObject("Company", "0000320193", { name: "Apple Inc." });
 *
 * Use an API key as token; a login lasts minutes only and is meant for trying things out.
 */
import * as operations from "./operations.js";

export interface NexoClientOptions {
  baseUrl: string;
  token?: string;
  fetch?: typeof fetch;
}

export type Json = string | number | boolean | null | Json[] | { [key: string]: Json | undefined };
export type Properties = Record<string, Json | undefined>;

export interface OntologyObject<P = Properties> {
  id: string;
  objectType: string;
  properties: P;
  /** Counts the changes. Pass it as `expectedVersion` to notice concurrent ones. */
  version: number;
  createdAt: string;
  updatedAt: string | null;
  /** Names of properties that the data profile of the key hides or replaces by a pseudonym. Not set by every call. */
  masked?: string[];
}

export type Operator = "EQUALS" | "NOT_EQUALS" | "GREATER_THAN" | "GREATER_OR_EQUAL" | "LESS_THAN" | "LESS_OR_EQUAL" | "CONTAINS" | "IN" | "IS_NULL";
export interface Filter<K extends string = string> { property: K; operator: Operator; value?: Json }
export type Direction = "OUTGOING" | "INCOMING" | "BOTH";
export type Frequency = "DAILY" | "WEEKLY" | "MONTHLY" | "QUARTERLY" | "YEARLY";

export interface SearchOptions<K extends string = string> {
  filter?: Filter<K>[];
  sortBy?: K;
  descending?: boolean;
  limit?: number;
  cursor?: string | null;
}

export interface Page<P = Properties> { items: OntologyObject<P>[]; hasNextPage: boolean; cursor: string | null }
export interface Link<L = Properties> { id: string; linkType: string; sourceId: string; targetId: string; properties: L }
export interface LinkedObject<P = Properties, L = Properties> { id: string; linkType: string; properties: L; object: OntologyObject<P> }

export interface Observation {
  /** null for a value at a moment */
  start: string | null;
  end: string;
  value: number;
  unit: string | null;
  currency: string | null;
  frequency: Frequency | null;
  source: string | null;
  reference: string | null;
  knownFrom: string;
  supersededAt: string | null;
  fetchedAt: string;
}

export interface ObservationRange {
  /** Limits the last day of the periods. */
  from?: string;
  to?: string;
  latest?: number;
  frequency?: Frequency;
  source?: string;
  knownAt?: string;
  history?: boolean;
}

export interface Rejection { index: number; reasons: { field: string; message: string }[] }
export interface PushResult { created: number; unchanged: number; rejected: number; rejections: Rejection[]; [count: string]: number | Rejection[] }

export interface AgentAnswer {
  sessionId: string;
  message: string;
  inputTokens: number;
  outputTokens: number;
  cost: number | null;
  toolCalls: { tool: string; input: Json; error: string | null }[];
  pendingApprovals: { id: string; status: string }[];
}

/** The platform refused a request. `code` is stable and meant for programs, such as `VALIDATION_FAILED` or `CONFLICT`. */
export class NexoApiError extends Error {
  constructor(readonly status: number, message: string, readonly code?: string, readonly details?: { field: string; message: string }[]) {
    super(message);
    this.name = "NexoApiError";
  }
}

const RETRIES = 4;
const PORTION = 5000;
type Query = Record<string, string | number | boolean | null | undefined>;

export class NexoClient {
  private readonly baseUrl: string;
  private readonly fetchImpl: typeof fetch;
  private token: string | undefined;

  constructor(options: NexoClientOptions) {
    if (!options.baseUrl) throw new Error("baseUrl is required");
    this.baseUrl = options.baseUrl.replace(/\/+$/, "");
    this.token = options.token;
    // Bound, because browsers refuse to call fetch as the method of another object
    this.fetchImpl = options.fetch ?? ((...args) => fetch(...args));
  }

  static async login(baseUrl: string, credentials: { tenant: string; email: string; password: string }, fetchImpl?: typeof fetch): Promise<NexoClient> {
    const client = new NexoClient({ baseUrl, fetch: fetchImpl });
    client.token = (await client.rest<{ accessToken: string }>("/api/auth/login", { method: "POST", body: credentials })).accessToken;
    return client;
  }

  setToken(token: string | undefined): void { this.token = token; }

  // Requests

  /** Calls any endpoint. */
  async rest<T = unknown>(path: string, options: { method?: string; body?: unknown; query?: Query } = {}): Promise<T> {
    const body = options.body === undefined ? undefined : JSON.stringify(options.body);
    return this.send<T>(options.method ?? "GET", path, body, "application/json", options.query);
  }

  private async send<T>(method: string, path: string, body: string | undefined, contentType: string, query: Query = {}): Promise<T> {
    const parameters = new URLSearchParams();
    for (const [name, value] of Object.entries(query)) if (value !== undefined && value !== null) parameters.set(name, String(value));
    const url = this.baseUrl + path + (parameters.size > 0 ? `?${parameters}` : "");
    const headers: Record<string, string> = body === undefined ? {} : { "content-type": contentType };
    if (this.token) headers.authorization = `Bearer ${this.token}`;
    for (let attempt = 0; ; attempt++) {
      const response = await this.fetchImpl(url, { method, headers, body });
      // 429 was not processed. 503 can come from a proxy after the request was, so only repeat what can be repeated.
      const again = response.status === 429 || (response.status === 503 && (["GET", "PUT", "DELETE"].includes(method) || path.endsWith("/batch")));
      if (again && attempt < RETRIES - 1) {
        const seconds = Number(response.headers.get("retry-after") ?? NaN);
        await new Promise(done => setTimeout(done, 1000 * (Number.isFinite(seconds) ? Math.min(60, seconds) : 2 ** attempt)));
        continue;
      }
      const text = await response.text();
      if (!response.ok) throw problem(response.status, text);
      return (text === "" ? undefined : JSON.parse(text)) as T;
    }
  }

  async gql<T = unknown>(query: string, variables: Record<string, unknown> = {}): Promise<T> {
    const result = await this.rest<{ data?: T; errors?: { message: string; extensions?: { code?: string; errors?: { field: string; message: string }[] } }[] }>(
      "/graphql", { method: "POST", body: { query, variables } });
    if (result.errors?.length) {
      throw new NexoApiError(200, result.errors.map(e => e.message).join("; "), result.errors[0].extensions?.code, result.errors[0].extensions?.errors);
    }
    return result.data as T;
  }

  // Schema

  listObjectTypes(): Promise<{ id: string; apiName: string; displayName: string }[]> { return this.rest("/api/v1/ontology/object-types"); }

  listMetrics(objectType?: string): Promise<{ apiName: string; displayName: string; unit?: string; monetary: boolean; frequency?: Frequency }[]> {
    return this.rest("/api/v1/metrics", { query: { objectType } });
  }

  /** Object types, link types and metrics as a document. The generator reads it, see `nexo-generate`. */
  exportSchema(): Promise<unknown> { return this.rest("/api/v1/ontology/schema"); }

  // Objects

  createObject<P = Properties>(objectType: string, properties: P): Promise<OntologyObject<P>> {
    return this.rest("/api/v1/objects", { method: "POST", body: { objectType, properties } });
  }

  /** Creates or updates an object by the id it has in another system. `properties` is the whole record. */
  upsertObject<P = Properties>(objectType: string, externalId: string, properties: P, source?: string): Promise<OntologyObject<P>> {
    return this.rest("/api/v1/objects", { method: "PUT", body: properties, query: { objectType, externalId, source } });
  }

  getObject<P = Properties>(id: string): Promise<OntologyObject<P>> { return this.rest(`/api/v1/objects/${encodeURIComponent(id)}`); }

  /** null if there is no object with this id at the source. */
  async findObject<P = Properties>(objectType: string, externalId: string, source?: string): Promise<OntologyObject<P> | null> {
    try {
      return await this.rest("/api/v1/objects", { query: { objectType, externalId, source } });
    } catch (e) {
      if (e instanceof NexoApiError && e.status === 404 && e.code === "NOT_FOUND") return null;
      throw e;
    }
  }

  /** Changes the given properties; null removes one. With `expectedVersion`, a concurrent change leads to the code `CONFLICT`. */
  updateObject<P = Properties>(id: string, changes: { [K in keyof P]?: P[K] | null }, expectedVersion?: number): Promise<OntologyObject<P>> {
    return this.rest(`/api/v1/objects/${encodeURIComponent(id)}`, { method: "PATCH", body: changes, query: { expectedVersion } });
  }

  deleteObject(id: string, expectedVersion?: number): Promise<void> {
    return this.rest(`/api/v1/objects/${encodeURIComponent(id)}`, { method: "DELETE", query: { expectedVersion } });
  }

  async searchObjects<P = Properties, K extends string = string>(objectType: string, options: SearchOptions<K> = {}): Promise<Page<P>> {
    const data = await this.gql<{ searchObjects: Page<P> }>(operations.SEARCH_OBJECTS, {
      objectType, filter: options.filter ?? [], sort: options.sortBy ? { property: options.sortBy, descending: options.descending ?? false } : null,
      pagination: { limit: options.limit ?? 50, cursor: options.cursor ?? null },
    });
    return data.searchObjects;
  }

  /** All matching objects, loaded page by page. */
  async *iterateObjects<P = Properties, K extends string = string>(objectType: string, options: Omit<SearchOptions<K>, "limit" | "cursor"> = {}): AsyncGenerator<OntologyObject<P>> {
    let cursor: string | null = null;
    do {
      const page: Page<P> = await this.searchObjects<P, K>(objectType, { ...options, limit: 200, cursor });
      yield* page.items;
      cursor = page.hasNextPage ? page.cursor : null;
    } while (cursor !== null);
  }

  async countObjects(objectType: string, filter: Filter[] = []): Promise<number> {
    return (await this.gql<{ searchObjects: { totalCount: number } }>(operations.COUNT_OBJECTS, { objectType, filter })).searchObjects.totalCount;
  }

  async aggregateObjects(objectType: string, operation: "COUNT" | "SUM" | "AVG" | "MIN" | "MAX", options: { property?: string; groupBy?: string; filter?: Filter[] } = {}):
      Promise<{ group: Json; value: number | null; count: number }[]> {
    return (await this.gql<{ aggregateObjects: { group: Json; value: number | null; count: number }[] }>(operations.AGGREGATE_OBJECTS, { objectType, operation, ...options })).aggregateObjects;
  }

  /** Objects whose text is close in meaning. */
  async semanticSearch<P = Properties>(query: string, objectType: string, limit = 10): Promise<{ similarity: number; object: OntologyObject<P> }[]> {
    return (await this.gql<{ semanticSearch: { similarity: number; object: OntologyObject<P> }[] }>(operations.SEMANTIC_SEARCH, { query, objectType, limit })).semanticSearch;
  }

  // Links

  createLink<L = Properties>(linkType: string, sourceId: string, targetId: string, properties?: L): Promise<Link<L>> {
    return this.rest("/api/v1/links", { method: "POST", body: { linkType, sourceId, targetId, properties: properties ?? {} } });
  }

  updateLink<L = Properties>(id: string, changes: { [K in keyof L]?: L[K] | null }): Promise<Link<L>> {
    return this.rest(`/api/v1/links/${encodeURIComponent(id)}`, { method: "PATCH", body: changes });
  }

  deleteLink(id: string): Promise<void> { return this.rest(`/api/v1/links/${encodeURIComponent(id)}`, { method: "DELETE" }); }

  /** The links of an object, each with the object at the other end. */
  async linkedObjects<P = Properties, L = Properties>(id: string, linkType: string, direction: Direction = "OUTGOING", limit = 50): Promise<LinkedObject<P, L>[]> {
    return (await this.gql<{ getObject: { links: LinkedObject<P, L>[] } }>(operations.LINKED_OBJECTS, { id, linkType, direction, limit })).getObject.links;
  }

  // Values over time

  /** Values of a metric in the order of time. */
  async observations(objectId: string, metric: string, range: ObservationRange = {}): Promise<Observation[]> {
    return (await this.rest<{ values: Observation[] }>(`/api/v1/objects/${encodeURIComponent(objectId)}/observations`, { query: { metric, ...range } })).values;
  }

  // Sending data

  /** Creates and updates any number of objects with their links, see docs/batch.md. Sending them again changes nothing. */
  pushObjects(items: Iterable<unknown>, options: { source?: string; run?: string; replaceLinks?: boolean } = {}): Promise<PushResult> {
    return this.push("/api/v1/objects/batch", items, options);
  }

  /** Stores any number of values over time, see docs/observations.md. */
  pushObservations(items: Iterable<unknown>, options: { source?: string; run?: string } = {}): Promise<PushResult> {
    return this.push("/api/v1/observations/batch", items, options);
  }

  private async push(path: string, items: Iterable<unknown>, query: Query): Promise<PushResult> {
    const total: PushResult = { created: 0, unchanged: 0, rejected: 0, rejections: [] };
    let lines: string[] = [], offset = 0;
    const flush = async () => {
      const result = await this.send<PushResult>("POST", path, lines.join("\n"), "application/x-ndjson", query);
      for (const [name, value] of Object.entries(result)) if (typeof value === "number") total[name] = ((total[name] as number | undefined) ?? 0) + value;
      total.rejections.push(...result.rejections.map(r => ({ ...r, index: r.index + offset })));
      offset += lines.length;
      lines = [];
    };
    for (const item of items) {
      lines.push(JSON.stringify(item));
      if (lines.length === PORTION) await flush();
    }
    if (lines.length > 0 || offset === 0) await flush();
    return total;
  }

  // Agent

  /** Asks the agent. Pass `sessionId` of the answer to go on with the conversation. */
  async agentChat(message: string, sessionId?: string): Promise<AgentAnswer> {
    return (await this.gql<{ agentChat: AgentAnswer }>(operations.AGENT_CHAT, { message, sessionId: sessionId ?? null })).agentChat;
  }
}

/** Problems follow RFC 9457. */
function problem(status: number, text: string): NexoApiError {
  try {
    const p = JSON.parse(text) as { title?: string; detail?: string; code?: string; errors?: { field: string; message: string }[] };
    return new NexoApiError(status, p.detail ?? p.title ?? `HTTP ${status}`, p.code, p.errors);
  } catch {
    return new NexoApiError(status, `HTTP ${status}`);
  }
}
