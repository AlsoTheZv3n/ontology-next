-- What may be sent to a language model, see docs/language-models.md

-- Names of providers, or 'local' for every one that the operator runs. NULL: any
ALTER TABLE tenants ADD COLUMN llm_providers TEXT[];

-- Which placeholder stands for which value in a conversation, encrypted. NULL: nothing was hidden, or the time is over
ALTER TABLE agent_sessions ADD COLUMN pseudonyms TEXT;
-- Whether a message has placeholders in place of values that name people
ALTER TABLE agent_messages ADD COLUMN hidden BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX idx_agent_sessions_pseudonyms ON agent_sessions(last_active_at) WHERE pseudonyms IS NOT NULL;

-- New entries of these indexes are collected first and sorted in later. Until then every search reads them all, 4 MB by default. That is
-- too much for thousands of searches in a row.
ALTER INDEX idx_ontology_objects_properties SET (gin_pending_list_limit = 256);
ALTER INDEX idx_ontology_objects_properties_gin SET (gin_pending_list_limit = 256);

-- Which of some values exist: returns their positions. With the index on properties, thousands can be looked up at once. OFFSET 0 and the
-- settings leave PostgreSQL no other way: without statistics about the table, it would compare every value with every object.
CREATE FUNCTION system_known_values(object_type uuid, forms jsonb[]) RETURNS SETOF bigint
    LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, pg_temp SET enable_seqscan = off SET enable_indexscan = off
AS $$
BEGIN
    RETURN QUERY SELECT f.position FROM unnest(forms) WITH ORDINALITY AS f(form, position)
     WHERE EXISTS (SELECT 1 FROM (SELECT o.tenant_id, o.object_type_id FROM ontology_objects o WHERE o.properties @> f.form OFFSET 0) o
                    WHERE o.tenant_id = current_tenant_id() AND o.object_type_id = object_type);
END
$$;
REVOKE ALL ON FUNCTION system_known_values(uuid, jsonb[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION system_known_values(uuid, jsonb[]) TO nexo_app;
