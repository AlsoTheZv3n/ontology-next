#!/usr/bin/env node
import { readFile, writeFile } from "node:fs/promises";
import { parseArgs } from "node:util";
import { generate, type SchemaDocument } from "../generate.js";
import { NexoClient } from "../NexoClient.js";

const HELP = `Writes TypeScript types for an ontology.

  NEXO_API_KEY=… nexo-generate --url http://localhost:8081 --out src/ontology.ts
  nexo-generate --schema schema.json --out src/ontology.ts

  --url      address of the platform; the API key in NEXO_API_KEY needs the scope schema:read
  --schema   exported schema: schema.json of a data export, or the answer of GET /api/v1/ontology/schema
  --out      file to write; without it, the types go to the standard output
  --check    changes nothing and ends with 1 if the file is not up to date
  --module   package to import from, default @nexoai/ontology-sdk`;

async function main(): Promise<number> {
  const { values } = parseArgs({ options: {
    url: { type: "string" }, schema: { type: "string" }, out: { type: "string" }, check: { type: "boolean" }, module: { type: "string" }, help: { type: "boolean", short: "h" },
  } });
  if (values.help) {
    console.log(HELP);
    return 0;
  }
  if (!values.url === !values.schema) throw new Error("Give either --url or --schema. --help shows how.");
  if (values.check && !values.out) throw new Error("--check needs --out");
  let schema: SchemaDocument;
  if (values.schema) {
    schema = JSON.parse(await readFile(values.schema, "utf8")) as SchemaDocument;
  } else {
    if (!process.env.NEXO_API_KEY) throw new Error("Set NEXO_API_KEY to an API key with the scope schema:read");
    schema = await new NexoClient({ baseUrl: values.url!, token: process.env.NEXO_API_KEY }).exportSchema() as SchemaDocument;
  }
  if (!Array.isArray(schema.objectTypes) || !Array.isArray(schema.linkTypes)) throw new Error("This is not a schema: objectTypes and linkTypes are missing");
  const code = generate(schema, values.module);
  if (!values.out) {
    process.stdout.write(code);
    return 0;
  }
  const current = await readFile(values.out, "utf8").catch(() => null);
  if (values.check) {
    if (current === code) return 0;
    console.error(`${values.out} is not up to date`);
    return 1;
  }
  if (current !== code) await writeFile(values.out, code);
  console.error(`${values.out}: ${schema.objectTypes.length} object types, ${schema.linkTypes.length} link types${current === code ? ", unchanged" : ""}`);
  return 0;
}

main().then(code => { process.exitCode = code; }, (e: Error) => {
  console.error(e.message);
  process.exitCode = 2;
});
