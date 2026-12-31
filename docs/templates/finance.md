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

## Values over time

Installed as [metrics](../observations.md). The tags are those of the US GAAP taxonomy in the company facts of EDGAR; if a
company uses another one of the list, the first that has a value counts.

| Metric | SEC EDGAR (`companyfacts`) | Finnhub | FRED |
|---|---|---|---|
| `revenue` | `RevenueFromContractWithCustomerExcludingAssessedTax`, `Revenues`, `SalesRevenueNet` | | |
| `gross_profit` | `GrossProfit` | | |
| `operating_income` | `OperatingIncomeLoss` | | |
| `net_income` | `NetIncomeLoss` | | |
| `eps_diluted` | `EarningsPerShareDiluted` | | |
| `eps_reported`, `eps_estimate` | | `stock/earnings`: `actual`, `estimate` | |
| `dividend_per_share` | `CommonStockDividendsPerShareDeclared` | | |
| `operating_cash_flow` | `NetCashProvidedByUsedInOperatingActivities` | | |
| `capital_expenditure` | `PaymentsToAcquirePropertyPlantAndEquipment` | | |
| `total_assets` | `Assets` | | |
| `total_liabilities` | `Liabilities` | | |
| `stockholders_equity` | `StockholdersEquity` | | |
| `long_term_debt` | `LongTermDebtNoncurrent`, `LongTermDebt` | | |
| `cash` | `CashAndCashEquivalentsAtCarryingValue` | | |
| `shares_outstanding` | `dei:EntityCommonStockSharesOutstanding` | | |
| `close_price` | | `quote.c`, once the day is over | |
| `market_cap` | | `profile2.marketCapitalization`, in millions | |
| `indicator_value` | | | `observations.value` |

Where two sources have a value, the one with the lower `priority` number wins, see [duplicates](../duplicates.md).
