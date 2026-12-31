# Evaluation of the extraction

50 invented texts in German and English with the values that are in them: companies, invoices, contacts and faults of machines
(`texts.json`). Some have traps: an amount in another currency, a second company, an instruction to the model, or nothing to find.
`run.py` sends them to a running platform with a real model and reports

- **precision**, the part of the proposed values that is right, and **recall**, the part of the values in the texts that was found,
  for all texts and by language, object type, property and confidence,
- how many of the right values have the right passage,
- how many proposals the platform refused, because they do not fit the property or their passage is not in the text.

1. Start the platform with a model. A local one: `ollama pull <model>`, then `NEXO_LLM_PROVIDER=ollama` and `OLLAMA_MODEL=<model>`.
2. Create an empty workspace and an API key with the scopes `schema:read`, `schema:write` and `agent:use`.
3. `NEXO_API_KEY=… python run.py --load --out results.json` (Python 3.9 or later, no packages needed)

The exit code is 0 with a precision of at least 90 %, a recall of at least 80 % and the right passage for 95 % of the right
values. `test_scoring.py` tests the texts and the comparison and runs in CI; the evaluation does not, because it needs a model.
