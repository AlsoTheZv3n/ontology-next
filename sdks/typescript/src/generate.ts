/** The part of the schema document (`GET /api/v1/ontology/schema`) that matters for types. */
export interface SchemaDocument {
  objectTypes: { apiName: string; description?: string | null; properties?: SchemaProperty[] | null }[];
  linkTypes: { apiName: string; sourceType: string; targetType: string; description?: string | null; properties?: SchemaProperty[] | null }[];
  metrics?: { apiName: string; objectType?: string | null }[];
}

export interface SchemaProperty {
  apiName: string;
  dataType: string;
  isRequired?: boolean;
  description?: string | null;
  enumValues?: string[] | null;
  unit?: string | null;
}

/** Writes TypeScript types for an ontology, to be used with `TypedClient`. The same schema always gives the same text. */
export function generate(schema: SchemaDocument, module = "@nexoai/ontology-sdk"): string {
  const names = new Names();
  const objects = [...schema.objectTypes].sort(byName), links = [...schema.linkTypes].sort(byName);
  const typeNames = new Map(objects.map(t => [t.apiName, names.of(t.apiName)]));
  const linkNames = new Map(links.filter(l => l.properties?.length).map(l => [l.apiName, names.of(l.apiName + "_link")]));
  const body: string[] = [];
  for (const type of objects) body.push(interfaceOf(typeNames.get(type.apiName)!, type.description, type.properties ?? []));
  for (const link of links) if (linkNames.has(link.apiName)) body.push(interfaceOf(linkNames.get(link.apiName)!, link.description, link.properties ?? []));

  const metrics = [...(schema.metrics ?? [])].sort(byName);
  const general = metrics.filter(m => !m.objectType);
  body.push([
    "export type Ontology = {",
    "  objects: {",
    ...objects.map(t => `    ${key(t.apiName)}: ${typeNames.get(t.apiName)};`),
    "  };",
    "  links: {",
    ...links.map(l => `    ${key(l.apiName)}: { source: ${text(l.sourceType)}; target: ${text(l.targetType)}; properties: ${linkNames.get(l.apiName) ?? "Record<string, never>"} };`),
    "  };",
    "  metrics: {",
    ...objects.map(t => {
      const own = [...metrics.filter(m => m.objectType === t.apiName), ...general].map(m => text(m.apiName));
      return `    ${key(t.apiName)}: ${own.length > 0 ? own.join(" | ") : "never"};`;
    }),
    "  };",
    "};",
  ].join("\n"));
  const content = body.join("\n\n");
  const imports = /\bJson\b/.test(content) ? `import type { Json } from ${text(module)};\n\n` : "";
  return `// Written by nexo-generate from the schema of the ontology. Do not edit; generate it again instead.\n\n${imports}${content}\n`;
}

function interfaceOf(name: string, description: string | null | undefined, properties: SchemaProperty[]): string {
  return [...comment(description, ""), `export interface ${name} {`, ...properties.flatMap(p => [
    ...comment([p.description, p.unit ? `Unit: ${p.unit}` : null].filter(Boolean).join(". "), "  "),
    `  ${key(p.apiName)}${p.isRequired ? "" : "?"}: ${typeOf(p)};`,
  ]), "}"].join("\n");
}

function typeOf(p: SchemaProperty): string {
  switch (p.dataType) {
    case "STRING": case "DATE": case "DATETIME": return "string";
    case "INTEGER": case "FLOAT": case "DECIMAL": return "number";
    case "BOOLEAN": return "boolean";
    case "ENUM": return p.enumValues?.length ? p.enumValues.map(text).join(" | ") : "string";
    case "GEO_POINT": return "{ lat: number; lon: number }";
    case "CODED": return "{ system: string; code: string; display?: string }";
    case "QUANTITY": return '{ value: number; unit: string; code?: string; comparator?: "<" | "<=" | ">=" | ">" }';
    case "ARRAY": return "Json[]";
    default: return "Json";
  }
}

const byName = (a: { apiName: string }, b: { apiName: string }) => a.apiName < b.apiName ? -1 : a.apiName > b.apiName ? 1 : 0;
const text = (value: string) => JSON.stringify(value);
const key = (name: string) => /^[A-Za-z_$][\w$]*$/.test(name) ? name : text(name);

function comment(content: string | null | undefined, indent: string): string[] {
  return content ? [`${indent}/** ${content.replace(/\*\//g, "* /").replace(/\s+/g, " ").trim()} */`] : [];
}

/** Names of interfaces: `is_officer_of` becomes `IsOfficerOf`. Names that are taken get a number. */
class Names {
  private readonly used = new Set(["Ontology", "Json", "Record", "Array", "Object", "String", "Number", "Boolean"]);

  of(apiName: string): string {
    const base = apiName.split(/[^A-Za-z0-9]+/).filter(Boolean).map(w => w[0].toUpperCase() + w.slice(1)).join("").replace(/^(?=\d)/, "T") || "Type";
    let name = base;
    for (let i = 2; this.used.has(name); i++) name = base + i;
    this.used.add(name);
    return name;
  }
}
