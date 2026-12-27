import { readdirSync, readFileSync } from "node:fs";
import { buildSchema, parse, validate } from "graphql";
import { describe, expect, it } from "vitest";
import * as operations from "../src/operations.js";

const directory = new URL("../../../backend/src/main/resources/graphql/", import.meta.url);
const schema = buildSchema(readdirSync(directory).filter(f => f.endsWith(".graphqls")).map(f => readFileSync(new URL(f, directory), "utf8")).join("\n"));

describe("GraphQL operations fit the schema of the server", () => {
  it.each(Object.entries(operations))("%s", (_name, operation) => {
    expect(validate(schema, parse(operation))).toEqual([]);
  });
});
