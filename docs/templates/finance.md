# Template: finance research

`POST /api/v1/templates/finance/install` creates the types below. The file is
`backend/src/main/resources/templates/finance.json`; every property has a description there, which the agent reads too.

| Type | Identified by |
|---|---|
| `Company` | `cik`, `lei`, `isin`, `ticker` with `exchange`, in this order; otherwise a similar name is proposed for review |
| `Person` | `cik`; otherwise the name, only among the officers of one company |
| `Filing` | `accessionNumber` |
| `MacroIndicator` | `seriesId` |
| `Commodity` | `code` |
| `Country` | `isoCode` |

Links: `is_officer_of` (with `role`, `since`, `until`), `filed`, `headquartered_in`, `competitor_of`, `measured_for`.

## Where the values come from

| Property | SEC EDGAR | Finnhub | FRED |
|---|---|---|---|
| `Company.name` | `submissions.name` | `profile2.name` | |
| `Company.cik` | `submissions.cik`, ten digits | | |
| `Company.ticker` | `submissions.tickers[0]` | `profile2.ticker` | |
| `Company.exchange` | `submissions.exchanges[0]`, as market identifier code | `profile2.exchange`, as market identifier code | |
| `Company.sicCode` | `submissions.sic` | | |
| `Company.industry` | `submissions.sicDescription` | `profile2.finnhubIndustry` | |
| `Company.country` | | `profile2.country` | |
| `Company.website` | `submissions.website` | `profile2.weburl` | |
| `Person.name`, `Person.cik` | reporting owner of the forms 3, 4 and 5 | | |
| `is_officer_of.role` | `officerTitle` of the forms 3, 4 and 5 | | |
| `Filing.accessionNumber` | `filings.recent.accessionNumber` | | |
| `Filing.formType`, `filedAt`, `periodEnd`, `title` | `form`, `filingDate`, `reportDate`, `primaryDocDescription` | | |
| `Filing.url` | address of `primaryDocument` in the archive | | |
| `MacroIndicator.seriesId`, `name`, `unitName`, `seasonalAdjustment` | | | `id`, `title`, `units`, `seasonal_adjustment` |
| `MacroIndicator.frequency` | | | `frequency_short` |

Where two sources have a value, the one with the lower `priority` number wins, see [duplicates](../duplicates.md).
