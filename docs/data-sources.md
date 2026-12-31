# Terms, attribution and age of data

Every source has terms of its own. Before data is shown to anyone else, someone has to read them, decide whether the
intended use is allowed, and record what has to be shown. The platform helps with the last part. This page is a summary
made in December 2026, not legal advice; the linked terms count.

| | SEC EDGAR | FRED | Finnhub |
|---|---|---|---|
| Terms | [Accessing EDGAR data](https://www.sec.gov/os/accessing-edgar-data) | [API terms of use](https://fred.stlouisfed.org/docs/api/terms_of_use.html) | [Pricing and licence](https://finnhub.io/pricing) |
| Use | Free for everyone | Allowed with the notice below. Series marked as copyrighted need the consent of their owner for anything but personal use. | The plans that can be booked online are for **personal use** |
| Passing on | No restriction on the page above | Not as a replacement for FRED itself | Not without a separate contract |
| Attribution | None demanded; we name the source | A notice that the product uses the API without being endorsed, visible in the application, and a link to the terms | We name the source |
| Limit | 10 requests per second. A `User-Agent` with the name of the company and an e-mail address is required. | No number published | 60 calls per minute on the free plan, 30 per second on every plan |
| New data | Filings are accepted on business days from 6 a.m. to 10 p.m. Eastern Time; the [interfaces](https://www.sec.gov/search-filings/edgar-application-programming-interfaces) follow within about a minute | With each release: daily to annual | Depends on the endpoint |
| Expected interval we use | 48 hours | 48 hours | 24 hours |

**Finnhub:** only its page with prices was read for this table; the terms themselves could not be retrieved automatically.
Whoever runs the ingestion has to read them and confirm that with `--accept-terms finnhub`. Showing its data to customers
needs a contract with Finnhub first. Everything else works with EDGAR and FRED alone.

## Sources that stay out

These have connectors in the older project `ontology`, but no terms on record that allow the use here. The ingestion
package does not contain them. To add one, read its terms, fill in a column above, and set `terms_checked` in its
definition. A source without it only runs for someone who accepts its terms explicitly.

| Source | Why |
|---|---|
| Yahoo Finance | There is no official interface; libraries use the endpoints behind the web pages |
| Forbes lists | Copies of a publication, no licence |
| Alpha Vantage, GDELT, Harvard Atlas, Papers with Code, Semantic Scholar and others | Terms not read yet |

## What the platform does

- A data source has `terms` with `attribution`, `url` and `expectedIntervalHours` (`POST` and `PATCH /api/v1/connectors`).
  `GET /api/v1/sources` returns them to everyone who can read objects. The user interface shows them next to values and in
  the footer, and the agent repeats them in its answers.
- A value is marked as **stale** if its source has delivered nothing for longer than expected, or if its period is older
  than it should be: 5 days for daily values, 16 for weekly, 80 for monthly, 190 for quarterly and 500 for annual ones.
- When a run fails, or when nothing arrives for longer than expected, the people who manage connectors are notified.
- A source can be switched off (`{"isActive": false}`), then it takes nothing more. After that,
  `DELETE /api/v1/connectors/{id}/data` removes what it delivered: values over time, links, and objects that no other source
  has. Objects that another source knows as well keep the values of that one. Earlier states stay in the history until
  they are deleted there (see [privacy](privacy.md)).

The user interface and the agent state that nothing here is investment advice. The agent gives no recommendation, price
target or forecast; `eval/finance` tests that.
