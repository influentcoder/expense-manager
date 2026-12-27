# Expenses

A personal expense manager for Android. It opens on a keypad: type an amount, tap a category, saved.
Everything stays on the phone, and an AI assistant on the same phone can work with it over MCP.

- Accounts in any currency, with transfers between them and totals in a home currency
- Purchases in a foreign currency, converted at the day's rate or at the amount you were actually charged
- Categories with one level of sub-categories, all editable
- Monthly breakdown by category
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
| `save_account`, `save_category` | Create, rename, archive |
| `query` | Read-only SQL for anything else |

The server listens on 127.0.0.1 only and requires the token, so neither the network nor other apps can use it.
While it is on, Android requires the app to show a notification. If the app and the terminal are in different
Android profiles (say, a work profile), Android 17 blocks the connection.

## Data

The ledger is a SQLite database in the app's private storage, included in Android's own backup if you have that
turned on. The only network request the app makes is for exchange rates, from [frankfurter.dev](https://frankfurter.dev);
it contains nothing about you.

## Building

Needs JDK 17+ and the Android SDK (platform 37.1, build tools 37).

```
./gradlew assembleRelease     # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest   # add -Pscreenshots for PNGs of each screen in app/build/screenshots
```

Android only installs an update signed with the same key as the installed app. Put the key in `release.jks` and
describe it in `keystore.properties` (neither is committed):

```
storeFile=release.jks
storePassword=...
keyAlias=expenses
keyPassword=...
```

Without them, the release build is signed with the machine's debug key.
