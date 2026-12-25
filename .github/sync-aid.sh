#!/usr/bin/env bash
# ── Fork sync aid (one-shot, 2026-12-25) ─────────────────────────────────────────────
# Runs ONLY inside the "Build APK (carátulas unificadas)" workflow of
# japonxdantetodo1423/Stash. It merges upstream master (rawnaldclark/Stash) into
# configuracion-mas-transiciones as a REAL two-parent merge commit:
#   - no force push, no history rewrite;
#   - nothing discarded: the one known conflict (StashPlaybackService.kt) is resolved
#     keeping BOTH sides (upstream's other-app-sound wiring + the carátulas hand-over);
#   - no writes to the upstream repository, no PRs opened anywhere else.
# Then it syncs the working tree to the new branch tip so the same CI run builds,
# tests and packages the SYNCED code.
set -uo pipefail

BRANCH="configuracion-mas-transiciones"
EXPECTED_CONFLICT="core/media/src/main/kotlin/com/stash/core/media/service/StashPlaybackService.kt"
WS="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/.." && pwd)}"
cd "$WS" || exit 1

git config user.name "japonxdantetodo1423"
git config user.email "japonxdantetodo1423@users.noreply.github.com"

echo "[sync-aid] workspace = $(git rev-parse HEAD) ($(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo detached))"

git remote add upstream https://github.com/rawnaldclark/Stash.git 2>/dev/null || \
    git remote set-url upstream https://github.com/rawnaldclark/Stash.git
git fetch -q upstream master || { echo "[sync-aid] ERROR: fetch upstream master failed"; exit 1; }
git fetch -q origin "$BRANCH" || { echo "[sync-aid] ERROR: fetch origin failed"; exit 1; }

UP="$(git rev-parse upstream/master)"
echo "[sync-aid] upstream/master = $UP"

# Idempotence: if upstream is already an ancestor of the branch tip, just make sure
# the working tree matches the tip and exit successfully.
if git merge-base --is-ancestor "$UP" HEAD; then
    echo "[sync-aid] upstream/master already merged — syncing working tree to branch tip"
    TIP="$(git rev-parse "origin/$BRANCH")"
    git checkout -f "$TIP" >/dev/null 2>&1 || true
    echo "[sync-aid] done (already synced at $TIP)"
    exit 0
fi

echo "[sync-aid] merging $UP into $BRANCH (no force push)"
if git merge --no-ff --no-edit -m "Sync: merge upstream/master (${UP:0:9}) into $BRANCH — sync carátulas 1" "$UP"; then
    echo "[sync-aid] clean merge"
else
    CONFLICTS="$(git diff --name-only --diff-filter=U)"
    echo "[sync-aid] merge reported conflicts: ${CONFLICTS//$'\n'/ ; }"
    if [ "$CONFLICTS" = "$EXPECTED_CONFLICT" ]; then
        python3 - <<'PYEOF'
import re

p = "core/media/src/main/kotlin/com/stash/core/media/service/StashPlaybackService.kt"
s = open(p, encoding="utf-8").read()
pat = re.compile(r"<<<<<<< HEAD\n(.*?)=======\n(.*?)>>>>>>> upstream/master\n", re.S)

def resolve(m):
    ours, theirs = m.group(1), m.group(2)
    # Keep BOTH sides: upstream's block first, then the carátulas block.
    return theirs + ours

s2 = pat.sub(resolve, s)
if "<<<<<<<" in s2 or ">>>>>>>" in s2:
    raise SystemExit("[sync-aid] ERROR: markers remain after resolution")
open(p, "w", encoding="utf-8").write(s2)
print("[sync-aid] StashPlaybackService.kt resolved keeping both sides")
PYEOF
        RC=$?
        if [ "$RC" -ne 0 ]; then
            echo "[sync-aid] ERROR: resolution failed (rc=$RC) — aborting merge"
            git merge --abort
            exit 1
        fi
        git add -A
        git commit --no-edit || { echo "[sync-aid] ERROR: merge commit failed"; exit 1; }
        echo "[sync-aid] conflict resolved — both sides preserved"
    else
        echo "[sync-aid] ERROR: unexpected conflict set — aborting merge, nothing pushed"
        git merge --abort
        exit 1
    fi
fi

if git push origin "HEAD:$BRANCH" 2>/tmp/sync-aid-push.err; then
    echo "[sync-aid] pushed merge commit to $BRANCH"
else
    git fetch -q origin "$BRANCH"
    if [ "$(git rev-parse "origin/$BRANCH^{tree}")" = "$(git rev-parse HEAD^{tree})" ]; then
        echo "[sync-aid] a concurrent run already pushed an equivalent merge — continuing"
    else
        echo "[sync-aid] ERROR: push failed:"; cat /tmp/sync-aid-push.err; exit 1
    fi
fi

git fetch -q origin "$BRANCH"
NEW="$(git rev-parse "origin/$BRANCH")"
echo "[sync-aid] branch tip now $NEW — syncing working tree so the build uses the synced code"
git checkout -f "$NEW" >/dev/null 2>&1 || true
echo "[sync-aid] done — the build continues on the synced tree"
