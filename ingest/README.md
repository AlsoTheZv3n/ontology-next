# Finance data from public sources

`nexo-ingest` reads SEC EDGAR, FRED and Finnhub and writes companies, officers, filings, figures, prices and economic
indicators into a workspace, with the template [finance](../docs/templates/finance.md). It uses the public API of the platform
only, so keys of the sources stay with this program.

```bash
pip install ./sdks/python ./ingest          # from a clone of this repository

export NEXO_URL=http://localhost:8081
export NEXO_API_KEY=…                       # scopes schema:read schema:write objects:write connectors:read connectors:manage
export SEC_USER_AGENT="Example AG data@example.com"   # the SEC wants to know who asks
export FRED_API_KEY=…                       # free: https://fred.stlouisfed.org/docs/api/api_key.html
export FINNHUB_API_KEY=…                    # https://finnhub.io/register

nexo-ingest --accept-terms finnhub
```

Without further options it loads 50 large companies and ten series for five years. `--companies AAPL,MSFT` or a file with
one symbol per line, `--series`, `--years` and `--sources edgar,fred` change that. A source without its key is left out.
Read [terms, attribution and age of data](../docs/data-sources.md) before you show the data to anyone.

A second run with unchanged sources writes nothing. A figure that was corrected keeps its earlier value. If a source
fails, the others go on; the run is closed as failed, and the people who manage connectors are notified. Each source
ends with a line such as

```
edgar: ok; objects 1412 new, 0 changed, 0 unchanged; links 1500; values 3950 new, 5 restated, 0 unchanged; 0 rejected; 0 problems; 650 requests, 92 s
```

The exit code is 1 if a source failed.

## Regularly

`nexo-ingest --every 12h` keeps running. With Docker, enter `INGEST_API_KEY` and the settings above in `.env`, then
`docker compose --profile ingest up -d`. If nothing arrives for longer than the expected interval, for example because the
container stopped, the platform notifies the people who manage connectors.

## Without the sources

`--record <directory>` keeps every answer, without keys. `--replay <directory>` reads them again and asks nobody. The
end-to-end scenario uses this with generated answers, see `e2e/finance`.

## Adding a source

1. Read its terms and add a column to [docs/data-sources.md](../docs/data-sources.md).
2. Write a module in `nexo_ingest/sources/` with a class derived from `Source`: name, attribution, address of the terms,
   `terms_checked`, expected interval, priority, requests per second, and the environment variables it needs.
3. `load` yields `Batch` objects. Objects and links have the form of [docs/batch.md](../docs/batch.md), values that of
   [docs/observations.md](../docs/observations.md). Use the id of the source as `externalId`, and fill in identifiers such as
   `cik`, `isin`, or `ticker` with `exchange`, so that the platform recognises the same company from another source.
4. Ask with the given `fetcher`: it keeps to the speed limit, repeats failed requests, and records. Report a record that
   cannot be read with `problem(…)`; raise `SourceError` only if the source as a whole cannot be used.
5. Add the class to `SOURCES`, and test the functions that turn an answer into records, as in `tests/test_sources.py`.

```python
class WorldBank(Source):
    name, display_name = "worldbank", "World Bank"
    attribution, terms_url, terms_checked = "Source: World Bank Open Data", "https://…", date(2027, 1, 4)
    expected_interval_hours, priority, per_second = 24 * 31, 20, 5.0

    async def load(self, fetcher, scope, problem):
        for series in ("NY.GDP.MKTP.CD",):
            answer = await fetcher.json(f"https://api.worldbank.org/v2/country/US/indicator/{series}", {"format": "json"})
            yield Batch(objects=[…], observations=[…])
```
