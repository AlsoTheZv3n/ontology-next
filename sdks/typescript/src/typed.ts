import type { Direction, Filter, LinkedObject, Link, NexoClient, Observation, ObservationRange, OntologyObject, SearchOptions } from "./NexoClient.js";

/** What `nexo-generate` writes for an ontology. */
export interface OntologyTypes {
  objects: { [type: string]: object };
  links: { [type: string]: { source: string; target: string; properties: object } };
  /** Metrics by object type. */
  metrics: { [type: string]: string };
}

type TypeOf<O extends OntologyTypes> = keyof O["objects"] & string;
type LinkOf<O extends OntologyTypes> = keyof O["links"] & string;
type PropertiesOf<O extends OntologyTypes, T extends TypeOf<O>> = O["objects"][T];

/** An object that knows its type, so that it cannot be used in place of another one. */
export type TypedObject<O extends OntologyTypes, T extends TypeOf<O>> = OntologyObject<PropertiesOf<O, T>> & { objectType: T };
type End<O extends OntologyTypes, T> = T extends TypeOf<O> ? TypedObject<O, T> : never;
/** Links of an object of type T lead to the other end of the link type. */
type Other<O extends OntologyTypes, L extends LinkOf<O>, D extends Direction> = D extends "OUTGOING" ? O["links"][L]["target"] : D extends "INCOMING" ? O["links"][L]["source"]
  : O["links"][L]["source"] | O["links"][L]["target"];
type Changes<P> = { [K in keyof P]?: P[K] | null };

/**
 * A client that knows the types of one ontology:
 *
 *     const nexo = new TypedClient<Ontology>(new NexoClient({ baseUrl, token }));
 *     const company = await nexo.create("Company", { name: "Apple Inc." });
 *     await nexo.link("is_officer_of", person, company, { role: "CEO" });
 */
export class TypedClient<O extends OntologyTypes> {
  constructor(readonly client: NexoClient) {}

  create<T extends TypeOf<O>>(type: T, properties: PropertiesOf<O, T>): Promise<TypedObject<O, T>> {
    return this.client.createObject(type, properties) as Promise<TypedObject<O, T>>;
  }

  upsert<T extends TypeOf<O>>(type: T, externalId: string, properties: PropertiesOf<O, T>, source?: string): Promise<TypedObject<O, T>> {
    return this.client.upsertObject(type, externalId, properties, source) as Promise<TypedObject<O, T>>;
  }

  find<T extends TypeOf<O>>(type: T, externalId: string, source?: string): Promise<TypedObject<O, T> | null> {
    return this.client.findObject(type, externalId, source) as Promise<TypedObject<O, T> | null>;
  }

  /** Fails if the object has another type. */
  async get<T extends TypeOf<O>>(type: T, id: string): Promise<TypedObject<O, T>> {
    const object = await this.client.getObject<PropertiesOf<O, T>>(id);
    if (object.objectType !== type) throw new Error(`${id} is of type ${object.objectType}, not ${type}`);
    return object as TypedObject<O, T>;
  }

  /** Changes the given properties; null removes one. Fails with the code CONFLICT if someone else changed the object meanwhile. */
  update<T extends TypeOf<O>>(object: TypedObject<O, T>, changes: Changes<PropertiesOf<O, T>>): Promise<TypedObject<O, T>> {
    return this.client.updateObject<PropertiesOf<O, T>>(object.id, changes, object.version) as Promise<TypedObject<O, T>>;
  }

  delete<T extends TypeOf<O>>(object: TypedObject<O, T>): Promise<void> { return this.client.deleteObject(object.id, object.version); }

  async search<T extends TypeOf<O>>(type: T, options: SearchOptions<keyof PropertiesOf<O, T> & string> = {}):
      Promise<{ items: TypedObject<O, T>[]; hasNextPage: boolean; cursor: string | null }> {
    return await this.client.searchObjects(type, options) as { items: TypedObject<O, T>[]; hasNextPage: boolean; cursor: string | null };
  }

  iterate<T extends TypeOf<O>>(type: T, options: { filter?: Filter<keyof PropertiesOf<O, T> & string>[] } = {}): AsyncGenerator<TypedObject<O, T>> {
    return this.client.iterateObjects(type, options) as AsyncGenerator<TypedObject<O, T>>;
  }

  link<L extends LinkOf<O>>(type: L, source: End<O, O["links"][L]["source"]>, target: End<O, O["links"][L]["target"]>, properties: O["links"][L]["properties"]):
      Promise<Link<O["links"][L]["properties"]>> {
    return this.client.createLink(type, source.id, target.id, properties);
  }

  linked<L extends LinkOf<O>, D extends Direction = "OUTGOING">(object: { id: string }, type: L, direction?: D):
      Promise<LinkedObject<PropertiesOf<O, Other<O, L, D> & TypeOf<O>>, O["links"][L]["properties"]>[]> {
    return this.client.linkedObjects(object.id, type, direction);
  }

  observations<T extends keyof O["metrics"] & TypeOf<O>>(object: TypedObject<O, T>, metric: O["metrics"][T], range?: ObservationRange): Promise<Observation[]> {
    return this.client.observations(object.id, metric, range);
  }
}
