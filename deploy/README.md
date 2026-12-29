# OwnClaw — Production Deployment

## Overview

OwnClaw deploys as a single Spring Boot JAR behind a systemd service on Linux.
Auto-updates are handled by a cron job that polls GitHub for new commits.

```
/opt/ownclaw/
├── ownclaw.jar          # Application
├── jdk/                 # Adoptium Temurin 21
├── .env                 # Secrets (not in git)
├── .deployed-commit     # Commit the installed JAR was built from (written by deploy.sh)
├── data/                # SQLite database
├── skills/              # Dynamic skills (agent-created)
│   ├── generated/       # Skill directories (SKILL.yaml + skill.py)
│   └── _envs/           # Python virtual environments
├── logs/                # Deploy log
├── backups/             # Last 5 JARs for rollback; the database from before each of the last 5 builds that changed it; a week of nightly copies
├── repo/                # Git checkout (build workspace)
└── deploy/              # (symlink or copy from repo)
```

---

## Quick Start

### 1. First-time setup (as root)

```bash
# Upload deploy.sh to the server, then:
chmod +x deploy.sh
sudo ./deploy.sh --setup
```

The setup wizard will interactively prompt you for:
1. **GitHub token** — fine-grained PAT with Contents: Read-only ([create one here](https://github.com/settings/tokens?type=beta))
2. **Anthropic API key** — for the cloud LLM (Claude); OpenAI is the alternative, and with no key every task runs on the local model
3. **Telegram bot token** — optional

All secrets are saved to `/opt/ownclaw/.env` (chmod 600) and loaded automatically
by the systemd service and cron-based auto-updates.

This will:
- Create `ownclaw` system user
- Install JDK 21 (Adoptium Temurin)
- Install git, python3, python3-venv, python3-pip and bubblewrap if missing (every later update installs any of them that goes missing; see [Required packages](#required-packages))
- Clone the repository
- Build the JAR
- Install the systemd service (`ownclaw.service`)
- Create an `.env` template

Then an **optional features wizard** lets you choose:

| Feature | Default | Description |
|---|---|---|
| Ollama + default model | **Yes** | Installs Ollama, pulls `qwen2.5:14b` |
| Container runtime | **Yes** | Installs Podman (or Docker fallback) for skills that need OS packages. Rootless Podman cannot run under the unit's `NoNewPrivileges`, so with Podman those skills run as host processes; Docker, or no runtime, is what works |
| Sudoers rule | **Yes** | Allows the `ownclaw` user to restart the service without a password (needed for cron updates) |
| Cron job | **Yes** | Auto-update every 15 minutes via `deploy.sh --update` |
| MCP server packages | **Yes** | Pre-installs npm packages for MCP servers + Chromium for Puppeteer |

All defaults are **Yes** — press Enter through everything for a fully automated setup.

### 2. Configure secrets

The setup copies [.env.template](.env.template) to `/opt/ownclaw/.env`. Edit it:

```bash
sudo nano /opt/ownclaw/.env
```

| Variable | Required | Description |
|---|---|---|
| `GITHUB_TOKEN` | **Yes** | Fine-grained PAT with Contents:read. Generate at [github.com/settings/tokens](https://github.com/settings/tokens?type=beta) |
| `ANTHROPIC_API_KEY` | Recommended | Anthropic API key for the cloud LLM (Claude), the default provider. Get one at [console.anthropic.com/settings/keys](https://console.anthropic.com/settings/keys). With no cloud key, every task runs on the local model |
| `OPENAI_API_KEY` | No | OpenAI API key, for the alternative provider: set `OWNCLAW_MENTOR_PROVIDER=openai` with it. Get one at [platform.openai.com/api-keys](https://platform.openai.com/api-keys) |
| `OWNCLAW_MENTOR_PROVIDER` | No | Cloud provider: `anthropic` (default) or `openai`. The settings page sets it too, and that setting is kept across restarts |
| `TELEGRAM_BOT_TOKEN` | No | Telegram bot token from @BotFather. Set `OWNCLAW_TELEGRAM_ENABLED=true` to activate |
| `OWNCLAW_SERVER_PORT` | No | HTTP port (default: `8080`) |
| `OWNCLAW_EXECUTOR_URL` | No | Ollama URL (default: `http://localhost:11434`) |
| `OWNCLAW_EXECUTOR_MODEL` | No | Ollama model (default: `qwen2.5:14b`) |
| `OWNCLAW_LOCAL_ONLY` | No | `true`: call no cloud model; every task runs on the local model, best effort. The settings page and `/local on\|off` set it too, and that setting is kept across restarts |
| `JAVA_OPTS` | No | JVM tuning, e.g. `-Xmx512m` |
| `BRAVE_SEARCH_API_KEY` | No | Brave Search API key for the MCP `brave-search` server. Get one at [brave.com/search/api](https://brave.com/search/api/) |

**Upgrading an install that uses OpenAI.** The default provider used to be OpenAI and is now Anthropic. An install that never chose a provider runs on the one it has a key for: with only an OpenAI key it goes on with OpenAI, and with both keys -- from the moment an Anthropic key is added -- on Anthropic. To stay on OpenAI whatever keys are set, add `OWNCLAW_MENTOR_PROVIDER=openai` to `.env` -- or save the settings page while it shows OpenAI: the provider shown is stored with whatever is saved there, so a key added on that page does not move it.

**With no internet**, OwnClaw keeps working on the local model: a task whose cloud model cannot be reached goes on there by itself, and says so in the chat. The page needs nothing from the internet, so open it on the LAN at `http://<server>:8080` (the server's own address and `OWNCLAW_SERVER_PORT`) when the public name does not resolve. Telegram, web pages and package installs need the internet and fail until it is back.

**Ollama** is offered during `--setup`. If you skipped it or need to install later:
```bash
sudo /opt/ownclaw/repo/deploy/deploy.sh --install-ollama
```
This installs Ollama, starts the service, and pulls the configured model.

### 3. Start the service

```bash
sudo systemctl start ownclaw
sudo systemctl status ownclaw
```

### 4. Enable auto-updates

If you chose "Yes" for the cron job during setup, auto-updates are already active.
Otherwise, add it manually:

```bash
sudo crontab -u ownclaw -e
```

Add:
```cron
*/15 * * * * /opt/ownclaw/repo/deploy/deploy.sh --update >> /opt/ownclaw/logs/deploy.log 2>&1
```

This checks for new commits on `main` every 15 minutes. If changes are found, it builds, deploys, restarts, and runs a health check. On failure it automatically rolls back.

"Changes" means `main` differs from the commit the installed JAR was built from, which the script records in `/opt/ownclaw/.deployed-commit` when it installs a JAR. It deliberately does not compare against the git checkout, which already points at the new commit while it is still being built:

- **Build failed or the run was interrupted** — retried on the next cycle, up to 3 attempts per commit (tracked in `.deploy-attempts`). After that it logs an error every cycle and waits for a new commit or a manual force deploy, so a commit that cannot compile does not run Gradle every 15 minutes.
- **Restart failed** (e.g. missing sudoers rule) — the new JAR stays installed and only the restart is retried each cycle.
- **Health check failed and the JAR was rolled back** — that commit is marked `rolled-back` and is not deployed again automatically; the next commit is.
- **No `.deployed-commit` yet** (server set up before this record existed) — the first `--update` rebuilds and deploys once to establish it.

`deploy.sh --test-cron` prints the recorded commit and the attempt counter.

### Required packages

Every update that runs as root (the `--harden` timer, or a manual `sudo deploy.sh`) installs the
distribution packages the service needs whenever one is missing: `git`, `python3`,
`python3-venv`, `python3-pip` and `bubblewrap` (`REQUIRED_PACKAGES` at the top of `deploy.sh`).
A package added to that list reaches the server with the next update, with no manual step.

The install runs unattended:
- no prompts, and changed config files are kept;
- it waits for unattended-upgrades to release the dpkg lock;
- it refuses an install that would remove another package.

If `apt-get update` fails, the install goes on from the package lists already on the host. A
failed install is logged with apt's output and tried again after 6 hours
(`/opt/ownclaw/.packages-retry-after`). An update that cannot install (it runs as `ownclaw`, or
the host has no apt) logs what to install instead. A missing package never stops a deploy.

`bubblewrap` is the skill jail. The jail turns on only in a process that has not yet run a skill
unjailed, so after installing it the update makes sure the service starts once more. That start
is the deploy's own restart when the same update deployed a new build; otherwise the update
restarts the service once it is idle. The update then logs the state the jail started in: ON;
INACTIVE, when this host cannot start a jail and skills still run unjailed; or REFUSING, when
the jail did not pass its self-check and no skill runs until it does (`/api/ops/health` says
why). A passing recheck can clear a temporary cause, such as a full disk, within a minute;
anything else needs a fix. bubblewrap stays installed in every case: whether skills may run around a jail that
fails its self-check is the jail's decision, and it refuses.

---

## Manual Operations

### Force deploy (skip change check)

```bash
sudo -u ownclaw /opt/ownclaw/repo/deploy/deploy.sh
```

Avoid running deploy as root (plain `sudo /opt/ownclaw/repo/deploy/deploy.sh`). If files under `/opt/ownclaw/skills/` become root-owned, the `ownclaw` service user cannot create or update skills at runtime.

### Rollback to previous version

```bash
sudo -u ownclaw /opt/ownclaw/repo/deploy/deploy.sh --rollback
sudo /opt/ownclaw/repo/deploy/deploy.sh --rollback              # on a hardened host: the service user may not restart the service there
```

### Nightly copies

The first `--update` of each day copies the database to `backups/ownclaw-nightly-<date>.db` and the
skills -- their code and the files they keep beside it -- to
`backups/ownclaw-nightly-<date>-skills.tar.gz`, and says so in `logs/deploy.log`. The last 7 days
are kept. When the disk has less than twice their size free, no copy is made and the log says that.

- They are on the same disk as OwnClaw: include `backups/` in the backup of the whole machine.
- The database holds the credential vault and its key. The copies are readable by the service
  account alone; a copy that leaves the machine must be encrypted.
- One skill as it was: `sudo -u ownclaw tar -xzf backups/ownclaw-nightly-<date>-skills.tar.gz -C <an
  empty folder> generated/<skill>`, then copy the files wanted back into `skills/generated/<skill>/`.
- The database goes back as described below, with a nightly copy in place of the one named there and
  the JAR of that day.

### Put the database back as it was before a build

A build makes its changes to the database at its first start, and rolling the JAR back does not
undo them. Before a build that changes the database is put in place, `deploy.sh` copies the
database to `backups/ownclaw-db-<UTC time>.db` (the last 5 such copies are kept) and says so in
`logs/deploy.log`. A build whose copy cannot be made is not deployed. Nothing puts a copy back by
itself.

The database and the JAR go back together: started on the older database, the build that made
the change makes it again. The JAR that goes with a copy is the one that was installed when the
copy was taken. `logs/deploy.log` names it on the line after the copy's:

```
Copied the database to ownclaw-db-20261115T101500Z.db (30 MB) before the build that changes it; installed: 1a2b3c4...
Backed up current JAR to ownclaw-20261115-111501.jar          <- this one
```

(If that deploy says "staged but never started" instead of "Backed up", it is the newest JAR
backup from before the copy.) JAR backups rotate with every deploy, five are kept: when it is
gone, that build has to be made again from the commit named after "installed:".

Only the database goes back -- uploads and skills stay as they are -- and what was written after
the copy is lost. The lines below are for a host where `backups/` belongs to the service account
(`--harden`, and the default); where it is root's, read and copy as root and give the database
back to `ownclaw` afterwards.

```bash
sudo systemctl stop ownclaw-update.timer ownclaw-update.service   # no update in the middle (where the timer is used)
sudo systemctl stop ownclaw
cd /opt/ownclaw
ls -l backups/        # the copy and the JAR: regular files, the JAR root's on a hardened host

# Set the database of now aside; do not delete it.
aside=data/set-aside-$(date -u +%Y%m%dT%H%M%SZ)
sudo -u ownclaw mkdir "$aside"
sudo -u ownclaw sh -c 'mv data/ownclaw.db* "$1"/' _ "$aside"
sudo -u ownclaw cp backups/ownclaw-db-<time>.db data/ownclaw.db

# The JAR that goes with the copy. The service is stopped, so it can be copied over.
sudo cp backups/ownclaw-<time>.jar ownclaw.jar
sudo systemctl start ownclaw
sudo systemctl start ownclaw-update.timer
```

The updater still takes the newer build for the installed one, so it deploys nothing until the
next push to `main` -- and that push brings the change to the database back, unless it takes it
out.

A copy from before credential grants were checked has no grants in it. The first start of a build
that checks them makes the one-time grant again: every skill on disk then is granted the
credentials it declares, for each account that holds them -- the skills made since the copy
included. `/grants` shows the result, and `/revoke` takes back what should not be there.

The opposite case needs nothing done, and is worth knowing: the one-time grant is made at the first
start of the build that checks grants, and stays made if that build is then rolled back (`--rollback`
puts the JAR back, not the database). A skill made, or a credential stored, while the older build
ran is not granted when the newer one is deployed again -- its first call says so and offers the
`/grant` command, as for any new skill.

### View application logs

```bash
# Live tail
sudo journalctl -u ownclaw -f

# Last hour
sudo journalctl -u ownclaw --since '1 hour ago'
```

### View deploy logs

```bash
tail -f /opt/ownclaw/logs/deploy.log
```

---

## Service Management

```bash
sudo systemctl start ownclaw
sudo systemctl stop ownclaw
sudo systemctl restart ownclaw
sudo systemctl status ownclaw
```

---

## Health Check

The application exposes a health endpoint:

```
GET http://localhost:8080/api/health → "ok"
```

The deploy script waits up to 120 seconds for this endpoint to respond after a restart, and rolls back to the previous JAR if it does not.

---

## Host hardening (`--harden`)

The original setup gave the service user a path to root. `/opt/ownclaw/repo` — including
`deploy/ownclaw.service` and `deploy.sh` itself — was owned by `ownclaw`, sudoers let `ownclaw`
run `cp <that unit file> /etc/systemd/system/`, `systemctl daemon-reload` and
`systemctl restart` passwordless, and the unit ran with `ReadWritePaths=/opt/ownclaw` and
`NoNewPrivileges` off.

So anything running as `ownclaw` — which means any skill the agent generates, and therefore
anything a prompt-injected web page can reach — could write `User=root` into the unit file and
have it installed and started. Even without the sudo rules, the 15-minute cron job ran outside
the service's mount namespace and copied that same file itself, so editing the unit and touching
`.restart-pending` was enough.

```bash
sudo /opt/ownclaw/repo/deploy/deploy.sh --harden
```

That is idempotent and safe to re-run. It:

1. installs a **root-owned** `ownclaw-update.timer` (every 15 minutes) and verifies it enabled,
2. only then removes the `deploy.sh --update` line from the `ownclaw` crontab,
3. re-owns `/opt/ownclaw/repo` to `root`, leaving `data/`, `skills/`, `logs/` and `backups/`
   with `ownclaw`,
4. deletes `/etc/sudoers.d/ownclaw-ownclaw-restart` — the updater runs as root now, so the
   grants are pure liability,
5. re-installs the unit with `ReadWritePaths` narrowed to the four directories the service
   actually writes.

The order matters: if the timer fails to enable, it stops before touching the crontab, the
sudoers file or ownership, so the host is never left with no updater and never half-changed.

### Why `--update` cannot fix this itself

`--update` runs as `ownclaw`. Undoing the arrangement needs root, and the only route to root
from there is the escalation being removed. An unprivileged service must not be able to rewrite
its own privileges — so `--update` only detects the unsafe state and logs what to run:

```
SECURITY: this host still allows the service user to reach root:
  - sudoers file /etc/sudoers.d/ownclaw-ownclaw-restart still grants ...
  - /opt/ownclaw/repo is owned by ownclaw — the service user can edit the unit file and this script
  Fix with one command, as root:  sudo /opt/ownclaw/repo/deploy/deploy.sh --harden
```

`--setup` runs `--harden` when you choose auto-updates, which removes the sudoers rule `--setup`
installed earlier, and later updates on a hardened host no longer put it back.
`--install-sudoers` remains only for a host you have deliberately not hardened.

Verify afterwards:

```bash
sudo -u ownclaw test -w /opt/ownclaw/repo/deploy/ownclaw.service && echo "STILL WRITABLE" || echo ok
systemctl list-timers ownclaw-update
```

---

## Ops API

`/api/ops/*` gives an operator — or an AI assistant driving a test → inspect → fix loop — read-only
insight into a running instance, plus a few safe actions. It is **off by default**.

### Enabling it

```bash
# in /opt/ownclaw/.env
OWNCLAW_OPS_TOKEN=$(openssl rand -hex 32)
OWNCLAW_LOG_FILE=/opt/ownclaw/logs/ownclaw.log
```

Then `sudo systemctl restart ownclaw`. The startup log says which state it is in:

```
Ops API enabled at /api/ops/* (token 64 chars)
Ops API disabled — set OWNCLAW_OPS_TOKEN (at least 32 chars) to enable it
```

Unset, or shorter than 32 characters, and **every** ops request returns 503 — the endpoints do not
exist as far as a caller is concerned. The token is read from the environment only: it is never
written to the database, so a database dump cannot disclose it and no stored setting can enable the
API.

### Using it

```bash
T=$(sudo grep '^OWNCLAW_OPS_TOKEN=' /opt/ownclaw/.env | cut -d= -f2)
curl -s -H "X-Ops-Token: $T" http://localhost:8080/api/ops | jq      # lists every endpoint
```

`Authorization: Bearer <token>` works too.

| Endpoint | What it gives you |
|---|---|
| `GET /api/ops/health` | database, cloud provider, local model, queue, JVM, log file, owner |
| `GET /api/ops/config` | effective configuration with secrets redacted, plus `system_settings` key names and their `updated_at` (useful for spotting tampering) |
| `GET /api/ops/logs?lines=200&grep=&level=&cursor=` | the newest `lines` lines that pass the filters, oldest first, read from the log file and every file it was rolled into; pass the page's `next` as `cursor` for the lines before it |
| `GET /api/ops/db/tables` | every table with its row count |
| `POST /api/ops/db/query` | one read-only `SELECT`, a page of its rows — `{"sql":"SELECT ...","offset":0,"limit":500}`; `nextOffset` is where the next page starts; every column comes back, a label that repeats keyed `label#2`, `label#3`, … from its second column on |
| `GET /api/ops/users` | accounts, who the owner is, who is disabled |
| `GET /api/ops/forensics/{userId}?offset=0&limit=200` | everything recorded for one account: messages, tasks, tool calls, memory, scheduled tasks, uploads (type, size and date, not the name), spend — a page of each, newest first; `more` names the sections that go on and `nextOffset` is where their next page starts |
| `GET /api/ops/skills` | each generated skill with size, mtime and SHA-256, so an unexpected change is visible |
| `GET /api/ops/ollama` | installed and loaded models, capabilities, and a live chat round-trip test |
| `GET /api/ops/tasks?offset=0&limit=50`, `GET /api/ops/tasks/{taskId}` | recent tasks, paged like forensics; one task correlated across events, tool calls and memory |
| `POST /api/ops/selftest` | pass/fail across database, tools, cloud key, local model, skills dir, log file |
| `POST /api/ops/agent/run` | run one agent task and get the outcome plus the full step trajectory; with `"sessionId"` (`"new"` or a chat's id) the run is a chat turn, saved to that chat as the web chat saves one |
| `POST /api/ops/agent/cancel/{userId}` | stop that user's tasks, or one with `?taskId=`: a model call the task is waiting on ends at once, whether or not its reply has started; a running skill is not interrupted, and the task stops when it returns |
| `POST /api/ops/skills/reload` | re-read the generated skills directory |

### What it will not do

No endpoint returns a credential value, triggers a deploy or restarts the service. `agent/run`
runs a task the way a chat message does, with that account's skills and credentials, so the token
is as powerful as the owner's login: keep it as you would the owner's password. Those are what made the old `/api/debug` surface dangerous; `GET /api/debug/credentials`,
which returned the whole vault in plaintext, was deleted on 2026-09-17.

Configuration values whose key looks secret are replaced with a placeholder. `db/query` refuses
any statement that is not a single `SELECT`, and any that so much as names a table holding
secrets or the owner's private text: `users`, `system_settings`, `credential_vault`,
`conversations` and `file_attachments`. A whole table is refused because a column can be renamed
without being named. `/users` lists the accounts, `/config` the stored settings by name, and
`/forensics/{userId}` one account's records.

### Diagnosing the local model

The single most useful call when the local tier misbehaves:

```bash
curl -s -H "X-Ops-Token: $T" http://localhost:8080/api/ops/ollama | jq '.modelInfo, .chatRoundTrip'
```

`configuredModelInstalled: false` means Ollama does not have the model the app is asking for, and
every local call is failing with a 404. `supportsChat: false` or `templateLooksUnusable: true`
means the model has no chat template, so `/api/chat` silently discards the system prompt and the
role structure — `promptEvalCount` comes back far smaller than the prompt, and every local job
returns nonsense. Either pull a chat-capable model, or wrap the one you have in a `Modelfile` that
supplies a proper template.

### Reading a task

Every task has an id. Given one, these three views line up:

```bash
curl -s -H "X-Ops-Token: $T" ".../api/ops/tasks/$ID"            # events, tool calls, memory
curl -s -H "X-Ops-Token: $T" ".../api/ops/logs?grep=$ID"        # the think/act/observe trail
curl -s -H "X-Ops-Token: $T" -X POST ".../api/ops/db/query" \
     -d "{\"sql\":\"SELECT * FROM skill_usage WHERE task_id='$ID'\"}"
```

Note when reading outcomes: `success` is `true` only for a task that completed. Every other ending —
the step cap, a reasoning-failure abort, a question the agent stopped to ask, a cancel — is `false`,
and `terminationReason` says which it was; `POST /api/ops/agent/run` says so in its `outcomeNote`. An
exception inside the task is such an ending too (`ERROR`, with the steps that ran); only a failure
outside the task answers with an `error` instead.

### Exposure

The ops API is reachable wherever the app is. If the instance is on a public hostname, restrict
`/api/ops/` at the reverse proxy to addresses you control, or reach it over a VPN or an SSH tunnel:

```bash
ssh -L 8080:localhost:8080 you@host    # then use http://localhost:8080
```

Every accepted call is logged with method, path, query and source address; rejected calls are logged
without the presented token. `db/query` logs the SQL text.

---

## Security Notes

The systemd service runs with these hardening options:
- `NoNewPrivileges=true`
- `ProtectSystem=strict` (filesystem is read-only except allowed paths)
- `ProtectHome=true`
- `PrivateTmp=true`
- Only `/opt/ownclaw/data`, `/opt/ownclaw/skills`, `/opt/ownclaw/logs` and `/opt/ownclaw/backups` are writable.
- `UMask=0077`: what the service creates -- the database and its WAL, uploads, logs, skills and
  their environments -- is readable by the service's user alone. Under systemd's default (022)
  the database, which holds every conversation and the key to the vault, was readable by every
  account on the host. The unit is synced by the updater; the umask applies from the restart
  after it.
- At every start the application takes any permission of the group and of other accounts off
  the database, its `-wal` and `-shm` files and the directory they are in (`data/`, uploads
  included), and says so in its log: that closes what an earlier umask left open.
  `/api/ops/health` shows the database file's mode (`checks.database.fileMode`, `rw-------`).

With `bubblewrap` installed and its self-check passed (`/api/ops/health` shows the jail ON),
every skill also runs in its own jail, which hides OwnClaw's data, `.env`, logs and other skills
from it (see the README's Execution sandbox). The updater installs
bubblewrap and restarts the service onto it by itself ([Required packages](#required-packages)).
On a host whose updates do not run as root, run `sudo apt install bubblewrap`, then restart the
service. `/api/ops/health` shows whether the jail is on.

Each jailed run holds one user namespace while it runs, and `user.max_user_namespaces` caps how
many the service's Linux user may hold at once (`sysctl user.max_user_namespaces`). Distributions
set it in the tens of thousands. A host set to a handful fails the runs beyond it, and the log
warns at start when the limit is below 16.

The `.env` file has `chmod 600`; on a hardened host (`--harden`) it is `root:ownclaw` `0640`:
systemd reads it as root to start the service, and the service user can read it but not change
it. With the skill jail on, skills cannot see it.

### Servers that skills log in to

A skill that works on another server logs in there as root, and its jail ends at the network.
`deploy/ownclaw-run` keeps such work out of that server's `/root`: as the forced command of
OwnClaw's own SSH key it runs each command with `/root` read-only -- except the settings folders of
programs, such as `.config` -- and starts it in `/var/lib/ownclaw-work`. On that server, as root:

```bash
install -m 755 ownclaw-run /usr/local/sbin/ownclaw-run
# one line in /root/.ssh/authorized_keys:
restrict,command="/usr/local/sbin/ownclaw-run" ssh-ed25519 AAAA... ownclaw
```

The private key goes into the vault (`/cred set`), and only the skills that log in there are granted
it. A key of its own can be taken away from OwnClaw alone, which a shared root password cannot.

---

## CI/CD

GitHub Actions (`.github/workflows/ci.yml`) runs on every push and PR to `main`:
- Builds the project with JDK 21
- Uploads the JAR as an artifact on main-branch pushes

The production server pulls from GitHub independently via the cron-based deploy script.

---

## Architecture Decision: Why Cron Polling?

For a single-server deployment, cron-based polling is chosen over webhook-triggered deploys because:
1. **No inbound port required** — the server only makes outbound `git fetch` calls
2. **No webhook infrastructure** — no web server or GitHub App setup needed
3. **Resilient** — missed polls are harmless; next run catches up
4. **Simple rollback** — just restore the previous JAR
5. **Auditable** — deploy.log captures every check and deployment

For multi-server or zero-downtime needs, consider GitHub Actions with SSH deploy or a container-based approach.
