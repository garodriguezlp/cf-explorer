# cf-explorer

A terminal UI for Cloud Foundry. Filter every app across your orgs and spaces, then act on
the selected one with a slash command or a `Ctrl` shortcut.

![cf-explorer catalog with command suggestions](docs/cf-explorer-catalog.png)

## Run it

Distributed as a [JBang](https://www.jbang.dev/) script: nothing to build, and JBang fetches
dependencies (and a JDK, if needed). Java 17+.

```bash
# Linux / macOS, no install
curl -Ls https://sh.jbang.dev | bash -s - run cf-explorer@garodriguezlp/cf-explorer

# Windows PowerShell, no install
iex "& { $(iwr -useb https://ps.jbang.dev) } run cf-explorer@garodriguezlp/cf-explorer"

# JBang installed
jbang cf-explorer@garodriguezlp/cf-explorer --env prod

# As a command on your PATH (re-run with --force to update)
jbang app install cf-explorer@garodriguezlp/cf-explorer
cf-explorer --env prod

# From a clone (jbang.cmd on Windows)
./jbang cf-explorer
```

> The first remote run asks whether to trust the source; trust `https://github.com/garodriguezlp/`.

### No foundation? Use the mock

A WireMock server simulates UAA, the CF v3 API, and CF SSH (4 orgs, 7 spaces, 16 apps).
The defaults already point at it.

```bash
jbang mock-server@garodriguezlp/cf-explorer     # terminal 1  (or ./jbang mock-server)
jbang cf-explorer@garodriguezlp/cf-explorer     # terminal 2  (or ./jbang cf-explorer)
```

Mock: `http://localhost:9090`, login `admin` / `admin`, SSH on port `2222`.

## Features

Type to filter, `/` for commands, `Tab` to complete, `Esc` to go back, `Ctrl+C` to quit.

| Command | Key | What it does |
|---|---|---|
| `/env` | `Ctrl+L` | Search, add, edit, delete env vars; stage changes, then `/apply` |
| `/export` | `Ctrl+E` | Write `envs/<app>-<timestamp>.env` (Raw or Normalized names), optionally fetch `TRUSTSTORE` over SSH |
| `/keystore` | `Ctrl+K` | Decode the base64 JKS, save it with a `.password` sidecar, list certificates |
| `/truststore` | | Download the CA truststore over CF SSH, verify, inspect, optionally convert to JKS |
| `/logs` | | View recent logs (`5m` / `15m` / `30m` / `Full buffer`), or capture Log Cache logs (download cached / tail new) as NDJSON |
| `/open` | `Ctrl+O` | Open in Apps Manager |
| `/start` `/stop` `/restart` `/restage` | `Ctrl+U` `Ctrl+P` `Ctrl+T` `Ctrl+G` | Confirm, then run in the background |
| `/delete` | | Two-step confirmation (default No, then type `yes`) |
| `/refresh` | `Ctrl+R` | Reload from CF; keeps filter and selection |
| `/back` `/quit` | `Ctrl+B` `Ctrl+X` | Navigate / exit |

**Recent logs (`/logs` → View recent logs):** choose **Last 5 minutes** (default), **Last 15 minutes**, **Last 30 minutes**, or **Full buffer** (with a size warning). Entries are filtered client-side in UTC with multi-line stack traces kept intact, rendered in your local timezone inside a scrollable viewport (capped at the last 2,000 lines), and include a notice when the Log Cache buffer starts later than the requested window. For deeper history beyond the buffer, use Splunk or the CF web app (`/open`).

![Keystore inspection page](docs/cf-explorer-keystore.png)

Every wait shows feedback, and `Esc` cancels it. Late results are discarded.
Commands that apply to the selected app are listed in the command view; the rest is
best discovered by running it, or in the code.

## Configuration

**Zero config works against the mock.** For a real foundation, set the URLs and credentials.

| Option | Env var | Default |
|---|---|---|
| `--env` | | *(none)* profile name `[A-Za-z0-9_-]+` |
| `--cf-api-url` | `CF_API_URL[_<ENV>]` | `http://localhost:9090` |
| `--uaa-url` | `CF_UAA_URL[_<ENV>]` | `http://localhost:9090` |
| `--cf-web-url` | `CF_WEB_URL[_<ENV>]` | `http://localhost:9090` |
| `--cf-username` | `CF_USERNAME[_<ENV>]` | `admin` |
| `--cf-password` | `CF_PASSWORD[_<ENV>]` | `admin` |
| `--[no-]skip-ssl-validation` | `CF_SKIP_SSL_VALIDATION[_<ENV>]` | `false` (TLS verified) |
| `--[no-]debug` | `CF_DEBUG[_<ENV>]` | `false` |
| `--[no-]copy-to-clipboard` | | `true` |
| `--fresh` | | `false` (use the local cache for instant startup) |
| `--exclude-key` | | `TRUSTSTORE` (repeatable, left out of `.env` exports) |
| `--post-process` | | `SPRING_APPLICATION_JSON=JSON` (repeatable `KEY=PROCESSOR`) |
| `--keystore-var` | `KEYSTORE_VAR` | `KEYSTORE` |
| `--keystore-password-var` | `KEYSTORE_PASSWORD_VAR` | `KEYSTORE_PASSWORD` |

### Safe by default

- **TLS is verified.** Trust-all is opt-in via `--skip-ssl-validation`.
- **No secrets in logs.** Passwords, tokens, env values, and HTTP bodies are never logged
  or put in file names. `--debug` is the explicit exception and shows a warning banner.
- **Exported files are private.** Keystore passwords go to a sibling `.password` file
  (`rw-------` on POSIX); `/logs` output is owner-only.
- **Nothing is destructive without confirmation** (start, stop, restart, restage, delete, `/apply`).

### Profiles

Use `--env prod` to target several foundations. Each option resolves, first match wins:

1. Command-line flag
2. `CF_*_PROD` (system property, then env var)
3. `~/.cf-explorer.properties`
4. `CF_*` (system property, then env var)
5. Built-in default

```bash
export CF_API_URL_PROD=https://api.sys.prod.example.com
export CF_UAA_URL_PROD=https://login.sys.prod.example.com
export CF_WEB_URL_PROD=https://apps.sys.prod.example.com
export CF_USERNAME_PROD=me@example.com
export CF_PASSWORD_PROD='...'
cf-explorer --env prod
```

Or persist defaults in `~/.cf-explorer.properties` (option names without dashes;
override the path with `-Dpicocli.defaults.cf-explorer.path=...`):

```properties
cf-api-url=https://api.sys.example.com
uaa-url=https://login.sys.example.com
cf-web-url=https://apps.sys.example.com
```

### Where files go

Under `~/.cf-explorer/`, or `~/.cf-explorer/<env>/` with `--env`:

| Path | Contents |
|---|---|
| `cache/` | Catalog cache |
| `envs/` | `/export` `.env` files |
| `keystores/` | `.jks` and `.jks.password` |
| `certs/` | Downloaded truststore PEMs, optional converted JKS |
| `logs/apps/` | `/logs` captures (sensitive) |
| `logs/cf-explorer.log` | Diagnostic log |

## Upgrading

- Slash commands replace the old key bindings; `/export-env` is now `/export`.
- TLS is verified by default; use `--skip-ssl-validation` for self-signed foundations.
- Keystore file names no longer contain the password (see the `.password` sidecar).
- `jks/` split into `keystores/` and `certs/`; `cf-explorer.log` moved to `logs/`. Old files are left untouched.

## Development

Same sources for Maven and JBang. See [AGENTS.md](AGENTS.md) for conventions.

```bash
mvn verify      # unit, WireMock, alignment, and launch tests
mvn test        # faster, skips LaunchIT
```

Built with [TamboUI](https://tamboui.dev), [picocli](https://picocli.info),
[Jackson](https://github.com/FasterXML/jackson), and [JBang](https://www.jbang.dev/).
