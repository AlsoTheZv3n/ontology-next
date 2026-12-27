import { afterEach, describe, expect, it, vi } from "vitest";
import { NexoApiError, NexoClient } from "../src/index.js";

interface Call { method: string; url: URL; headers: Record<string, string>; body: string | undefined }

/** A client whose requests get the given answers in turn. */
function client(...answers: (Response | (() => Response))[]) {
  const calls: Call[] = [];
  const fetchImpl = (async (url: string, init: RequestInit) => {
    calls.push({ method: init.method!, url: new URL(url), headers: init.headers as Record<string, string>, body: init.body as string | undefined });
    const answer = answers.length > 1 ? answers.shift()! : answers[0];
    return typeof answer === "function" ? answer() : answer.clone();
  }) as unknown as typeof fetch;
  return { nexo: new NexoClient({ baseUrl: "http://server/", token: "nexo_key", fetch: fetchImpl }), calls, fetchImpl };
}

const json = (body: unknown, status = 200, headers: Record<string, string> = {}) => new Response(JSON.stringify(body), { status, headers });

afterEach(() => { vi.useRealTimers(); });

describe("NexoClient", () => {
  it("sends token, address and body", async () => {
    const { nexo, calls } = client(json({ id: "1" }));
    await nexo.upsertObject("Company", "a/b c", { name: "Zoë" }, "edgar");
    expect(calls[0].method + " " + calls[0].url).toBe("PUT http://server/api/v1/objects?objectType=Company&externalId=a%2Fb+c&source=edgar");
    expect(calls[0].headers.authorization).toBe("Bearer nexo_key");
    expect(calls[0].body).toBe('{"name":"Zoë"}');
    await nexo.getObject("1");
    expect(calls[1].headers["content-type"]).toBeUndefined();
  });

  it("logs in", async () => {
    const { fetchImpl, calls } = client(json({ accessToken: "jwt" }), json([]));
    const nexo = await NexoClient.login("http://server", { tenant: "acme", email: "a@x.ch", password: "p" }, fetchImpl);
    await nexo.listObjectTypes();
    expect(JSON.parse(calls[0].body!)).toEqual({ tenant: "acme", email: "a@x.ch", password: "p" });
    expect(calls[1].headers.authorization).toBe("Bearer jwt");
  });

  it("reports problems with code and details", async () => {
    const errors = [{ field: "name", message: "is required" }];
    await expect(client(json({ detail: "Does not fit", code: "VALIDATION_FAILED", errors }, 422)).nexo.createObject("Company", {}))
      .rejects.toMatchObject({ status: 422, code: "VALIDATION_FAILED", details: errors, message: "Does not fit" });
    await expect(client(new Response("<html>", { status: 502 })).nexo.getObject("1")).rejects.toMatchObject({ status: 502, message: "HTTP 502" });
    await expect(client(json({ errors: [{ message: "No type", extensions: { code: "NOT_FOUND" } }] })).nexo.countObjects("X")).rejects.toBeInstanceOf(NexoApiError);
    expect(await client(json({ code: "NOT_FOUND" }, 404)).nexo.findObject("Company", "1")).toBeNull();
    await expect(client(json({ code: "FORBIDDEN" }, 403)).nexo.findObject("Company", "1")).rejects.toMatchObject({ code: "FORBIDDEN" });
  });

  it("waits when asked to, and repeats only what can be repeated", async () => {
    vi.useFakeTimers();
    const { nexo, calls } = client(json({}, 429, { "retry-after": "7" }), json({}, 503), json({ id: "1" }));
    const answer = nexo.getObject("1");
    await vi.advanceTimersByTimeAsync(6900);
    expect(calls).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(2200);
    expect(await answer).toEqual({ id: "1" });
    const create = client(json({}, 503));
    await expect(create.nexo.createObject("Company", {})).rejects.toMatchObject({ status: 503 });
    expect(create.calls).toHaveLength(1);
  });

  it("pushes in portions and adds up the counts", async () => {
    const { nexo, calls } = client(() => json({ created: 1, rejected: 1, rejections: [{ index: 3, reasons: [] }] }));
    const result = await nexo.pushObjects(Array.from({ length: 5010 }, (_, i) => ({ externalId: `${i}` })), { source: "edgar" });
    expect(calls.map(c => c.body!.split("\n").length)).toEqual([5000, 10]);
    expect(calls[0].headers["content-type"]).toBe("application/x-ndjson");
    expect(result).toEqual({ created: 2, unchanged: 0, rejected: 2, rejections: [{ index: 3, reasons: [] }, { index: 5003, reasons: [] }] });
  });

  it("iterates over all pages", async () => {
    const page = (id: string, cursor: string | null) => json({ data: { searchObjects: { items: [{ id }], hasNextPage: cursor !== null, cursor } } });
    const { nexo, calls } = client(page("1", "c"), page("2", null));
    const ids: string[] = [];
    for await (const object of nexo.iterateObjects("Company")) ids.push(object.id);
    expect(ids).toEqual(["1", "2"]);
    expect(calls.map(c => JSON.parse(c.body!).variables.pagination.cursor)).toEqual([null, "c"]);
  });
});
