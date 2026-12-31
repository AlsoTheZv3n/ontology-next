# Values from texts

`extractProperties` finds the values of an object type in a text, such as an e-mail, an invoice or a report. It needs a [language model](language-models.md)
and the permission `agent:use`, and counts as a question to the agent.

```graphql
query {
  extractProperties(targetObjectType: "Company", rawText: "Die Alder AG aus Bern erzielte 2025 einen Umsatz von 1,2 Mio. CHF.") {
    values { property value confidence start end quote }
    properties
    missing
    rejected { property value reason }
  }
}
```

```json
{
  "values": [
    {"property": "name", "value": "Alder AG", "confidence": 0.98, "start": 4, "end": 12, "quote": "Alder AG"},
    {"property": "revenue", "value": 1200000, "confidence": 0.9, "start": 53, "end": 65, "quote": "1,2 Mio. CHF"}
  ],
  "properties": {"name": "Alder AG", "revenue": 1200000},
  "missing": ["vat"],
  "rejected": []
}
```

**The result is a proposal.** Nothing is stored. After somebody has looked at it, `properties` can be given to `createObject`. In the web interface, "Fill in from a
text" in the dialog for a new object does this: it fills the form, and a person creates the object.

The model works with the names, descriptions, units and allowed values of the properties, so a good description helps it. The platform checks its answer:

- A value has to fit its property, by the same rules as every other write. If not, it is in `rejected`.
- The passage has to be in the text; case and white space do not matter. A value with an invented passage is in `rejected`. `start` and `end` count characters as JavaScript and Java do (UTF-16).
- `confidence` is what the model says about itself, which is a hint and not a probability. It is at most 0.5 if the passage does not contain the value as such, for example for
  "twelve" or a category that is only described.
- `missing` lists required properties without a value.

Coordinates, documents (`JSON`), codes (`CODED`) and [computed properties](functions.md) are not extracted: a text does not state them, and a model would make them up.
A text has at most 20 000 characters and describes one object.

What an external model receives follows the rules for [language models](language-models.md): names of people are replaced first if the workspace has properties of the class
`IDENTIFYING`. With Ollama or another local model, the text stays on infrastructure of the operator.

How good a model is at this: [eval/extraction](../eval/extraction/README.md) has 50 texts in German and English and reports precision and recall.
