/**
 * Every method against a running platform: NEXO_URL and NEXO_API_KEY of a workspace that may be written to.
 *
 *     NEXO_URL=http://localhost:8081 NEXO_API_KEY=… npm run test:contract
 */
import { expect, it } from "vitest";
import { generate, NexoApiError, NexoClient, TypedClient, type OntologyTypes, type SchemaDocument } from "../src/index.js";

const token = process.env.NEXO_API_KEY;
const T = "Ts" + Date.now().toString(36);

it.skipIf(!token)("works with a real platform", { timeout: 120_000 }, async () => {
  const nexo = new NexoClient({ baseUrl: process.env.NEXO_URL ?? "http://localhost:8081", token });
  const property = (apiName: string, dataType: string, isRequired = false) => ({ apiName, displayName: apiName, dataType, isRequired });
  const type = await nexo.rest<{ id: string }>("/api/v1/ontology/object-types", { method: "POST", body: {
    apiName: T, displayName: T, properties: [property("name", "STRING", true), property("size", "DECIMAL")] } });
  await nexo.rest("/api/v1/ontology/link-types", { method: "POST", body: { apiName: `${T}_next`, displayName: "next", sourceObjectTypeId: type.id, targetObjectTypeId: type.id,
    cardinality: "MANY_TO_MANY", properties: [property("note", "STRING")] } });
  await nexo.rest("/api/v1/metrics", { method: "POST", body: { apiName: `${T}_price`, displayName: "Price", monetary: true, objectType: T, frequency: "DAILY" } });
  expect((await nexo.listObjectTypes()).map(t => t.apiName)).toContain(T);
  expect((await nexo.listMetrics(T)).map(m => m.apiName)).toContain(`${T}_price`);
  const code = generate(await nexo.exportSchema() as SchemaDocument);
  expect(code).toContain(`export interface ${T} {`);
  expect(code).toContain(`${T}_next: { source: "${T}"; target: "${T}"; properties: ${T}NextLink };`);

  const first = await nexo.createObject(T, { name: "a kettle", size: 1.5 });
  const second = await nexo.upsertObject(T, "ext-2", { name: "a chair" });
  expect((await nexo.upsertObject(T, "ext-2", { name: "a wooden chair" })).id).toBe(second.id);
  expect((await nexo.findObject(T, "ext-2"))?.properties).toEqual({ name: "a wooden chair" });
  expect(await nexo.findObject(T, "ext-9")).toBeNull();
  expect((await nexo.updateObject(first.id, { size: null }, 1)).properties).toEqual({ name: "a kettle" });
  expect((await nexo.getObject(first.id)).version).toBe(2);
  await expect(nexo.updateObject(first.id, { size: 3 }, 1)).rejects.toMatchObject({ code: "CONFLICT" });
  await expect(nexo.createObject(T, { size: 3 })).rejects.toMatchObject({ code: "VALIDATION_FAILED", details: [{ field: "name" }] });

  const link = await nexo.createLink(`${T}_next`, first.id, second.id, { note: "x" });
  expect((await nexo.updateLink(link.id, { note: "y" })).properties).toEqual({ note: "y" });
  const [neighbour] = await nexo.linkedObjects(second.id, `${T}_next`, "INCOMING");
  expect([neighbour.object.id, neighbour.properties]).toEqual([first.id, { note: "y" }]);
  await nexo.deleteLink(link.id);
  expect(await nexo.linkedObjects(first.id, `${T}_next`)).toEqual([]);

  await nexo.rest("/api/v1/connectors", { method: "POST", body: { apiName: `src-${T}`, connectorType: "PUSH" } });
  const items = Array.from({ length: 230 }, (_, i) => ({ objectType: T, externalId: `p${i}`, properties: { name: `part ${i}`, size: i } }));
  expect(await nexo.pushObjects([...items, { objectType: T, externalId: "bad", properties: {} }], { source: `src-${T}` })).toMatchObject({ created: 230, rejected: 1, rejections: [{ index: 230 }] });
  const values = [1, 2].map(d => ({ objectType: T, externalId: "p1", metric: `${T}_price`, end: `2026-01-0${d}`, value: 9.9 + d, currency: "CHF" }));
  expect(await nexo.pushObservations(values, { source: `src-${T}` })).toMatchObject({ created: 2 });
  const typed = new TypedClient<OntologyTypes>(nexo), part = await typed.find(T, "p1", `src-${T}`);
  expect((await typed.observations(part!, `${T}_price`, { latest: 1 })).map(v => v.value)).toEqual([11.9]);

  expect(await nexo.countObjects(T)).toBe(232);
  let seen = 0;
  for await (const _ of nexo.iterateObjects(T)) seen++;
  expect(seen).toBe(232);
  const page = await nexo.searchObjects(T, { filter: [{ property: "size", operator: "GREATER_THAN", value: 227 }], sortBy: "size", descending: true, limit: 1 });
  expect([page.items[0].properties.size, page.hasNextPage]).toEqual([229, true]);
  expect((await nexo.aggregateObjects(T, "MAX", { property: "size" }))[0].value).toBe(229);
  expect(Array.isArray(await nexo.semanticSearch("furniture", T))).toBe(true);
  await nexo.deleteObject(first.id);
  expect(await nexo.countObjects(T)).toBe(231);
  await nexo.agentChat("How many object types are there?").then(a => expect(a.message).not.toBe(""),
    (e: NexoApiError) => expect(e.message).toContain("language model"));   // none is configured
});
