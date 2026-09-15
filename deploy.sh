#!/usr/bin/env bash
#
# Deploy visa-tasks-bot to the VPS: build the fat jar locally, ship it, restart
# the service. The 1 GB server never builds Gradle - it only runs the jar.
#
# Run from Git Bash on the dev machine:
#   ./deploy.sh                # run tests, build, deploy  (safe default)
#   ./deploy.sh --skip-tests   # build + deploy without tests (faster)
#
# Requires the passwordless SSH key to be installed on the server (already done).
#
set -euo pipefail

# The server address is deliberately NOT in the repo. Put one line
#   DEPLOY_SERVER=user@host
# into deploy.env next to this script (gitignored), or export DEPLOY_SERVER.
if [[ -f "$(dirname "$0")/deploy.env" ]]; then
  source "$(dirname "$0")/deploy.env"
fi
SERVER="${DEPLOY_SERVER:?DEPLOY_SERVER is not set - put DEPLOY_SERVER=user@host into deploy.env}"
REMOTE_DIR="/opt/tasksbot"
SERVICE="tasksbot"
JAR="build/libs/tasks-bot-all.jar"

cd "$(dirname "$0")"   # always run from the project root

# --- 1. build ---------------------------------------------------------------
if [[ "${1:-}" == "--skip-tests" ]]; then
  echo "==> Building jar (tests skipped)..."
  ./gradlew.bat shadowJar --console=plain
else
  echo "==> Running tests, then building jar..."
  ./gradlew.bat test shadowJar --console=plain
fi
[[ -f "$JAR" ]] || { echo "ERROR: $JAR not found - build failed?"; exit 1; }
echo "==> Built $JAR ($(du -h "$JAR" | cut -f1))"

# --- 2. ship ----------------------------------------------------------------
echo "==> Uploading jar to $SERVER ..."
scp -o BatchMode=yes "$JAR" "$SERVER:$REMOTE_DIR/tasks-bot-all.jar"
ssh -o BatchMode=yes "$SERVER" \
  "chown tasksbot:tasksbot $REMOTE_DIR/tasks-bot-all.jar && chmod 640 $REMOTE_DIR/tasks-bot-all.jar"

# --- 3. restart + verify ----------------------------------------------------
echo "==> Restarting $SERVICE ..."
ssh -o BatchMode=yes "$SERVER" "
  systemctl restart $SERVICE
  sleep 8
  echo \"status: \$(systemctl is-active $SERVICE)\"
  echo '--- recent log ---'
  journalctl -u $SERVICE -n 15 --no-pager --no-hostname -o cat \
    | grep -E 'long polling|scheduling|Migrations|ERROR|Exception|Conflict|401|409' || true
"
echo "==> Deployed. Follow live logs with:  ssh $SERVER 'journalctl -u $SERVICE -f'"
