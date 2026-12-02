# cf-explorer

An interactive terminal browser for Cloud Foundry. Filter every application across
your organizations and spaces, start, stop, restart, or restage apps in the
background, interactively inspect and edit an app's environment variables, export an
app's environment to a `.env` file, decode and inspect its JKS keystore, download and
inspect its container CA truststore over CF SSH, capture its Log Cache logs, or
open it in Apps Manager, all from one command-driven screen.

![cf-explorer catalog with command suggestions](docs/cf-explorer-catalog.png)

## Quick start

cf-explorer is distributed as a [JBang](https://www.jbang.dev/) script. JBang
downloads the dependencies (and a JDK, if needed) on first run; there is nothing to
build or install.

**Zero install, Linux and macOS:**

```bash
curl -Ls https://sh.jbang.dev | bash -s - run cf-explorer@garodriguezlp/cf-explorer
```

**Zero install, Windows PowerShell:**

```powershell
iex "& { $(iwr -useb https://ps.jbang.dev) } run cf-explorer@garodriguezlp/cf-explorer"
```

**With JBang installed:**

```bash
jbang cf-explorer@garodriguezlp/cf-explorer --env prod
```

**Install it as a command on your `PATH`:**

```bash
jbang app install cf-explorer@garodriguezlp/cf-explorer
cf-explorer --env prod
```

Run `jbang app install --force cf-explorer@garodriguezlp/cf-explorer` later to pick
up a new version.

**From a clone**, the bundled wrapper needs no JBang installation (use `jbang.cmd` on
Windows):

```bash
./jbang cf-explorer
```

Java 17 or newer is required; JBang provisions it automatically when none is found.
On the first remote run JBang asks whether to trust the source; trusting
`https://github.com/garodriguezlp/` covers future runs and updates.

## Try it without a foundation

The repository ships a WireMock server that simulates UAA and the Cloud Foundry v3
API with four organizations, seven spaces, and sixteen applications. The default
connection settings point at it.

```bash
# Terminal 1
jbang mock-server@garodriguezlp/cf-explorer     # or ./jbang mock-server

# Terminal 2
jbang cf-explorer@garodriguezlp/cf-explorer     # or ./jbang cf-explorer
```

The mock listens on `http://localhost:9090` (accepting `admin` / `admin`) and embeds a
mock CF SSH proxy on port `2222` (`--ssh-port`) serving the JDK CA bundle at
`/etc/ssl/certs/ca-certificates.crt`, so `/truststore` and `/export` truststore downloads
work out of the box.

## Using the shell

The catalog loads when cf-explorer starts. Type to filter it; press `/` to run a
command against the selected app, or press its `Ctrl` shortcut from anywhere. The
command view lists each command's shortcut.

| Command | Shortcut | Available when | What it does |
|---|---|---|---|
| `/env` | `Ctrl+L` | An app is selected | Opens the interactive environment editor to fuzzy-search keys and values, add, update, or delete variables |
| `/export` | `Ctrl+E` | An app is selected | Lets you choose **Raw** (keep original names) or **Normalized** (convert invalid shell names to Spring-style env vars), optionally downloads the app's `TRUSTSTORE` over SSH and writes its local path into the file, writes `envs/<app>-<timestamp>.env`, and copies the path to the clipboard |
| `/keystore` | `Ctrl+K` | An app is selected | Decodes the base64 JKS and password variables, writes `keystores/<app>-<timestamp>.jks` and its `.jks.password` sidecar, copies the JKS path, and lists each certificate's subject, issuer, and validity |
| `/truststore` | | An app is selected | Checks CF SSH access and the app's `TRUSTSTORE` environment variable (prompting for a remote path if absent or invalid), downloads and SHA-256 verifies it over CF SSH into `certs/<app>-<timestamp>-<basename>`, copies the PEM path, optionally converts it to a password-protected `.jks` with a `.jks.password` sidecar, and inspects each X.509 certificate |
| `/logs` | | An app is selected | Captures the app's Log Cache logs without starting or stopping it: **Download cached logs** (default) or **Tail new logs**, writes UTF-8 NDJSON under `logs/apps/`, and copies the final path to the clipboard |
| `/open` | `Ctrl+O` | An app is selected | Opens the app in Apps Manager; prints the URL if no browser is available |
| `/start` | `Ctrl+U` | Selected app is not `STARTED` | Prompts for confirmation, starts the app in the background, and updates the catalog and cache |
| `/stop` | `Ctrl+P` | Selected app is not `STOPPED` | Prompts for confirmation, stops the app in the background, and updates the catalog and cache |
| `/restart` | `Ctrl+T` | An app is selected | Prompts for confirmation, restarts the app in the background, and updates the catalog and cache |
| `/restage` | `Ctrl+G` | An app is selected | Prompts for confirmation, stages a new build from the latest ready package, assigns the droplet, and restarts the app in the background |
| `/delete` | | On the catalog with an app selected | Deletes the app in two steps: a red inline prompt that defaults to No (`Enter` cancels, only `y` continues), then a dedicated danger page showing the app, org, space, and profile where you must type `yes` and press `Enter`. Runs in the background and removes the app from the catalog and cache |
| `/new` | `Ctrl+N` | Inside `/env` | Prompts for `KEY=VALUE` (or `Key` then `Value`), confirms, and stages a new variable |
| `/set` | `Enter` | Inside `/env` with a variable selected | Pre-fills the current value for in-place editing, confirms, and stages an update |
| `/delete` | | Inside `/env` with a variable selected | Confirms and stages deletion of the selected variable |
| `/undo` | | Inside `/env` on a staged variable | Reverts the staged change on the selected variable |
| `/apply` | `Ctrl+Y` | Inside `/env` with staged changes | Confirms all staged changes, patches Cloud Foundry atomically, and offers an inline `/restart` |
| `/refresh` | `Ctrl+R` | On the catalog | Reloads from Cloud Foundry, keeps the filter and selection, and updates the cache only on success |
| `/back` | `Ctrl+B` | On any opened page | Returns to the previous page (asks to confirm if `/env` has unapplied changes) |
| `/quit` | `Ctrl+X` | Always | Exits |

Shortcuts work while typing in the filter or the command view and leave the typed
text untouched. Every command name is a single word.

| Key | Action |
|---|---|
| Any text | Filters the catalog. Whitespace-separated tokens must all match the app name, state, org, space, GUID, or created/updated date (case-insensitive) |
| `Up` / `Down` | Moves the selection, or the highlighted suggestion while typing a command |
| `Left` / `Right`, `Home` / `End`, `Backspace` / `Delete` | Edit the filter or command |
| `/` | Starts a command without losing the filter |
| `Tab` | Completes the highlighted command |
| `Enter` | Runs the exact command, or the highlighted suggestion |
| `Esc` | Cancels the command, cancels a running load, returns from a page, or clears the filter |
| `Ctrl+C` | Quits immediately |

### Waiting and cancelling

Every wait shows an animation, so a slow foundation never looks like a hung
terminal:

- **Catalog loading** shows a checklist for sign-in, organizations, spaces, and apps
  (with `x of y` counts from the API), a progress gauge, and the elapsed time.
- **`/export`, `/keystore`, and `/truststore`** show an animated working page with the elapsed time,
  plus a reassurance line after 10 seconds.
- **`/start`, `/stop`, `/restart`, and `/restage`** ask for inline confirmation
  (`Enter`/`y` to confirm, `Esc`/`n` to cancel) showing the target organization,
  space, and profile, then run in the background so you can keep filtering and
  working. The app's row (`STARTING`, `STOPPING`, `RESTARTING`, `STAGING 1/4`…`4/4`)
  and the `Apps` panel header animate until completion, when a `✓` / `✗` status
  notification appears and the local cache updates.
- **`/delete`** never runs on a single keypress. Step 1 is a red `Danger` prompt
  whose default is No (`Enter`, `Esc`, or `n` cancel; only `y` continues). Step 2
  opens a dedicated page listing the app, organization, space, profile, state, and
  GUID, plus what Cloud Foundry will remove; deletion starts only after you type
  `yes` and press `Enter` (`Esc` backs out). The row shows `DELETING` until Cloud
  Foundry's deletion job finishes, then the app leaves the catalog and the cache.
- **`/refresh`** keeps the catalog usable. The title and status line show a spinner
  and progress until the new catalog arrives.
- **`/open`** shows a spinner in the status line until the browser launches.

Wait states stay up for at least 350 ms, so fast responses don't flicker. `Esc`
cancels any wait: the initial load (run `/refresh` to retry), a refresh (the current
catalog stays; if a filter is set, the first `Esc` clears it), or an export or
keystore page (returns to the catalog). Results that arrive after you cancel are
discarded.

Exported `.env` files contain every variable sorted by written name, single-quoted and
ready to `source`. `/export` opens a mode chooser (`Up`/`Down` + `Enter`, or `r` / `n`;
`Esc` cancels): **Raw** preserves Cloud Foundry variable names unchanged, while
**Normalized** leaves valid shell identifiers alone and converts invalid names to
Spring-style environment names (for example, `my.app-url` to `MY_APPURL`). Collisions
are detected before writing—conflicting keys are kept unchanged and reported instead of
overwriting or dropping variables. `TRUSTSTORE` is excluded and `SPRING_APPLICATION_JSON`
is flattened to a single line by default (matched against original keys); see
`--exclude-key` and `--post-process`.

When an app defines a `TRUSTSTORE` environment variable (matched case-insensitively)
holding a valid absolute container path, `/export` offers to download that CA truststore
over Cloud Foundry SSH into `certs/` and write `TRUSTSTORE='<absolute local path>'` into the
exported `.env` file (without JKS conversion). Declining or an SSH failure never fails the
export—the `.env` file is written without `TRUSTSTORE` and the result page notes what happened.

![Keystore inspection page](docs/cf-explorer-keystore.png)

### Capturing app logs (`/logs`)

`/logs` captures an app's Log Cache logs without starting or stopping the app. It
pins the selected app's GUID and profile when it starts, so a redeployment never
silently retargets the capture to another app.

After loading the cache metadata with visible feedback, `/logs` offers two
actions (`Up`/`Down` + `Enter`):

- **Download cached logs** (default) requests all currently retrievable logs up to
  a fixed cutoff: the end time is fixed when you choose the action and the read
  covers everything cached before it, so logs arriving mid-download don't move the
  goalposts.
- **Tail new logs** captures only logs produced after you choose it. It never
  fetches prior history: starting from selection time, it polls every two seconds
  and writes new records until you stop it with `Enter`, `Esc`, `/back`,
  navigating away, or quitting. Stopping flushes and closes the output, keeps
  every record already written, and shows the file path and status.

While capturing, the page shows the elapsed time, records and bytes written, the
destination, and the last successful poll; the result shows the actual captured
range, the record count, the path, and any coverage warning. If you leave the
page before it finishes closing, its completion notice appears below the shell
status without interrupting the next command.

Log Cache is an in-memory cache shared with metrics: it can evict entries or
receive late records while a download runs, so `/logs` never promises a snapshot,
a fixed retention window, or all historical logs. Success means **Downloaded
available cached logs**, and tail delivery is best-effort rather than
exactly-once. The metadata shown before you choose (app, org, space, profile,
advertised oldest/newest timestamps and span, and envelope count) is advisory and
can change at any time: the count covers **logs + metrics**, not an exact log
count or size, and older logs may already be gone. Unknown or failed metadata
never disables either action, and a missing entry is unavailable metadata rather
than proof that a read will be empty. If the advertised oldest timestamp advances
during a download, the result warns of possible eviction gaps. If too many
records have the same nanosecond to retrieve them in one read, capture stops
and warns of possible truncation rather than skipping the timestamp.
A Log Cache `404` can mean missing logs or insufficient authorization rather
than empty history.
cf-explorer uses only the Log Cache endpoint advertised by the configured Cloud
Controller; if no valid endpoint is advertised, Log Cache is unavailable.
Access reuses your UAA sign-in (app-scoped access is checked through Cloud
Controller); `logs.admin` and `doppler.firehose` are admin-level scopes.

Each capture writes sensitive UTF-8 NDJSON under `logs/apps/` in your profile
directory:

`logs/apps/<safe-app>-<guid>-<UTC yyyyMMddHHmmssSSS>-<cached|tail>.log`

Each line is one JSON object per log envelope (`timestamp`, `source_id`,
`instance_id`, `tags`, optional `deprecated_tags`, the log `type`, and the
decoded UTF-8 `message`). Files are created exclusively via a `.part` file that
is renamed to the final path on a successful download or a normal tail stop.
If a capture that has written data is cancelled or fails, its partial file is
never labeled complete. App logs use owner-only POSIX modes or a restricted
Windows ACL. If private access cannot be verified, no log data is written.
Zero records is reported as no data rather than as a successful empty export.
When copy-to-clipboard is enabled, only the final absolute file path is copied.
Clipboard failure or timeout never invalidates a successful capture. Log payloads
don't appear in the TUI, status line, clipboard, file names, or normal
diagnostics. The diagnostic log stays separate in `logs/cf-explorer.log`;
explicitly enabling `--debug` can log raw HTTP responses, including sensitive
log data, and displays the persistent warning banner.

## Configuration

Every option can be passed as a flag or an environment variable.

| Option | Environment variable | Default | Description |
|---|---|---|---|
| `--env` | | | Profile name (`[A-Za-z0-9_-]+`). Reads `CF_*_<ENV>` variables first and stores files under `~/.cf-explorer/<env>/` |
| `--cf-api-url` | `CF_API_URL[_<ENV>]` | `http://localhost:9090` | Cloud Foundry API URL |
| `--uaa-url` | `CF_UAA_URL[_<ENV>]` | `http://localhost:9090` | UAA URL |
| `--cf-username` | `CF_USERNAME[_<ENV>]` | `admin` | Username |
| `--cf-password` | `CF_PASSWORD[_<ENV>]` | `admin` | Password |
| `--cf-web-url` | `CF_WEB_URL[_<ENV>]` | `http://localhost:9090` | Apps Manager URL used by `/open` |
| `--[no-]skip-ssl-validation` | `CF_SKIP_SSL_VALIDATION[_<ENV>]` | `false` | Trust any TLS certificate and host name, for foundations with self-signed certificates |
| `--fresh` | | `false` | Ignore the local cache on startup |
| `--exclude-key` | | `TRUSTSTORE` | Variable to leave out of `.env` exports (exact match, repeatable) |
| `--post-process` | | `SPRING_APPLICATION_JSON=JSON` | `KEY=PROCESSOR` to apply to a variable on export (repeatable) |
| `--keystore-var` | `KEYSTORE_VAR` | `KEYSTORE` | Variable holding the base64-encoded JKS |
| `--keystore-password-var` | `KEYSTORE_PASSWORD_VAR` | `KEYSTORE_PASSWORD` | Variable holding the base64-encoded keystore password |
| `--[no-]copy-to-clipboard` | | `true` | Copy exported file paths to the clipboard (for `/logs`, only the final absolute path) |
| `--[no-]debug` | `CF_DEBUG[_<ENV>]` | `false` | Log full HTTP requests, responses, and exception details to `logs/cf-explorer.log` (displays a warning banner in the UI because sensitive data may be logged) |

### Profiles

Profiles let one machine target several foundations. With `--env prod`, each
connection option resolves in this order:

1. The command-line flag
2. `CF_*_PROD` as a Java system property, then as an environment variable
3. `~/.cf-explorer.properties`
4. `CF_*` as a Java system property, then as an environment variable
5. The built-in default

```bash
export CF_API_URL_PROD=https://api.sys.prod.example.com
export CF_UAA_URL_PROD=https://login.sys.prod.example.com
export CF_WEB_URL_PROD=https://apps.sys.prod.example.com
export CF_USERNAME_PROD=me@example.com
export CF_PASSWORD_PROD='...'
cf-explorer --env prod
```

### Properties file

Defaults for any option can be stored in `~/.cf-explorer.properties`, keyed by the
option name without leading dashes. Set the `picocli.defaults.cf-explorer.path`
system property to use a different file.

```properties
cf-api-url=https://api.sys.example.com
uaa-url=https://login.sys.example.com
cf-web-url=https://apps.sys.example.com
```

### Local files

Everything cf-explorer writes lives under `~/.cf-explorer/`, or
`~/.cf-explorer/<env>/` with `--env`:

| Path | Contents |
|---|---|
| `cache/` | `organizations.json`, `spaces.json`, `apps.json`, used for instant startup |
| `envs/` | Exported `<app>-<yyyyMMdd-HHmmss>.env` (Raw) and `<app>-<yyyyMMdd-HHmmss>-normalized.env` (Normalized) files |
| `keystores/` | Exported `<app>-<yyyyMMdd-HHmmss>.jks` keystores and `<app>-<yyyyMMdd-HHmmss>.jks.password` sidecars |
| `certs/` | Downloaded `<app>-<yyyyMMdd-HHmmss>-<basename>` CA truststore PEM bundles and optional converted `.jks` / `.jks.password` files |
| `logs/apps/` | Captured `<safe-app>-<guid>-<UTC yyyyMMddHHmmssSSS>-<cached\|tail>.log` UTF-8 NDJSON app logs from `/logs` (sensitive; owner-only permissions where supported) |
| `logs/cf-explorer.log` | Single-line session events, warnings, and failure stack traces (no secrets or HTTP bodies unless `--debug` is enabled) |

## Upgrading from the previous version

The catalog, cache format, profiles, and `.env` format are unchanged. Behavior that
changed:

- **Slash commands replace key bindings.** `Enter`, `Ctrl+O`, `Ctrl+K`, `Ctrl+F`, and
  `q` became `/export`, `/open`, `/keystore`, `/refresh`, and `/quit`, so every
  printable key, including `q`, now edits the filter. `Ctrl` shortcuts are back for
  every command (see [Using the shell](#using-the-shell)); `Ctrl+F` is now `Ctrl+R`
  (`/refresh`).
- **`/export-env` is now `/export`.** Every command is a single word, and the old
  name has no alias.
- **TLS is verified by default.** The previous version trusted every certificate. Pass
  `--skip-ssl-validation` (or set `CF_SKIP_SSL_VALIDATION_<ENV>=true`) for
  foundations with self-signed certificates.
- **Keystore file names no longer contain the password.** Files are written as
  `<app>-<timestamp>.jks` instead of `<app>-pass_<password>-<timestamp>.jks`, with the
  decoded password saved in a sibling `<app>-<timestamp>.jks.password` sidecar (`rw-------`
  on POSIX).
- **Profile directories were reorganized.** Keystores moved from `jks/` to `keystores/`,
  downloaded CA truststores (and optional converted JKS bundles) moved from `jks/` to
  `certs/`, and logs moved from `cf-explorer.log` to `logs/cf-explorer.log`. Existing
  files in `jks/` and the old `cf-explorer.log` are left untouched (no automatic
  migration or cleanup).
- **Refresh is non-destructive.** A failed `/refresh` keeps the current catalog on
  screen and the cache on disk.
- **The filter matches more fields**, including GUIDs and dates, and highlights the
  matches.
- **Clipboard failures are reported separately**, so a successful export is never
  shown as an error.

## Development

The same sources build with Maven and run with JBang. `CfExplorer.java` declares the
JBang dependencies (`//DEPS`) and every other source file (`//SOURCES`); the build
fails if they drift from `pom.xml` or the source tree.

```bash
mvn verify                 # unit, WireMock, alignment, and launch tests
java -jar target/cf-explorer.jar
mvn -q compile exec:java
./jbang src/main/java/cf/explorer/CfExplorer.java
```

`mvn verify` also starts the TUI through the jar, `exec:java`, the script, the local
catalog alias, and a catalog served over HTTP with an empty JBang cache, so the
published `cf-explorer@garodriguezlp/cf-explorer` path is covered before it ships.

### Source layout

| Package | Responsibility |
|---|---|
| `cf.explorer` | Entry point and CLI (`CfExplorer`), wiring (`ExplorerScreen`), and commands (`ExplorerCommands`) |
| `cf.explorer.config` | Resolved configuration and export post-processors |
| `cf.explorer.catalog` | Catalog model, UAA and CF v3 client, profile cache |
| `cf.explorer.env` | Environment variable draft staging, fuzzy search, and `PATCH` service |
| `cf.explorer.export` | `.env` formatting and export |
| `cf.explorer.keystore` | JKS decoding, file writing, and certificate inspection |
| `cf.explorer.truststore` | Cloud Foundry SSH client, host-key verification, CA truststore download, PEM certificate inspection, and JKS conversion |
| `cf.explorer.lifecycle` | App `start`, `stop`, `restart`, and multi-step `restage` orchestration |
| `cf.explorer.browser` | Apps Manager URLs and browser launch |
| `cf.explorer.io` | Clipboard, password sidecar files, and log setup |
| `cf.explorer.model` | UI-independent shell state, commands, and page contract |
| `cf.explorer.ui` | [TamboUI](https://tamboui.dev) pages and the shell layout |

Network, file, clipboard, and browser work runs on a background worker; results are
applied on the render thread and discarded if you have already navigated away.

See [AGENTS.md](AGENTS.md) for contribution conventions.

Built with [TamboUI](https://tamboui.dev), [picocli](https://picocli.info),
[Jackson](https://github.com/FasterXML/jackson), and [JBang](https://www.jbang.dev/).
