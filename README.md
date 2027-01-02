# Expenses

A personal expense manager for Android. It opens on a keypad: type an amount, tap a category, saved.
Everything stays on the phone, and an AI assistant on the same phone can work with it over MCP.

- Accounts in any currency, with transfers between them and totals in a home currency
- Purchases in a foreign currency, converted at the day's rate or at the amount you were actually charged
- Payees that remember their usual category
- Money back for shared or refunded expenses, which lowers spending instead of counting as income, and a list of what is still owed
- People, and cards that share an account, to see who spent what on one credit card bill
- Rules that clean up and categorise what is imported, offered when you correct a transaction
- Balance checks against the bank, showing what happened since an account last matched
- Bank statements matched with what you entered, through an AI assistant
- Credit cards with a statement and due day: what is owed, what the last statement billed and what is left to pay
- Transfer fees as part of the transfer, counted as spending
- Expenses split across categories or people
- Trips that total a holiday across categories and currencies
- Subscriptions detected from what you paid, with an alert when a price changes
- Categories with one level of sub-categories, all editable
- Monthly breakdown by category
- Daily backups to Google Drive or a folder, each one checked, with a preview before anything is restored
- "Add expense" Quick Settings tile

## AI access

1. In the app: **Settings → MCP server**, switch it on, then **Copy Claude Code setup command**.
2. Paste it once in the terminal where Claude Code runs on the phone (Termux, or a Linux distribution inside it):

   ```
   claude mcp add --transport http --scope user expenses http://127.0.0.1:8765/mcp --header "Authorization: Bearer <token>"
   ```

Any other MCP client that speaks Streamable HTTP works too, with the same URL and token.

| Tool | |
| - | - |
| `get_overview` | Accounts, balances, categories, this month's totals |
| `list_transactions`, `summarize` | Search and total up |
| `add_transactions`, `update_transactions`, `delete_transactions` | One or many, all or nothing |
| `import_statement` | Dry run, then import or reconcile a bank statement; repeating it adds nothing |
| `get_balance`, `record_checkpoint` | Balance on a date, and how it compares with the bank |
| `list_rules`, `save_rule`, `delete_rule` | Rules for imported rows, with a preview of the past transactions they change |
| `list_trips`, `save_trip`, `delete_trip` | What each holiday cost |
| `list_recurring` | Subscriptions, when they are next due, and price changes |
| `list_imports`, `undo_import` | See past imports and take one back as a whole |
| `list_payees`, `rename_payee` | Look up, rename and merge |
| `save_account`, `save_category`, `save_person`, `save_card` | Create, rename, archive |
| `create_backup`, `list_backups`, `check_backup` | Back up now, and see whether a backup can be restored |
| `prepare_restore` | Gets a backup ready; you confirm it in the app |
| `query` | Read-only SQL for anything else |

To import a statement, give the assistant the PDF or CSV ("import ~/storage/downloads/statement.pdf into DBS"). It reads
the file; the app does the matching and shows a preview before anything is saved. Money moved between two of your own
accounts becomes a transfer, which counts as neither spending nor income, even though it is on both statements.
Importing the same statement again adds nothing, and a whole import can be undone in Settings → Statement imports. In Termux, `termux-setup-storage` gives access to Downloads and
`pkg install poppler` helps with PDFs.

The server listens on 127.0.0.1 only and requires the token, so neither the network nor other apps can use it.
While it is on, Android requires the app to show a notification. If the app and the terminal are in different
Android profiles (say, a work profile), Android 17 blocks the connection.

## Data

The ledger is a SQLite database in the app's private storage, included in Android's own backup if you have that
turned on. Unless you switch on Google Drive backups, the only network request the app makes is for exchange rates, from
[frankfurter.dev](https://frankfurter.dev); it contains nothing about you.

### Backups

**Settings → Backup** saves everything once a day to Google Drive, to a folder of your choice, or both; **Save a copy to…** puts a
single backup anywhere else. Days without changes are skipped. Backups are kept for a year and at least the last three, and only
those made by the same phone are ever removed. The app notifies you after three days without a successful one, or if a backup has far
fewer transactions than the one before.

A backup is a zip with the SQLite database, the settings and a description with checksums; the AI access token isn't in it. It has no
password. Backups of older versions of the app can always be restored in newer ones. Restoring replaces everything, after showing what
would change and saving a copy of what is there now, and can be undone.

Google Drive works only in a build signed with the key that is registered in the Google Cloud project. Others can use a folder.

## Building

Needs JDK 17+ and the Android SDK (platform 37.1, build tools 37).

```
./gradlew assembleRelease     # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest   # add -Pscreenshots for PNGs of each screen in app/build/screenshots
```

## Website

`docs/` is [expenses.influentcoder.com](https://expenses.influentcoder.com), served by GitHub Pages from `main`. Google's approval of the Drive
backup depends on its home page and [privacy policy](docs/privacy/index.html).

## Releasing

The [Release](.github/workflows/release.yml) workflow tests, signs and publishes an APK to GitHub Releases on every
push to `main`, or when started by hand under Actions. [Obtainium](https://github.com/ImranR98/Obtainium) on the phone,
pointed at this repository, installs updates from there.

Android only installs an update signed with the same key as the installed app. The key is kept in two repository
secrets: `KEYSTORE_BASE64`, the key store as base64 (`base64 -w0 release.jks`), and `KEYSTORE_PASSWORD`.

To sign a local build with it, put the key store in `release.jks` and describe it in `keystore.properties`
(`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; neither file is committed). Without them, local release
builds are signed with the machine's debug key and won't install over a published one.
