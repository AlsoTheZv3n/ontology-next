import { execFile } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer, type Server } from "node:http";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import ts from "typescript";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { generate, type SchemaDocument } from "../src/index.js";

const root = fileURLToPath(new URL("..", import.meta.url));
const directory = mkdtempSync(join(tmpdir(), "nexo-generate-"));
afterAll(() => rmSync(directory, { recursive: true, force: true }));

const schema: SchemaDocument = {
  objectTypes: [
    { apiName: "Company", description: "A business */ or bank", properties: [
      { apiName: "name", dataType: "STRING", isRequired: true, description: "Legal name" }, { apiName: "country", dataType: "ENUM", enumValues: ["CH", "US"] },
      { apiName: "margin", dataType: "DECIMAL", unit: "%" }, { apiName: "founded", dataType: "DATE" }, { apiName: "extra", dataType: "JSON" }] },
    { apiName: "Person", properties: [{ apiName: "name", dataType: "STRING", isRequired: true }] },
    { apiName: "person", properties: [] },
  ],
  linkTypes: [
    { apiName: "is_officer_of", sourceType: "Person", targetType: "Company", properties: [{ apiName: "role", dataType: "STRING", isRequired: true }] },
    { apiName: "competitor_of", sourceType: "Company", targetType: "Company" },
  ],
  metrics: [{ apiName: "revenue", objectType: "Company" }, { apiName: "headcount" }],
};

/** What an application does with the generated types. Every call has to compile. */
const APPLICATION = `
import { NexoClient, TypedClient } from "@nexoai/ontology-sdk";
import type { Ontology } from "./ontology.js";

export async function example(): Promise<string | undefined> {
  const nexo = new TypedClient<Ontology>(new NexoClient({ baseUrl: "http://server" }));
  const company = await nexo.create("Company", { name: "Alpha", country: "CH", margin: 12.5, extra: { a: [1, null] } });
  const person = await nexo.upsert("Person", "p1", { name: "Ann" });
  await nexo.link("is_officer_of", person, company, { role: "CEO" });
  await nexo.link("competitor_of", company, company, {});
  await nexo.update(company, { margin: null, founded: "2020-01-01" });
  const [officer] = await nexo.linked(company, "is_officer_of", "INCOMING");
  const role: string = officer.properties.role, name: string = officer.object.properties.name;
  const [founded] = (await nexo.search("Company", { filter: [{ property: "country", operator: "EQUALS", value: "CH" }], sortBy: "margin" })).items;
  const values = await nexo.observations(company, "revenue", { latest: 5 });
  await nexo.observations(person, "headcount");
  return role + name + founded.properties.country + values.length;
}
`;

function compile(file: string, ontology: string, application: string): string[] {
  writeFileSync(join(directory, "ontology.ts"), ontology);
  writeFileSync(join(directory, file), application);
  const program = ts.createProgram([join(directory, file)], {
    strict: true, noEmit: true, target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.NodeNext, moduleResolution: ts.ModuleResolutionKind.NodeNext, types: ["node"], typeRoots: [join(root, "node_modules", "@types")],
    exactOptionalPropertyTypes: true, noUncheckedIndexedAccess: false, paths: { "@nexoai/ontology-sdk": [join(root, "dist", "index.d.ts")] },
  });
  return ts.getPreEmitDiagnostics(program).map(d => ts.flattenDiagnosticMessageText(d.messageText, "\n"));
}

describe("generated types", () => {
  it("compile under strict, together with an application", () => {
    const code = generate(schema);
    expect(code).toContain("/** Legal name */\n  name: string;");
    expect(code).toContain('country?: "CH" | "US";');
    expect(code).toContain("/** Unit: % */\n  margin?: number;");
    expect(code).toContain("person: Person2;");
    expect(compile("app.ts", code, APPLICATION)).toEqual([]);
    expect(generate({ ...schema, objectTypes: [...schema.objectTypes].reverse() }), "the order of the schema does not matter").toBe(code);
  });

  it.each([
    ["a property was renamed", (s: SchemaDocument) => { s.objectTypes[0].properties![2].apiName = "netMargin"; }, "margin"],
    ["a property became required", (s: SchemaDocument) => { s.objectTypes[1].properties!.push({ apiName: "email", dataType: "STRING", isRequired: true }); }, "email"],
    ["a type changed", (s: SchemaDocument) => { s.objectTypes[0].properties![2].dataType = "STRING"; }, "not assignable to type 'string"],
    ["a value of an enum is gone", (s: SchemaDocument) => { s.objectTypes[0].properties![1].enumValues = ["US"]; }, '"CH"'],
    ["a link leads elsewhere", (s: SchemaDocument) => { s.linkTypes[0].targetType = "Person"; }, "not assignable"],
    ["a metric is gone", (s: SchemaDocument) => { s.metrics = [{ apiName: "headcount" }]; }, "revenue"],
  ])("do not compile when %s", (_name, change, expected) => {
    const changed = structuredClone(schema);
    change(changed);
    const problems = compile("app.ts", generate(changed), APPLICATION);
    expect(problems.join("\n")).toContain(expected);
  });

  it.each([
    ["an object of another type", 'nexo.link("is_officer_of", company, company, { role: "x" })'],
    ["a metric of another type", 'nexo.observations(person, "revenue")'],
    ["an unknown type", 'nexo.create("Nothing", {})'],
    ["an unknown property", 'nexo.create("Person", { name: "x", age: 3 })'],
    ["a filter on an unknown property", 'nexo.search("Person", { filter: [{ property: "age", operator: "EQUALS", value: 3 }] })'],
  ])("refuse %s", (_name, call) => {
    expect(compile("app.ts", generate(schema), APPLICATION.replace("  return role", `  await ${call};\n  return role`))).not.toEqual([]);
  });
});

describe("nexo-generate", () => {
  const run = promisify(execFile);
  const cli = (args: string[], env: Record<string, string> = {}) => run(process.execPath, [join(root, "dist/cli/generate.js"), ...args], { env: { ...process.env, ...env } })
    .then(r => ({ code: 0, ...r }), (e: { code: number; stdout: string; stderr: string }) => ({ code: e.code, stdout: e.stdout, stderr: e.stderr }));
  let server: Server, url: string;

  beforeAll(async () => {
    server = createServer((request, response) => {
      const allowed = request.url === "/api/v1/ontology/schema" && request.headers.authorization === "Bearer nexo_key";
      response.writeHead(allowed ? 200 : 401).end(JSON.stringify(allowed ? schema : { detail: "Sign in first" }));
    }).listen(0, "127.0.0.1");
    await new Promise(ready => server.once("listening", ready));
    url = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  });
  afterAll(() => { server.close(); });

  it("reads an exported file and a running platform", async () => {
    const file = join(directory, "schema.json"), out = join(directory, "out.ts");
    writeFileSync(file, JSON.stringify(schema));
    expect((await cli(["--schema", file, "--out", out, "--check"])).code).toBe(1);
    expect((await cli(["--schema", file, "--out", out])).code).toBe(0);
    expect(readFileSync(out, "utf8")).toBe(generate(schema));
    expect((await cli(["--schema", file, "--out", out, "--check"])).code).toBe(0);
    const online = await cli(["--url", url], { NEXO_API_KEY: "nexo_key" });
    expect(online.stdout).toBe(generate(schema));
  });

  it("explains what is wrong", async () => {
    expect((await cli([])).stderr).toContain("--url or --schema");
    expect(await cli(["--url", url], { NEXO_API_KEY: "wrong" })).toMatchObject({ code: 2, stderr: "Sign in first\n" });
    writeFileSync(join(directory, "other.json"), "{}");
    expect((await cli(["--schema", join(directory, "other.json")])).stderr).toContain("not a schema");
  });
});
