# ADR 0003: One expression language

Status: accepted, December 2026

## Context

Workflows need conditions and values taken from earlier steps, and computed properties (#59) need formulas.
Until now each place had its own small notation: `field op value` with six operators, and `{{path}}` without any
calculation. People of a workspace write these formulas, so they must not be able to reach anything but the
document they are given, and must not be able to occupy the server.

## Decision

A small language of our own (`core/expression`), used wherever a formula is allowed.

- Values are JSON values. Numbers are decimals with 34 digits, so amounts are exact. Dates are ISO texts.
- Operators: `+ - * / %`, `== != < <= > >=`, `&& || !`, `? :`, `in`, field access with `.` and `[…]`.
- Functions come from a fixed list (`Functions`). They have no side effects.
- A missing field is `null`. `null` in a calculation gives `null`; in a condition it counts as false.
- There are no loops, assignments, function definitions or access to classes. Length, nesting, steps and size of
  texts are limited, so every formula ends within milliseconds.
- Formulas are parsed when they are saved. A mistake is reported with its position.
- In texts, `${…}` marks a formula. If the text consists of one formula only, its value keeps its type.

## Consequences

Formulas are stored as text and evaluated in the application, not in the database. A list cannot be filtered by a
formula; computed properties therefore store their result ([ADR 0008](0008-functions.md)).

## Alternatives

- **Spring Expression Language**: reaches classes and beans. The restricted `SimpleEvaluationContext` still calls
  methods of the values and has no limit on running time.
- **JavaScript in GraalVM**: powerful, but a sandbox with reliable limits needs the commercial edition, and it adds
  about 100 MB.
- **CEL**: a good fit in principle. Its Java implementation brings protobuf and Guava, treats decimals as doubles, and
  would have to be bent for `null` and money.
