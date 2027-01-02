# Expenses

Single-module Android app: Kotlin, Compose, Room 3, no DI framework or navigation library.

- `data/`: `Repo` is the only way to read or write the ledger, and holds the validation rules. The UI and the MCP
  tools both go through it, so put new rules there. `Book` is an immutable snapshot of accounts, categories and rates.
- `data/Statement.kt`: decides what each row of a bank statement is. `BankLine` records imported rows; payees are learned from it.
  A transaction holds the bank's id for it (`externalRef`, unique per account, one for each side of a transfer); a line holds the `ImportBatch`
  and the `Snapshot`s that undo it. A new `Txn` field that an import can change must be added to `Snapshot`.
- `data/Reimbursements.kt`: the only definition of spending (gross, reimbursed, net). `Offset` links money back to expenses; it counts
  on the expense's date.
- `data/Ledger.kt`: the only definition of a balance on a date: by the bank's dates, without what is pending. `Checkpoint` is what the bank said;
  whether it matches is always worked out, never stored. An opening balance is the one at the start of `openingDate`.
- `data/Rules.kt`: the only place that decides what a `Rule` matches and changes, for imports and for past transactions alike.
  `Txn.autoCategory` is true only for a category the app worked out; anything a person or an AI client chose is false, and no rule may change it.
- `Txn.fee` (transfers only) is part of `amount`, so it never changes the balance of the source account; only the fee is spending, in the transfer's
  `categoryId`. `Split`s are the parts of an expense in the currency of the purchase and always add up to `Txn.paid`; `Repo` keeps them so when an
  amount changes. Anything that totals by category or person must use those of `Spending`, not of its `txn`.
- `data/Trips.kt`: what a trip costs. `Trip` is a tag; its dates only decide the default for new entries.
- `data/Recurring.kt`: finds subscriptions and price changes. They and `CardBill` (in `Ledger.kt`) are always worked out, never stored; `Prefs` only
  holds what was dismissed or notified.
- `Person` and `Card`: a null `personId` is the user ("Me"). A card only points to an account and has no balance; `Txn` keeps its own person,
  so changing a card's holder doesn't change the past. Store at most the last four digits, and never repeat a card number in an error.
- `backup/`: `BackupFile` is the zip, `Staged` checks and upgrades one in a copy of its own, `Place`s keep them, `Backups` ties them together. A backup copies
  the whole database, so it needs no list of tables. Only `Backups.restore` replaces data: after a safety copy, in one transaction.
- `mcp/`: `HttpServer` (loopback HTTP) → `McpHandler` (protocol) → `Tools` (what the AI can do); `McpService` hosts them.
- `ui/`: `Entry` is the state of the add/edit form.

Conventions:

- Amounts are `Long` minor units, always positive; `Txn.kind` gives the direction. Use `Money` to convert, never `Double`.
- Validation failures are `IllegalArgumentException` with a message fit for both the user and an AI client.
- Changing an entity needs a version bump in `ExpenseDb` and a migration: there is real data on a phone.
- Every change to what is stored must survive a backup. New tables and columns go into `fillEverything` in the tests; new settings into `Setting`, which
  says whether backups hold them; anything stored elsewhere (files, another database) has to be added to the backup itself. For a new database version or
  `BackupFile.FORMAT`, run `./gradlew testDebugUnitTest --tests '*BackupTest' -PrecordBackup` and commit the new file in `src/test/resources/backups`.
  Never replace or delete an older one: they prove that old backups still restore. If one stops doing so, fix the migration or `Staged`, not the file.
- Opening the app and saving must stay instant. Don't put work before the first frame or block saving on the network.
- The repository is public: never commit real statements or anything taken from them, tests included.
- `docs/` is the public website with the privacy policy. If the app starts to store, send or ask for something new, update the policy and its date.
- A push to `main` publishes a release that installs on the phone, so only finished work belongs there.

Commands:

- `./gradlew testDebugUnitTest` runs everything on the JVM (Robolectric); `-Pscreenshots` also writes `app/build/screenshots`.
- `./gradlew testDebugUnitTest --tests '*McpTest.serve' -Pserve=60` keeps a server with sample data on port 8765 for
  60 seconds, with its token in `app/build/mcp-token`, to try a real MCP client.
