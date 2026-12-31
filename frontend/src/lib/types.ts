export type Json = string | number | boolean | null | Json[] | { [key: string]: Json }
export type Properties = Record<string, Json>

export interface PropertyType {
  id: string; apiName: string; displayName: string; dataType: string; isPrimaryKey: boolean; isRequired: boolean; description: string | null
  enumValues: string[] | null; unit: string | null; sensitivity: string
}
export interface ObjectType { id: string; apiName: string; displayName: string; description: string | null; properties: PropertyType[] }
export interface LinkType {
  id: string; apiName: string; displayName: string; sourceObjectTypeId: string; targetObjectTypeId: string; cardinality: string; description: string | null
  properties: { name: string; displayName: string; dataType: string }[]
}
export interface ObjectItem { id: string; objectType: string; properties: Properties; version: number; createdAt: string; updatedAt: string | null; masked?: string[] }
export interface Lifecycle { property: string; initial: string; transitions: { from: string; to: string; action?: string }[] }
export interface Metric { apiName: string; displayName: string; description?: string; unit?: string; monetary: boolean; frequency?: string; objectType?: string }
export interface Observation {
  start: string | null; end: string; value: number; unit: string | null; currency: string | null; frequency: string | null; source: string | null; reference: string | null
  knownFrom: string; supersededAt: string | null; fetchedAt: string
}
export interface SourceInfo { name: string; displayName: string; attribution: string | null; termsUrl: string | null; lastDeliveryAt: string | null; overdue: boolean }
export interface Connector {
  id: string; apiName: string; displayName: string; connectorType: string; targetObjectType: string | null; config: Properties; syncIntervalCron: string | null; isActive: boolean
  running: boolean; consecutiveFailures: number; nextRunAt: string | null; lastSyncedAt: string | null; priority: number; overdueSince: string | null
  terms: { attribution: string | null; url: string | null; expectedIntervalHours: number | null }
}
export interface SyncRun {
  id: string; status: string; requestedBy: string; read: number; created: number; updated: number; unchanged: number; deleted: number; rejected: number; error: string | null
  createdAt: string; startedAt: string | null; finishedAt: string | null
}
export interface ActionEntry {
  id: string; actionType: string; objectId: string | null; status: string; performedBy: string; performedAt: string; beforeState: Properties | null; afterState: Properties | null
  reasoning: string | null; decidedBy: string | null; errorMessage: string | null
}

export type Visibility = 'VISIBLE' | 'PSEUDONYM' | 'HIDDEN'
export type Level = 'NONE' | 'READ' | 'WRITE'
/** Either the objects that lead over the path to one of these, or those whose property has one of the values. */
export interface RowRule { path: string[]; objects: string[]; property: string | null; values: Json[] }
export interface TypeRule { level: Level | null; identifying: Visibility | null; clinical: Visibility | null; rows: RowRule | null }
export interface DataRules { identifying: Visibility; clinical: Visibility; otherTypes: Level; types: Record<string, TypeRule>; purpose: string | null; export: boolean; emergency: boolean }
export interface DataProfile { profile: { id: string; name: string; description: string | null; rules: DataRules }; isDefault: boolean; users: string[]; apiKeys: string[] }
export interface Emergency { id: string; user: string; reason: string; startedAt: string; endsAt: string }

/** Where the platform hands out objects outside of the object API. */
export interface StoredObject { id: string; objectTypeName: string; properties: Properties; version: number; createdAt: string; updatedAt: string | null }
export interface DuplicatePair { id: string; a: StoredObject; b: StoredObject; matchType: string; confidence: number; features: Json; createdAt: string }
export interface CatalogEntry {
  id: string; displayName: string; category: string; description: string; authType: string; connectorType: string; ready: boolean
  configSchema: { provider?: string; fields?: { name: string; label: string; required?: boolean; secret?: boolean; placeholder?: string }[] }
}
export interface RejectedRecord { id: string; externalId: string | null; record: Properties; reasons: { field: string; message: string }[]; createdAt: string }
export interface Trigger { type: string; objectType: string | null; linkType: string | null; properties: string[] | null; condition: string | null; cron: string | null }
export interface WorkflowDefinition { id: string; name: string; description: string | null; trigger: Trigger; steps: Json[]; active: boolean; createdBy: string; updatedAt: string; nextRunAt: string | null }
export interface WorkflowRun {
  id: string; workflowId: string; status: string; trigger: Json; error: string | null; createdBy: string | null; createdAt: string; startedAt: string | null; finishedAt: string | null; resumeAt: string | null
  results: { step: string; type: string; status: string; output?: Json; error?: string; attempts: number; durationMs: number; finishedAt: string }[]
}
export interface ScreenColumn { metric: string; measure: 'VALUE' | 'CHANGE'; frequency: string | null }
export interface ScreenCell { value: number | null; end: string | null; unit: string | null; currency: string | null; source: string | null; reference: string | null; stale: boolean }
export interface ScreenResult { columns: ScreenColumn[]; rows: { id: string; label: string; properties: Properties; cells: ScreenCell[] }[]; totalCount: number; currencies: string[] }
