-- States of objects and the ways from one to the next, see docs/lifecycle.md
ALTER TABLE object_types ADD COLUMN lifecycle JSONB;
