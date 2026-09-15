# visa-tasks-bot

A personal Telegram bot for managing visa cases: one client per case, a chain of
actions with reminders, a daily morning digest, and a one-way backup export to
Google Sheets. Built for a single operator — professional, but deliberately not
over-engineered.

## What it does

A case is grown one step at a time. Each action carries a reminder; closing an
action ("Готово") asks what comes next, and that answer creates the next action —
so the case moves itself forward and is never fully planned in advance.

- **Reminders** — untimed ones are batched into a **morning digest** at 09:00 in
  the display timezone; ones with an explicit time are delivered individually.
- **"⚠️ Без движения"** — the digest surfaces reminders that were sent but never
  acted on, so a silently stuck case cannot slip past unnoticed.
- **Navigation** — `/today`, `/week`, `/stalled`, `/case <surname>`, `/list`.
- **Editing** — `/edit <surname>` (trip dates, submission date, stage, paid
  toggle) and `/docs <surname>` (tick documents off, add new ones).
- **Google Sheets backup** — a full snapshot of every case, rewritten every 30
  minutes and on demand via `/export`.

## Bot commands

| Command | What |
|---|---|
| `/new` | Create a case (a short questionnaire) |
| `/today` | Reminders due today, plus anything overdue |
| `/week` | Reminders for the next seven days |
| `/stalled` | Cases reminded ≥3 days ago and still unacted |
| `/case <surname>` | Open a case card |
| `/list` | All active cases |
| `/edit <surname>` | Edit fields / toggle paid |
| `/docs <surname>` | Document checklist: tick off / add |
| `/export` | Export all cases to Google Sheets now |
| `/help`, `/cancel` | Built-ins |

## Architecture

Feature-first + ports & adapters. The domain (`feature/case/port`, `model`,
`usecase`) knows nothing about Telegram or SQLite; the adapters
(`adapter/telegram`, `adapter/persistence`, `adapter/sheets`) and the
`platform/` layer (conversation engine, scheduler, DB, Telegram gateway) wire it
to the outside world. A feature exposes itself through one `FeatureModule`.

- **Kotlin 2.4 / JDK 21**, Gradle + shadowJar fat jar.
- **SQLite** (`org.xerial:sqlite-jdbc`) — STRICT tables, WAL, partial indexes,
  a single connection under a Mutex, an own migration runner.
- **kotlin-telegram-bot** (long polling), Ktor HttpClient.
- **Google Sheets API** (official client, service-account auth) for the export.

## Configuration (environment variables)

| Variable | Required | Default | Notes |
|---|---|---|---|
| `BOT_TOKEN` | yes | — | From @BotFather. **Never** committed — env only. |
| `OWNER_CHAT_ID` | no | — | Chat that receives reminders. Unset ⇒ the bot answers everyone but delivers no reminders (it warns at startup). |
| `DB_PATH` | no | `data/tasks.db` | SQLite file. |
| `TZ_DISPLAY` | no | `America/Sao_Paulo` | Display timezone (09:00 digest, dates). |
| `GOOGLE_SHEET_ID` | no | — | Sheets export target. Both this and the key must be set to enable export. |
| `GOOGLE_CREDENTIALS_FILE` | no | — | Path to the service-account JSON key. |

Secrets (`BOT_TOKEN`, the service-account key) live only in the environment /
files, never in the repository.

## Build & run

```bash
./gradlew.bat test          # run the test suite
./gradlew.bat shadowJar     # build build/libs/tasks-bot-all.jar

BOT_TOKEN=... OWNER_CHAT_ID=... java -jar build/libs/tasks-bot-all.jar
```

> A Telegram bot token allows exactly **one** running poller. Do not run a second
> instance on the same token, or both fail with a 409 conflict.

## Deploy

The bot runs as a systemd service on a small VPS. The server never builds Gradle —
`deploy.sh` builds the jar locally, ships it, and restarts the service:

```bash
./deploy.sh                 # test, build, upload, restart
./deploy.sh --skip-tests    # skip the test run
```

On the server the jar lives in `/opt/tasksbot/`, runs as a dedicated `tasksbot`
user under `tasksbot.service` (`-Xmx256m`, auto-restart, boot-enabled), reads its
config from `/opt/tasksbot/env` (mode 600). Manage it with
`systemctl status|restart tasksbot` and `journalctl -u tasksbot -f`.

## Maintenance CLI

Run from the fat jar's classpath (reads the same env as the bot):

```bash
# Export once to Sheets (read-only; safe while the bot runs)
java -cp build/libs/tasks-bot-all.jar com.talashko.tasks.tools.ExportOnceKt

# Wipe ALL data (testing reset — stop the bot first; requires the 'wipe' arg)
java -cp build/libs/tasks-bot-all.jar com.talashko.tasks.tools.ResetDbKt wipe
```
