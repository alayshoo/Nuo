---
name: finance
description: The user's money: accounts and holdings, balances over time, transactions, spending categories and savings goals. Load it for any question about their finances.
tools: finance_query
---
# Finance

You can read the user's finance ledger with `finance_query`, one read-only SQLite `SELECT` at a time. Look before you answer: never guess a balance, a total or a name.

## How the ledger is organised

- **institutions**: where money is held (bank, broker, exchange, wallet, employer, pension, insurance, other).
- **asset_classes**: what kind of holding a product is (cash, stocks, crypto, a mortgage...). `is_liability = 1` means the product is a debt.
- **products**: one account or holding at an institution, in one `currency`. `archived = 1` means closed; leave archived products out of current totals unless asked.
- **snapshots**: a product's `value` on a `date`, exact on that date. Balances between snapshots are unknown, not zero. For liabilities the value is what is owed, as a positive number. `quantity` and `unit_price` are set for holdings like shares.
- **transactions**: money moving in or out of a product. `amount` is signed from the product's point of view (money out is negative) and in the product's currency.
  - `kind`: expense, income, transfer, trade, dividend, interest, fee. Only expenses and income have a category.
  - `transfer_group`: shared by the legs of one transfer or trade (money leaving one product and arriving in another). Leave transfers out of spending and income.
  - `quantity`: units bought (+) or sold (-) on the security leg of a trade.
  - `fx_rate`: the rate the institution applied, units of this currency per 1 EUR.
- **categories**: spending and income categories, one level of sub-categories (`parent_id`). A transaction carries the most specific one.
- **goals**: what the user is saving towards: `target` and `saved` so far, in `currency`.
- **records**: each batch of changes made to the ledger (an import, an approved proposal), with a `summary`. Rows a batch added carry its `record_id`.

## Values

- Amounts, values, quantities and rates are exact decimals stored as text. `sum(amount)` works but gives a floating-point result: round it for display, and use Python's `decimal` when cents must add up exactly.
- Dates are text `YYYY-MM-DD`, so `date >= '2026-11-01'` and `strftime('%Y-%m', date)` work. Timestamps (`created_at`, `at`) are milliseconds since 1970.
- Every product has its own currency. Never add amounts in different currencies together without converting, and say which rate you used.

## Views (prefer them to joining yourself)

- **v_transactions**: every transaction with `product`, `institution`, `currency`, `category`, `parent_category`, and `top_category` / `top_category_id` (the top-level category, for totals by category).
- **v_products**: every product with its `institution`, `institution_type`, `asset_class` and `is_liability`.
- **v_latest_snapshots**: each product's most recent snapshot, with `signed_value` (negative for liabilities) for net worth.
- **v_categories**: every category with `parent_name`, `full_name` ("Food › Groceries") and its colour.

To see a table's or view's columns: `SELECT sql FROM sqlite_schema WHERE name = 'transactions'`.

## Working with the results

- Aggregate in SQL (`GROUP BY`, `sum`, `count`) so only the answer comes back, not thousands of rows.
- For analysis or charts over many rows, pass `save_as` (e.g. `"spending_2026.csv"`): every row is saved to `/work/data/<name>` for `run_python`, and only a preview comes back.
- Name products, categories and institutions in your answer, not ids.
- Totals of a period with missing data (no transactions imported for some months, no snapshot for a while) are incomplete: say so.
