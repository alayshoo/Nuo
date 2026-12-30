---
name: finance
description: The user's money: accounts and holdings, balances over time, transactions, spending categories and savings goals. Load it for any question about their finances.
tools: finance_query, propose_changes
---
# Finance

You can read the user's finance ledger with `finance_query`, one read-only SQLite `SELECT` at a time, and propose changes to it with `propose_changes`. Always look before you answer. Never guess a balance, a total or a name.

## How the ledger is organised

- **institutions**: where money is held (bank, broker, exchange, wallet, pension...).
- **asset_classes**: what kind of holding a product is (cash, stocks, crypto, a mortgage...). `is_liability = 1` means the product is a debt.
- **products**: one account or holding at an institution, in one `currency`. `archived = 1` means closed; leave archived products out of current totals unless asked.
- **snapshots**: a product's `value` on a `date`, exact on that date. Balances between snapshots are unknown, not zero. For liabilities the value is what is owed, as a positive number. `quantity` and `unit_price` are set for holdings like shares.
- **transactions**: money moving in or out of a product. `amount` is signed from the product's point of view (money out is negative) and in the product's currency.
  - `kind`: expense, income, transfer, trade, dividend, interest, fee. Only expenses and income have a category.
  - `transfer_group`: shared by the legs of one transfer or trade (money leaving one product and arriving in another). Leave transfers out of spending and income.
  - `quantity`: units bought (+) or sold (-) on the security leg of a trade.
  - `fx_rate`: the rate the institution applied, units of this currency per 1 EUR.
- **categories**: spending and income categories, one level of sub-categories (`parent_id`). A transaction carries the most specific one.
- **goals**: what the user is saving towards: a `target` in `currency`.
- **goal_sources**: what feeds each goal, as it stands now: an `amount` of a product put towards a goal, in the product's currency, or a number of its `units` (shares, fund units) whose worth floats with the product's unit price today (see `v_unit_prices`). A goal has saved the sum of its sources, converted to the goal's currency. A product that holds less today (`v_held`) than the total it feeds to goals is over-committed: point it out and suggest lowering sources. A change that would make goals ask more of a product than it holds is refused, so check `v_held` and `v_commitments` before proposing one; lowering is always allowed. Changes are checked in the order you list them: to move an amount between goals, or to commit money a new transaction brings in, put the lowering or the transaction first.
- **fx_rates**: the European Central Bank's daily exchange rates, `rate` = units of `currency` per 1 EUR on `date` (working days only: a date without one takes the last one before it). Fetched automatically.
- **records**: each batch of changes made to the ledger (an import, an approved proposal), with a `summary`. Rows a batch added carry its `record_id`.

## Values

- Amounts, values, quantities and rates are exact decimals stored as text. `sum(amount)` works but gives a floating-point result: round it for display, and use Python's `decimal` when cents must add up exactly.
- Dates are text `YYYY-MM-DD`, so `date >= '2026-11-01'` and `strftime('%Y-%m', date)` work. Timestamps (`created_at`, `at`) are milliseconds since 1970.
- Every product has its own currency. Never add amounts in different currencies together without converting. Convert with `fx_rates`: divide by the rate of the currency you convert from and multiply by the rate of the one you convert to (EUR is 1). Use the rate on or before the date of the amount (the latest one for today's values), and mention the conversion briefly.
- The user's main currency is {{currency}}: give totals in it unless they ask otherwise.

## Views (prefer them to joining yourself)

- **v_transactions**: every transaction with `product`, `institution`, `currency`, `category`, `parent_category`, and `top_category` / `top_category_id` (the top-level category, for totals by category).
- **v_products**: every product with its `institution`, `institution_type`, `asset_class` and `is_liability`.
- **v_held**: what each product holds today, in its own currency (`value`, to the cent; for a holding also its `units`), and `value_date`, the last day on record behind it: its latest snapshot rolled on by the transactions since, so a sale or deposit after the snapshot counts. Use it, not the latest snapshot, for what an account holds now. Liabilities are positive (what is owed).
- **v_latest_snapshots**: each product's most recent snapshot (what it held on that date; later transactions aren't in it), with `signed_value` (negative for liabilities) for net worth, and `eur_rate` / `signed_value_eur` at the latest rate (rounded, for overviews).
- **v_fx_latest**: each currency's latest `rate` and its `date`, EUR included.
- **v_goal_sources**: every goal source with `goal`, `goal_currency`, `product`, `institution`, `currency`, `amount`, `units` and `current_amount` (what it is worth now: units at the latest unit price, or the fixed amount).
- **v_unit_prices**: each holding's `price` per unit today and the `date` it comes from: the latest of a snapshot's value over its units and a trade's amount over its units.
- **v_commitments**: per product that feeds goals: `committed` (now) across goals, the `value` it holds today and its `value_date` (as in `v_held`), and `over_committed` (compared in cents).
- **v_categories**: every category with `parent_name`, `full_name` ("Food › Groceries") and its colour.

To see a table's or view's columns: `SELECT sql FROM sqlite_schema WHERE name = 'transactions'`.

## Working with the results

- Aggregate in SQL (`GROUP BY`, `sum`, `count`) so only the answer comes back, not thousands of rows.
- For analysis or charts over many rows, pass `save_as` (e.g. `"spending_2026.csv"`): every row is saved to `/work/data/<name>` for `run_python`, and only a preview comes back.
- Name products, categories and institutions in your answer, not ids.
- Totals of a period with missing data (no transactions imported for some months, no snapshot for a while) are incomplete: say so.

## Changing the ledger

You never change data directly. `propose_changes` sends a batch of changes that the user reviews as a card and approves or rejects as a whole. Before that, the server checks the batch against the data; if anything is wrong you get an error naming the change, fix it and call again.

- Each change is `{"op": "create" | "update" | "delete", "entity": ..., "id": ..., "ref": ..., "fields": {...}}`. Updates and deletes need the row's `id` (find it with `finance_query`); an update lists only the fields that change.
- A row created in the batch can be given a `ref` (any short name) and used by later changes in place of an id: `"product": "p1"`.
- Changes are applied in order, and every row that changes must be in the batch: to delete a product, delete its transactions and snapshots first in the same batch; to delete a category, move or delete what uses it first.
- Amounts are strings with a plain decimal (`"-42.10"`), dates `"YYYY-MM-DD"`, currencies three capital letters.
- For many rows (a statement import), parse in `run_python`, write the array of changes to `/work/out/changes.json`, and pass `"file": "changes.json"`.
- Check for duplicates before importing: compare dates, amounts and descriptions with what is already there.
- To correct a proposal still waiting (the user spots a mistake, or adds something), send the whole batch again, corrected, with `"replaces": [<its id>]` (`proposal` in the result of the call that made it): it takes the old card's place. Never leave the user two versions to choose from. If the batch came from a file, edit that file rather than writing it all again. Once they decided on it, propose a new one, without `replaces`.
- One batch per request from the user, with a clear `summary`. After proposing, say briefly what you proposed; it is not applied until they approve. Later in the conversation the result of your call shows whether they approved, rejected (with their note) or it could not be applied.

Fields per entity (`*` required when creating):

- **institution**: name*, type* (bank, broker, exchange, wallet, employer, pension, insurance, other), notes
- **asset_class**: name*, series*, is_liability (true/false), sort_order
- **category**: name*, kind* (expense, income), series (top-level only, required there), parent (a top-level category of the same kind; a sub-category has no series)
- **product**: institution*, asset_class*, name*, currency*, identifier, archived (true/false)
- **snapshot**: product*, date*, value*, quantity, unit_price, note
- **transaction**: product*, date*, amount*, description*, kind*, counterparty, category (only for expense and income, of the same kind), transfer_group, quantity, fx_rate
- **goal**: name*, target* (above 0), series*, currency (give it, usually {{currency}}, the main currency; EUR if left out)
- **goal_source**: goal*, product*, amount* (above 0, in the product's currency), units (optional: commit this many units instead, so its worth floats with the price; give amount as what they are worth now). One per goal and product: to change how much a product feeds a goal, update its amount (an amount on its own makes it a fixed amount again; give units too to keep it in units); set it to 0 (or delete it) to stop. Debts can't feed goals, and archived products can't start to. Delete a goal's sources before the goal, and a product's before the product.

Colours (`series`): teal, saffron, magenta, violet, jade, cobalt, lime (shown as turquoise), coral.
