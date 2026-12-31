# Language models

The agent, and the [extraction of values from texts](extraction.md), send data to the language model that the operator configured. Which data that may be is decided here.

## Which models

| Setting | Who | Effect |
|---|---|---|
| `NEXO_LLM_PROVIDER` and the settings of the provider | operator | the model that is used. Others that have a model configured as well are used for workspaces that do not allow the first one |
| `OPENAI_LOCAL=true` | operator | the endpoint runs on infrastructure of the operator. Ollama always counts as local |
| `PUT /api/v1/settings/language-models` with `{"allowed": ["local"]}` | owner of a workspace | only providers in the list receive data of this workspace: `anthropic`, `openai`, `ollama`, or `local` for all that the operator runs |

Without a list, every configured provider is allowed. A workspace with real medical data ([ADR 0005](adr/0005-medical-data.md)) allows only local ones until an owner decides otherwise.

The list is checked for every request. If no configured provider is on it, the agent refuses to work there. The operator learns about such workspaces from a
warning at startup. With `NEXO_LLM_STRICT_WORKSPACES=true`, the application does not start at all in that case. This is off by default, because one workspace
could otherwise keep the installation from starting.

## What an external provider sees

If a workspace has properties of the class `IDENTIFYING`, values that name people are replaced by placeholders before anything is sent to a provider that is not
local. The model sees `[familyName-1] was born on [birthDate-1]`; in its answers and in the arguments of its tools, the placeholders are turned back into the values. The
user sees no difference.

Replaced are

- identifying properties of every object that a tool returns, in every text of the result,
- e-mail addresses, telephone numbers, Swiss social security numbers, streets with a number, names after a title such as "Frau" or "Dr.", and dates of birth, in questions and in results,
- every word, and every name of up to three words, that some object of the workspace has as an identifying property. This works without decrypting anything, because the values
  are found by their hash. Upper and lower case, a genitive and the date format make no difference.

`LlmGateway` is the only way to a model. It replaces the known values once more in everything it sends, and refuses a request to an external provider without this check.

**Not recognised** are names of people who are in no object, if they stand in a text without a title, and descriptions that let somebody guess who is meant. Clinical values, the
ids of objects and the structure of the data are sent as they are. The data is pseudonymous, not anonymous: a contract with the provider and a legal basis are still needed.

The placeholders of a conversation are stored encrypted with it, so that it can go on. They are forgotten 24 hours after its last message (`AGENT_PLACEHOLDER_RETENTION`), and
when a person in them is erased. After that, the earlier messages are no longer sent.

Embeddings are computed inside the application and never sent anywhere.

## No advice about health

If a workspace has clinical data, the agent describes what is recorded. Questions for a diagnosis, a prognosis or a treatment are declined by fixed rules in German and English
before a model sees them (`ClinicalAdvice`), and so is an answer that recommends a treatment. The model has the same instruction for what the rules miss.
