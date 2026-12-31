# ADR 0004: Values over time

Status: accepted, December 2026

## Context

Most finance data and much medical data is a value per period or moment: revenue of a year, a closing price, a lab
result. A property of an object holds one value. `object_history` says when a property was edited, not which period it
describes. One object per value would multiply the number of objects, embeddings and duplicate checks without adding
meaning.

## Decision

A table `observations` in the same PostgreSQL database, next to a catalogue `metrics` that says what is measured.

- A row belongs to an object and a metric, and has an end, an optional beginning, a value, a unit, a currency, a source
  and a reference to where the value stands there.
- Rows are never overwritten. A different value for the same period from the same source closes the earlier row
  (`superseded_at`). `known_from` is the day of publication, so the state of knowledge of any day can be read.
- Sources do not overwrite each other. Which one counts is decided when reading, by the priority of the source.
- The table is partitioned by a hash of the object into 16 parts. Every query names its objects, so it touches the parts
  it needs; indexes stay small, and maintenance runs in portions. Row-level security applies to the table and to each part.
- A row remembers the object it was written for, so that the merge of two objects can be undone.

Measured with one million values in 400 series: reading 2500 values, about as many as a closing price has in ten years, stays
well below 100 ms at the 95th percentile (`ObservationIT`).

## Alternatives

- **TimescaleDB**: compresses better and computes aggregates in advance. It is an extension that many managed databases do
  not offer, its more useful features are not under an open-source licence, and the image with pgvector does not contain it.
  Worth another look at some hundred million values.
- **Partitions by time**: help to drop old data and to read all objects of one day. Research reads long series of a few
  objects, which would touch every partition, and new partitions would have to be created all the time.
- **A time-series database next to PostgreSQL**: a second system to operate, without row-level security and without
  transactions across both.

## Consequences

Values are numeric. Texts and codes, such as a diagnosis, stay properties of objects.
