# cf-explorer

A terminal UI for Cloud Foundry. Filter every app across your orgs and spaces, then act on
the selected one with a slash command or a `Ctrl` shortcut.

![cf-explorer catalog with command suggestions](docs/cf-explorer-catalog.png)

## Quick start

### 1. Check Java (JDK 17+)

Verify a **JDK 17+** (`javac`, not just a JRE) is in `JAVA_HOME` or on your `PATH` so JBang
reuses your existing installation instead of downloading another JDK:

```bash
javac -version    # should report javac 17 or newer
```

### 2. Set your Cloud Foundry variables

Set the minimum connection variables once in your terminal — no CLI flags needed when running:

**Bash (Linux / macOS / Git Bash):**

```bash
export CF_API_URL=https://api.sys.example.com
export CF_UAA_URL=https://login.sys.example.com
export CF_USERNAME=me@example.com
export CF_PASSWORD='...'

# Optional:
export CF_WEB_URL=https://apps.sys.example.com   # Apps Manager URL (for /open)
export CF_SKIP_SSL_VALIDATION=true               # only for self-signed certificates
```

**PowerShell (Windows):**

```powershell
$env:CF_API_URL  = "https://api.sys.example.com"
$env:CF_UAA_URL  = "https://login.sys.example.com"
$env:CF_USERNAME = "me@example.com"
$env:CF_PASSWORD = "..."

# Optional:
$env:CF_WEB_URL             = "https://apps.sys.example.com"
$env:CF_SKIP_SSL_VALIDATION = "true"
```

### 3. Run it

From a clone of this repo, run the bundled [JBang](https://www.jbang.dev/) wrapper with no
extra parameters:

**Bash:**

```bash
./jbang cf-explorer
```

**PowerShell:**

```powershell
.\jbang.ps1 cf-explorer
```

> **Corporate Windows note (PowerShell Execution Policy):** if `.\jbang.ps1` is blocked by
> your organization's default script policy, allow scripts for the current terminal session
> only (no admin rights required):
> ```powershell
> Set-ExecutionPolicy -Scope Process -ExecutionPolicy Bypass
> .\jbang.ps1 cf-explorer
> ```

<details>
<summary>Run without cloning (remote JBang)</summary>

```bash
# Linux / macOS
curl -Ls https://sh.jbang.dev | bash -s - run cf-explorer@garodriguezlp/cf-explorer

# Windows PowerShell
iex "& { $(iwr -useb https://ps.jbang.dev) } run cf-explorer@garodriguezlp/cf-explorer"

# Or install onto your PATH (re-run with --force to update)
jbang app install cf-explorer@garodriguezlp/cf-explorer && cf-explorer
```

On first remote run JBang asks whether to trust `https://github.com/garodriguezlp/`.
</details>

### No foundation? Try the built-in mock

Zero configuration needed — defaults (`http://localhost:9090`, `admin` / `admin`, SSH on
`2222`) already point at the bundled simulator (4 orgs, 7 spaces, 16 apps):

```bash
./jbang mock-server       # terminal 1  (PowerShell: .\jbang.ps1 mock-server)
./jbang cf-explorer       # terminal 2  (PowerShell: .\jbang.ps1 cf-explorer)
```

## Features

Type to filter (name, state, runtime status such as `crashed`, org, space, dates), `/` for commands, `Tab` to complete, `Esc` to go back, `Ctrl+C` to quit.

| Command | Key | What it does |
|---|---|---|
| `/env` | `Ctrl+L` | Search, add, edit, delete env vars; stage changes, then `/apply`. In the editor, `/copy` copies the key, value, `KEY=VALUE` or `KEY: VALUE`; `/view` shows the full wrapped value (JSON objects/arrays are pretty-printed and colored); `/set` and `/new` (type `KEY=VALUE`) use a full-panel editor with a visible cursor (`F2` clear all, `F3` delete to end, `F4` copy the text to edit elsewhere) |
| `/export` | `Ctrl+E` | Write `envs/<app>-<timestamp>.env` (Raw or Normalized names), optionally fetch `TRUSTSTORE` over SSH |
| `/keystore` | `Ctrl+K` | Decode the base64 JKS, save it with a `.password` sidecar, list certificates |
| `/truststore` | | Download the CA truststore over CF SSH, verify, inspect, optionally convert to JKS |
| `/logs` | | Download Log Cache logs as plain text (`logs/apps/*.log`): bounded cached window (`5m` / `15m` / `30m` / `Full buffer`) or live tail |
| `/info` | | Compact app details, instances (state, uptime, CPU, memory, disk), routes, and `pom.properties` (coordinates first) and `META-INF/MANIFEST.MF` as aligned key/value rows read over CF SSH from instance 0 in one session (`find`/`cat` only; missing files show "not found", and a packed JAR is called out). Sections load independently; `Up`/`Down` scroll |
| `/open` | `Ctrl+O` | Open in Apps Manager |
| `/start` `/stop` `/restart` `/restage` | `Ctrl+U` `Ctrl+P` `Ctrl+T` `Ctrl+G` | Confirm, then run in the background |
| `/delete` | | Two-step confirmation (default No, then type `yes`) |
| `/refresh` | `Ctrl+R` | Reload from CF; keeps filter and selection |
| `/back` `/quit` | `Ctrl+B` `Ctrl+X` | Navigate / exit |

**Runtime status:** the catalog shows the requested state (`STARTED`/`STOPPED`) and, next to it, a runtime status with an icon and label: `■ STOPPED` (gray), `● RUNNING` (green), `◐ STARTING 1/3` and `▲ DEGRADED 1/3` (yellow), `✖ CRASHED 0/1` (red), and `? UNKNOWN` (dim gray; fetch failed, no permission, or no instance data). Rows show `… CHECKING` until the status arrives. For each `STARTED` app it calls `GET /v3/apps/{guid}/processes/web/stats` (CF has no batch stats endpoint), six calls at a time, caching results for 60 seconds; `/refresh` bypasses the cache. Status is a point-in-time snapshot, not a live view.

**App logs (`/logs`):** writes plain-text `.log` files (local timestamp, `[source] OUT/ERR`, and message/stack traces without JSON envelopes) to `logs/apps/` and copies the file path to the clipboard. Choosing **Download cached logs** lets you pick **Last 5 minutes** (default), **Last 15 minutes**, **Last 30 minutes**, or **Full buffer** (with a size warning), reading the selected UTC window and retaining the last 4,000 lines by default. Change the limit with `--log-max-lines 8000` or `CF_LOG_MAX_LINES=8000` (positive integers only). The limit applies to cached downloads, including Full buffer, not live tail; it caps the final file, not the amount fetched or temporary disk usage. A warning appears when the buffer starts later than the requested window based on available metadata or logs. For older history beyond the buffer, use Splunk or the CF web app (`/open`).

![Keystore inspection page](docs/cf-explorer-keystore.png)

Every wait shows feedback, and `Esc` cancels it. Late results are discarded.

## Configuration reference

You can pass options as flags, environment variables, or save defaults in
`~/.cf-explorer.properties` (using option names without leading dashes, e.g.
`cf-api-url=https://api.sys.example.com`).

| Option | Env var | Default |
|---|---|---|
| `--cf-api-url` | `CF_API_URL` | `http://localhost:9090` |
| `--uaa-url` | `CF_UAA_URL` | `http://localhost:9090` |
| `--cf-username` | `CF_USERNAME` | `admin` |
| `--cf-password` | `CF_PASSWORD` | `admin` |
| `--cf-web-url` | `CF_WEB_URL` | `http://localhost:9090` |
| `--[no-]skip-ssl-validation` | `CF_SKIP_SSL_VALIDATION` | `false` (TLS verified) |
| `--[no-]debug` | `CF_DEBUG` | `false` |
| `--[no-]update-check` | `CF_UPDATE_CHECK` | `true` (startup check for a newer GitHub release) |
| `--log-max-lines` | `CF_LOG_MAX_LINES` | `4000` (cached downloads) |
| `--[no-]copy-to-clipboard` | | `true` |
| `--fresh` | | `false` (use the local cache for instant startup) |
| `--exclude-key` | | `TRUSTSTORE` (repeatable, left out of `.env` exports) |
| `--post-process` | | `SPRING_APPLICATION_JSON=JSON` (repeatable `KEY=PROCESSOR`) |
| `--keystore-var` | `KEYSTORE_VAR` | `KEYSTORE` |
| `--keystore-password-var` | `KEYSTORE_PASSWORD_VAR` | `KEYSTORE_PASSWORD` |
| `--env` | | *(none)* optional profile name `[A-Za-z0-9_-]+` |

### Multiple foundations (optional profiles)

If you work with more than one foundation, pass `--env <name>` (for example, `--env prod`)
to read `<VAR>_<ENV>` variables (`CF_API_URL_PROD`, `CF_UAA_URL_PROD`, `CF_WEB_URL_PROD`,
`CF_USERNAME_PROD`, `CF_PASSWORD_PROD`, `CF_SKIP_SSL_VALIDATION_PROD`, `CF_DEBUG_PROD`,
`CF_LOG_MAX_LINES_PROD`)
first and isolate local files under `~/.cf-explorer/<env>/`. Precedence: CLI flag →
`CF_*_<ENV>` → `~/.cf-explorer.properties` → `CF_*` → default.

### Safe by default

- **TLS is verified.** Trust-all is opt-in via `--skip-ssl-validation`.
- **No secrets in logs.** Passwords, tokens, env values, and HTTP bodies are never logged
  or put in file names. `--debug` is the explicit exception and shows a warning banner.
- **Exported files are private.** Keystore passwords go to a sibling `.password` file
  (`rw-------` on POSIX); `/logs` output is owner-only.
- **Nothing is destructive without confirmation** (start, stop, restart, restage, delete, `/apply`).

### Where files go

Under `~/.cf-explorer/` (or `~/.cf-explorer/<env>/` when `--env` is used):

| Path | Contents |
|---|---|
| `cache/` | Catalog cache |
| `envs/` | `/export` `.env` files |
| `keystores/` | `.jks` and `.jks.password` |
| `certs/` | Downloaded truststore PEMs, optional converted JKS |
| `logs/apps/` | `/logs` captures (sensitive) |
| `logs/cf-explorer.log` | Diagnostic log |

## Updates and releases

Every merged pull request publishes a new [GitHub release](https://github.com/garodriguezlp/cf-explorer/releases)
(patch version bump). At startup cf-explorer asks GitHub for the latest release and, when it
is newer, shows a notice in the header (repeated on exit) with the download link. The check
sends no local data and fails silently; disable it with `--no-update-check` or `CF_UPDATE_CHECK=false`. Re-run
`jbang --fresh cf-explorer@garodriguezlp/cf-explorer` or `jbang app install --force` to pick
up the new version.

## Development

Same sources for Maven and JBang. See [AGENTS.md](AGENTS.md) for conventions.

```bash
mvn verify      # unit, WireMock, alignment, and launch tests
mvn test        # faster, skips LaunchIT
```

Built with [TamboUI](https://tamboui.dev), [picocli](https://picocli.info),
[Jackson](https://github.com/FasterXML/jackson), and [JBang](https://www.jbang.dev/).
