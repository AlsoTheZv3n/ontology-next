# ADR 0008: Functions that people of a workspace write

Status: accepted, December 2026

## Context

Workspaces need calculations of their own: a body mass index, a margin, a score that several workflows use. `nexo-fabric`, an earlier project, has a layer for that
which runs JavaScript with Mozilla Rhino on the server (`core/functions/FunctionExecutionEngine`). It was reviewed before taking anything over:

| Question | Finding |
|---|---|
| Access to Java classes | **Open.** The scope is made with `initStandardObjects()`, which gives every script `Packages` and `java`. `java.lang.Runtime.getRuntime().exec(…)` runs a program with the rights of the server. There is no `ClassShutter`. The comment in the code claims the opposite |
| Endless loops | **Not stopped.** After five seconds the caller gets an error, but `cancel(true)` only sets a flag that an interpreted loop never looks at. Four such calls occupy all four threads for good |
| Memory | No limit. A script can fill the memory of the whole application |
| Quotas per workspace | None. All share the four threads |
| Numbers | Converted to `double`, so amounts lose digits |

## Decision

The [expression language](0003-expressions.md) that workflows use already, extended by functions with a name. JavaScript is not taken over.

- A function has parameters and one formula. It can call the built-in functions, but no other function of the workspace. So there is no recursion.
- A formula cannot loop, assign or reach anything outside its input. Length, nesting, steps and the size of texts are limited, and a function shares the limits of the formula that calls it.
- `SandboxTest` reads the bytecode of the language and fails if it refers to any class outside a short list, which has neither files nor network nor processes nor reflection.
- Computed properties store their result, so it can be searched and sorted. They are calculated whenever the object is written, and again in the background when a formula changes.
- Every execution is recorded with duration and outcome.

## Consequences

- There are calculations that cannot be written: anything over a list with a condition per element, or over linked objects. They belong into a program that uses the API.
- A computed property cannot use the current day, because its stored value would become wrong overnight. It cannot read another computed property either.
- What is calculated from protected values has to have the same protection. A formula cannot mix identifying and clinical values.

## Alternatives

- **Rhino with `initSafeStandardObjects`, a `ClassShutter` and an instruction observer**: closes the first two holes. Memory stays open, since Rhino has no limit for it: one line that doubles a
  text often enough is sufficient. It would have to run in a process of its own.
- **GraalVM isolates**: limits for time and memory that can be relied on, in the commercial edition.
- **WebAssembly**: a real sandbox, but people would have to compile their formulas.
