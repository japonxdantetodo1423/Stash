#!/usr/bin/env bash
# ── Fork sync aid v4 (one-shot, 2026-12-25) ──────────────────────────────────────────
# Runs ONLY inside the "Build APK (carátulas unificadas)" workflow of
# japonxdantetodo1423/Stash.
#
# v4 fixes v3's single failure: when merging by SHA, git writes the conflict's end
# marker as the SHA, not "upstream/master"; the resolution regex now accepts any
# marker text. The log() helper no longer tees (the Gradle hook already captures
# stdout into the same report file, which duplicated every line).
#
# Behavior (unchanged from v3):
#   * Upstream fetch without fork-scoped credentials (credential.helper and
#     extraheader cleared), with a separate anonymous clone as fallback.
#   * Every run persists its full report to ci/build-logs via git plumbing.
#   * Idempotent carátulas compile fix (missing CaratulasTransitionBox import in
#     NowPlayingScreen.kt — root cause of the 6 red CI checks on e607d75).
#   * Real two-parent merge of upstream master into configuracion-mas-transiciones:
#     no force push, nothing discarded (the known StashPlaybackService.kt conflict is
#     resolved keeping BOTH sides), no writes to the upstream repository.
#   * Stages the fork-master sync (upstream-only merge, no features) on
#     sync/master-merge-20261225 for a later fork-internal PR. Non-fatal.
#   * Syncs the working tree to the new branch tip so the same CI run builds the
#     synced code.
set -uo pipefail

BRANCH="configuracion-mas-transiciones"
EXPECTED_CONFLICT="core/media/src/main/kotlin/com/stash/core/media/service/StashPlaybackService.kt"
NP_FILE="feature/nowplaying/src/main/kotlin/com/stash/feature/nowplaying/NowPlayingScreen.kt"
NP_IMPORT="import com.stash.core.ui.caratulas.CaratulasTransitionBox"
OUT=".sync-aid-out.log"
: > "$OUT"
REPORT_SENT=0

log() { echo "[sync-aid] $*"; }

send_report() {
    RC=$?
    if [ "$REPORT_SENT" -eq 1 ]; then return 0; fi
    REPORT_SENT=1
    {
        echo "sync-aid v4 report — exit rc=$RC — $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
        echo "HEAD=$(git rev-parse HEAD 2>/dev/null) ref=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo detached)"
        echo "--- script output ---"
        cat "$OUT" 2>/dev/null
    } > /tmp/sync-aid-report.txt 2>&1
    BLOB="$(git hash-object -w /tmp/sync-aid-report.txt 2>/dev/null)" || return 0
    export GIT_INDEX_FILE=/tmp/sync-aid-index
    rm -f "$GIT_INDEX_FILE"
    BASE="$(git rev-parse -q --verify refs/remotes/origin/ci/build-logs)"
    if [ -n "$BASE" ]; then
        git read-tree "$BASE" 2>/dev/null || git read-tree --empty
    else
        git read-tree --empty
    fi
    git update-index --add --cacheinfo "100644,$BLOB,ci-logs/sync-aid-report.txt" || return 0
    TREE="$(git write-tree)"
    if [ -n "$BASE" ]; then
        COMMIT="$(git commit-tree "$TREE" -p "$BASE" -m "sync-aid v4 report rc=$RC (${GITHUB_RUN_ID:-local})")"
    else
        COMMIT="$(git commit-tree "$TREE" -m "sync-aid v4 report rc=$RC (${GITHUB_RUN_ID:-local})")"
    fi
    unset GIT_INDEX_FILE
    git push -q origin "$COMMIT:refs/heads/ci/build-logs" 2>>"$OUT" \
        && echo "[sync-aid] report pushed to ci/build-logs" \
        || echo "[sync-aid] WARN: report push failed"
    return 0
}
trap send_report EXIT

WS="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/.." && pwd)}"
cd "$WS" || { log "ERROR: no workspace"; exit 1; }

git config user.name "japonxdantetodo1423"
git config user.email "japonxdantetodo1423@users.noreply.github.com"

log "workspace HEAD = $(git rev-parse --short HEAD) ($(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo detached))"

# ── Step 1: pending compile fixes (idempotent) ──────────────────────────────────
if [ -f "$NP_FILE" ] && ! grep -qF "$NP_IMPORT" "$NP_FILE"; then
    python3 - "$NP_FILE" "$NP_IMPORT" <<'PYEOF'
import sys
p, imp = sys.argv[1], sys.argv[2]
s = open(p, encoding="utf-8").read()
lines = s.split("\n")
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
    git commit -q -m "fix(caratulas): restore missing CaratulasTransitionBox import in NowPlayingScreen\n\nRoot cause of the 6 red CI checks on e607d75 (2026-12-17): the import of\ncom.stash.core.ui.caratulas.CaratulasTransitionBox was lost in a merge, so\nfeature:nowplaying failed to compile — Build debug APK, Build release APK (R8),\nCompile all unit tests, All module unit tests, CodeQL Analyze and the v10\nworkflow all failed on this single unresolved reference." || { log "ERROR: fix commit failed"; exit 1; }
    log "step 1: import fix committed ($(git rev-parse --short HEAD))"
else
    log "step 1: import already present — skipped"
fi

# ── Step 2: upstream merge into the carátulas branch ────────────────────────
git remote add upstream https://github.com/rawnaldclark/Stash.git 2>/dev/null || \
    git remote set-url upstream https://github.com/rawnaldclark/Stash.git

UP=""
# Attempt 1: anonymous fetch with every credential mechanism cleared.
if git -c credential.helper= -c http.https://github.com/.extraheader= fetch upstream master 2>>"$OUT"; then
    UP="$(git rev-parse FETCH_HEAD^{commit})" && log "upstream fetched directly: $UP"
fi
# Attempt 2: fully separate anonymous clone, then fetch from that local path.
if [ -z "$UP" ]; then
    log "direct anonymous fetch failed — falling back to a separate anonymous clone"
    rm -rf /tmp/up-clone
    if git clone -q --filter=blob:none --single-branch --branch master \
            https://github.com/rawnaldclark/Stash.git /tmp/up-clone 2>>"$OUT"; then
        if git fetch -q /tmp/up-clone master 2>>"$OUT"; then
            UP="$(git rev-parse FETCH_HEAD^{commit})" && log "upstream fetched via clone: $UP"
        fi
    fi
fi
if [ -z "$UP" ]; then
    log "ERROR: could not fetch upstream master by any route"
    exit 1
fi
git update-ref refs/remotes/upstream/master "$UP"
git fetch -q origin "$BRANCH" || { log "ERROR: fetch origin failed"; exit 1; }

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
# v4: the end marker is the merged ref name (a SHA here), accept any text.
pat = re.compile(r"<<<<<<< [^\n]*\n(.*?)=======\n(.*?)>>>>>>> [^\n]*\n", re.S)

def resolve(m):
    ours, theirs = m.group(1), m.group(2)
    # Keep BOTH sides: upstream's block first, then the carátulas block.
    return theirs + ours

s2 = pat.sub(resolve, s)
if "<<<<<<<" in s2 or ">>>>>>>>" in s2:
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

if git push origin "HEAD:$BRANCH" 2>>"$OUT"; then
    log "pushed commits to $BRANCH"
else
    git fetch -q origin "$BRANCH"
    if [ "$(git rev-parse "origin/$BRANCH^{tree}")" = "$(git rev-parse HEAD^{tree})" ]; then
        log "a concurrent run already pushed an equivalent merge — continuing"
    else
        log "ERROR: push failed:"; tail -5 "$OUT"; exit 1
    fi
fi

# ── Step 3: master sync (non-fatal) ────────────────────────────────────────
git fetch -q origin master || log "WARN: fetch origin master failed — master sync skipped"
if git rev-parse -q --verify "origin/master" >/dev/null; then
    git checkout -q -B syncwork "origin/master"
    if git merge-base --is-ancestor "$UP" "origin/master"; then
        log "master: upstream already merged — skipped"
    elif git merge --no-ff --no-edit -m "Sync: merge upstream/master (${UP:0:9}) into fork master — sync 3" "$UP"; then
        if git push origin "syncwork:refs/heads/sync/master-merge-20261225" 2>>"$OUT"; then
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
