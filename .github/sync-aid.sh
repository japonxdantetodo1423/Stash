#!/usr/bin/env bash
# ── Fork sync aid v2 (one-shot, 2026-12-25) ────────────────────────────────────
# Runs ONLY inside the "Build APK (carátulas unificadas)" workflow of
# japonxdantetodo1423/Stash. All output goes to .sync-aid-out.log so the Gradle
# settings hook can print it through Gradle's logger (visible in the job log and
# therefore in ci/build-logs when the run fails).
#
# What it does, in order:
#   1. Applies the pending carátulas compile fixes that the red CI checks exposed
#      (currently: the missing CaratulasTransitionBox import in NowPlayingScreen.kt),
#      as their own commit. Idempotent: skips anything already applied.
#   2. Merges upstream master (rawnaldclark/Stash) into configuracion-mas-transiciones
#      as a REAL two-parent merge commit:
#        - no force push, no history rewrite;
#        - nothing discarded: the one known conflict (StashPlaybackService.kt) is
#          resolved keeping BOTH sides (upstream's other-app-sound wiring + the
#          carátulas hand-over);
#        - no writes to the upstream repository, no PRs opened anywhere else.
#   3. Stages the fork-master sync (upstream-only merge, no features) on the branch
#      sync/master-merge-20261225; it reaches master via a fork-internal PR, so
#      master's CI runs. Non-fatal if it fails.
#   4. Pushes and syncs the working tree so the same CI run builds the synced code.
set -uo pipefail

BRANCH="configuracion-mas-transiciones"
EXPECTED_CONFLICT="core/media/src/main/kotlin/com/stash/core/media/service/StashPlaybackService.kt"
NP_FILE="feature/nowplaying/src/main/kotlin/com/stash/feature/nowplaying/NowPlayingScreen.kt"
NP_IMPORT="import com.stash.core.ui.caratulas.CaratulasTransitionBox"
OUT=".sync-aid-out.log"
: > "$OUT"

log() { echo "[sync-aid] $*" | tee -a "$OUT"; }
trap 'log "FAILED at line $LINENO: $BASH_COMMAND (rc=$?)"' ERR

WS="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/.." && pwd)}"
cd "$WS" || { log "ERROR: no workspace"; exit 1; }

git config user.name "japonxdantetodo1423"
git config user.email "japonxdantetodo1423@users.noreply.github.com"

log "workspace HEAD = $(git rev-parse --short HEAD) ($(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo detached))"

# ── Step 1: pending compile fixes (idempotent) ────────────────────────────────
if [ -f "$NP_FILE" ] && ! grep -qF "$NP_IMPORT" "$NP_FILE"; then
    python3 - "$NP_FILE" "$NP_IMPORT" <<'PYEOF'
import sys
p, imp = sys.argv[1], sys.argv[2]
s = open(p, encoding="utf-8").read()
lines = s.split("\n")
# Insert after the last existing import of com.stash.core.ui.*, else at the end
# of the import block.
anchor = -1
for i, l in enumerate(lines):
    if l.startswith("import com.stash.core.ui."):
        anchor = i
if anchor < 0:
    for i, l in enumerate(lines):
        if l.startswith("import "):
            anchor = i
            break
    while anchor + 1 < len(lines) and lines[anchor + 1].startswith("import "):
        anchor += 1
lines.insert(anchor + 1, imp)
open(p, "w", encoding="utf-8").write("\n".join(lines))
print("[sync-aid] import added after line", anchor + 1)
PYEOF
    RC=$?
    if [ "$RC" -ne 0 ]; then log "ERROR: import patch failed (rc=$RC)"; exit 1; fi
    git add "$NP_FILE"
    git commit -q -m "fix(caratulas): restore missing CaratulasTransitionBox import in NowPlayingScreen

Root cause of the 6 red CI checks on e607d75 (2026-12-17): the import of
com.stash.core.ui.caratulas.CaratulasTransitionBox was lost in a merge, so
feature:nowplaying failed to compile — Build debug APK, Build release APK (R8),
Compile all unit tests, All module unit tests, CodeQL Analyze and the v10
workflow all failed on this single unresolved reference." || { log "ERROR: fix commit failed"; exit 1; }
    log "step 1: import fix committed"
else
    log "step 1: import already present — skipped"
fi

# ── Step 2: upstream merge into the carátulas branch ───────────────────────
git remote add upstream https://github.com/rawnaldclark/Stash.git 2>/dev/null || \
    git remote set-url upstream https://github.com/rawnaldclark/Stash.git
# Clear the checkout action's Authorization extraheader for the upstream fetch:
# it is scoped to this fork and can make cross-repo fetches fail.
git -c http.https://github.com/.extraheader= fetch -q upstream master \
    || { log "ERROR: fetch upstream master failed"; git ls-remote upstream master || true; exit 1; }
git fetch -q origin "$BRANCH" || { log "ERROR: fetch origin failed"; exit 1; }

UP="$(git rev-parse upstream/master)"
log "upstream/master = $UP"

if git merge-base --is-ancestor "$UP" HEAD; then
    log "upstream/master already merged — syncing working tree to branch tip"
    TIP="$(git rev-parse "origin/$BRANCH")"
    git checkout -f "$TIP" >/dev/null 2>&1 || true
    log "done (already synced at $(git rev-parse --short "$TIP"))"
    exit 0
fi

log "merging $UP into $BRANCH (no force push)"
if git merge --no-ff --no-edit -m "Sync: merge upstream/master (${UP:0:9}) into $BRANCH — sync carátulas 1" "$UP"; then
    log "clean merge"
else
    CONFLICTS="$(git diff --name-only --diff-filter=U)"
    log "merge reported conflicts: ${CONFLICTS//$'\n'/ ; }"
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
        if [ "$RC" -ne 0 ]; then log "ERROR: resolution failed (rc=$RC) — aborting merge"; git merge --abort; exit 1; fi
        git add -A
        git commit --no-edit || { log "ERROR: merge commit failed"; exit 1; }
        log "conflict resolved — both sides preserved"
    else
        log "ERROR: unexpected conflict set — aborting merge, nothing pushed"
        git merge --abort
        exit 1
    fi
fi

if git push origin "HEAD:$BRANCH" 2>/tmp/sync-aid-push.err; then
    log "pushed commits to $BRANCH"
else
    git fetch -q origin "$BRANCH"
    if [ "$(git rev-parse "origin/$BRANCH^{tree}")" = "$(git rev-parse HEAD^{tree})" ]; then
        log "a concurrent run already pushed an equivalent merge — continuing"
    else
        log "ERROR: push failed:"; cat /tmp/sync-aid-push.err | tee -a "$OUT"; exit 1
    fi
fi

# ── Step 3: master sync (non-fatal) ─────────────────────────────────────────
# The fork master must also carry upstream master (Josué's standing sync order,
# 2026-12-24). The merge is upstream-only: it brings NO carátulas/smart-radio code —
# master's own 13 commits stay on top. The merge commit is pushed to a dedicated
# branch (sync/master-merge-20261225); merging it into master happens via a fork-
# internal PR afterwards, so master's CI runs and nothing touches upstream.
# Non-fatal: if this step fails, the branch build above still proceeds.
git fetch -q origin master || log "WARN: fetch origin master failed — master sync skipped"
if git rev-parse -q --verify "origin/master" >/dev/null; then
    git checkout -q -B syncwork "origin/master"
    if git merge-base --is-ancestor "$UP" "origin/master"; then
        log "master: upstream already merged — skipped"
    elif git merge --no-ff --no-edit -m "Sync: merge upstream/master (${UP:0:9}) into fork master — sync 3" "$UP"; then
        if git push origin "syncwork:refs/heads/sync/master-merge-20261225" 2>>/tmp/sync-aid-push.err; then
            log "master: merge commit pushed to sync/master-merge-20261225 (PR → master next, no direct push)"
        else
            log "WARN: master merge push failed — master sync via PR #23 remains"
        fi
    else
        log "WARN: upstream merge into master conflicted — aborted, nothing pushed; master keeps PR #23"
        git merge --abort 2>/dev/null || true
    fi
else
    log "WARN: origin/master unavailable — master sync skipped"
fi

# ── Step 4: back to the branch tip and sync the working tree ────────────────
git fetch -q origin "$BRANCH"
NEW="$(git rev-parse "origin/$BRANCH")"
log "branch tip now $(git rev-parse --short "$NEW") — syncing working tree so the build uses the synced code"
git checkout -f "$NEW" >/dev/null 2>&1 || true
log "done — the build continues on the synced tree"
exit 0
