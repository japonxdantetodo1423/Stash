#!/usr/bin/env bash
# ── Fork sync aid — radio & transiciones (v6, 2026-12-26) ────────────────────────
# Runs ONLY inside japonxdantetodo1423/Stash CI (workflow sync-aid-radio.yml).
#
# Real two-parent merge of upstream master into the branch this run checks out:
#   * feat/smart-radio, feat/smart-radio-hybrid, feat/smart-radio-independent:
#       the 3 expected conflicts are resolved keeping BOTH sides (upstream
#       block first, the branch's block right after — union) in:
#         core/media/.../PlayerRepositoryImpl.kt        (constructor params:
#             upstream's tidalApp + the branch's smartRadio engine coexist)
#         feature/settings/.../SettingsPlaybackScreen.kt (imports coexist)
#         feature/settings/src/main/res/values/strings.xml (string blocks coexist)
#   * transiciones: the 2 expected conflicts in NowPlayingScreen.kt — the
#       import block keeps both sides; the cover hand-over keeps the branch's
#       CaratulasTransitionBox wrapper and takes upstream's single shown
#       cover source (`shownArt`) in the CoverKey, so nothing of either side
#       is dropped.
#   * .github/workflows stays on the fork's own version: GITHUB_TOKEN inside
#     Actions can never push changes to .github/workflows/* (hard GitHub rule,
#     proven at v5: "refusing to allow a GitHub App to create or update
#     workflow ... without workflows permission"). Upstream workflow changes
#     are listed in the persisted report for manual adoption.
#   * Every run persists its full report to ci/build-logs via git plumbing.
#   * No force push, nothing discarded, nothing pushed to the upstream repo.
#   * Composite actions under .github/actions are NOT workflows: upstream's
#     setup-ndk action and its setup-mornye-rust update are adopted normally.
set -uo pipefail

BRANCH="${SYNC_BRANCH:-${GITHUB_REF_NAME:-}}"
case "$BRANCH" in
  feat/smart-radio|feat/smart-radio-hybrid|feat/smart-radio-independent)
    MODE="union"
    EXPECTED_CONFLICTS="core/media/src/main/kotlin/com/stash/core/media/PlayerRepositoryImpl.kt feature/settings/src/main/kotlin/com/stash/feature/settings/SettingsPlaybackScreen.kt feature/settings/src/main/res/values/strings.xml"
    MERGE_TAG="sync radio"
    ;;
  transiciones)
    MODE="transiciones"
    EXPECTED_CONFLICTS="feature/nowplaying/src/main/kotlin/com/stash/feature/nowplaying/NowPlayingScreen.kt"
    MERGE_TAG="sync transiciones"
    ;;
  *)
    log "ERROR: branch not allowed for sync-aid: '$BRANCH'"; exit 1
    ;;
esac

OUT=".sync-aid-out.log"
: > "$OUT"
REPORT_SENT=0
WF_DIFF=""
MERGED_STAT=""

log() { echo "[sync-aid] $*"; }

# Keep the fork's own workflows in the merge result: GITHUB_TOKEN (a GitHub App
# token) is refused by GitHub when a push creates or updates any workflow file.
restore_workflows() {
    if git diff --quiet HEAD -- .github/workflows 2>/dev/null; then
        return 0
    fi
    git checkout HEAD -- .github/workflows/
    git clean -fq -- .github/workflows/
    WF_DIFF=$(git diff --name-status "$(git merge-base HEAD "$UP")" "$UP" -- .github/workflows 2>/dev/null || true)
    log "workflows kept on the fork's own version — upstream workflow changes recorded in the report for manual adoption"
}

send_report() {
    RC=$?
    if [ "$REPORT_SENT" -eq 1 ]; then return 0; fi
    REPORT_SENT=1
    {
        echo "sync-aid v6 ($BRANCH, mode=$MODE) report — exit rc=$RC — $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
        echo "HEAD=$(git rev-parse HEAD 2>/dev/null) ref=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo detached)"
        echo "--- script output ---"
        cat "$OUT" 2>/dev/null
        if [ -n "$MERGED_STAT" ]; then
            echo "--- upstream code changes fully merged (everything except .github/workflows) ---"
            echo "$MERGED_STAT"
        fi
        if [ -n "$WF_DIFF" ]; then
            echo "--- upstream .github/workflows changes NOT adopted (GITHUB_TOKEN in Actions cannot push workflow files; adopt manually with a workflows-scoped token if wanted) ---"
            echo "$WF_DIFF"
        fi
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
    git update-index --add --cacheinfo "100644,$BLOB,ci-logs/sync-aid-$BRANCH.txt" || return 0
    TREE="$(git write-tree)"
    if [ -n "$BASE" ]; then
        COMMIT="$(git commit-tree "$TREE" -p "$BASE" -m "sync-aid v6 report $BRANCH rc=$RC (${GITHUB_RUN_ID:-local})")"
    else
        COMMIT="$(git commit-tree "$TREE" -m "sync-aid v6 report $BRANCH rc=$RC (${GITHUB_RUN_ID:-local})")"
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

log "workspace HEAD = $(git rev-parse --short HEAD) ($(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo detached)) branch=$BRANCH mode=$MODE"

# ── Step 1: fetch upstream master without fork-scoped credentials ────────────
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
    log "upstream/master already merged into $BRANCH — nothing to do (tip $(git rev-parse --short HEAD))"
    exit 0
fi

MERGE_MSG="Sync: merge upstream/master (${UP:0:9}) into $BRANCH — $MERGE_TAG"
log "merging $UP into $BRANCH (real two-parent merge, no force push)"
if git merge --no-ff --no-commit "$UP" 2>>"$OUT"; then
    log "clean merge — finishing it"
    restore_workflows
    git commit -q -m "$MERGE_MSG" || { log "ERROR: merge commit failed"; exit 1; }
    log "clean merge committed"
else
    CONFLICTS="$(git diff --name-only --diff-filter=U | sort | tr '\n' ' ')"
    CONFLICTS="${CONFLICTS% }"
    log "merge reported conflicts: ${CONFLICTS//$' '/ ; }"
    if [ "$CONFLICTS" = "$EXPECTED_CONFLICTS" ]; then
        python3 - "$MODE" <<'PYEOF'
import re
import sys

mode = sys.argv[1]

pat = re.compile(r"<<<<<<< [^\n]*\n(.*?)=======\n(.*?)>>>>>>> [^\n]*\n", re.S)

if mode == "union":
    FILES = [
        "core/media/src/main/kotlin/com/stash/core/media/PlayerRepositoryImpl.kt",
        "feature/settings/src/main/kotlin/com/stash/feature/settings/SettingsPlaybackScreen.kt",
        "feature/settings/src/main/res/values/strings.xml",
    ]
    for p in FILES:
        s = open(p, encoding="utf-8").read()
        # Keep BOTH sides: upstream's block first, then the branch's block.
        s2 = pat.sub(lambda m: m.group(2) + m.group(1), s)
        if "<<<<<<<" in s2 or ">>>>>>>" in s2:
            raise SystemExit("ERROR: markers remain after resolution in " + p)
        open(p, "w", encoding="utf-8").write(s2)
        print("[sync-aid] resolved keeping both sides: " + p)
else:
    p = "feature/nowplaying/src/main/kotlin/com/stash/feature/nowplaying/NowPlayingScreen.kt"
    s = open(p, encoding="utf-8").read()

    RESOLVED_NP = (
        "                                                // The cover hand-over (rama `transiciones`): the big art\n"
        "                                                // hands the cover over with the global transition too —\n"
        "                                                // over the crossfade's own duration, while crossfade is\n"
        "                                                // on and the in-app switch allows it; otherwise the swap\n"
        "                                                // is the plain one, as before. The key carries both art\n"
        "                                                // sources, so a leaving face keeps the leaving song's\n"
        "                                                // cover through the blend. Source of the shown cover in\n"
        "                                                // step with upstream: the single `shownArt` field.\n"
        "                                                CaratulasTransitionBox(\n"
        "                                                    target = CoverKey(track?.albumArtPath, track?.shownArt),\n"
        "                                                    transition = caratulasRuntime.transition,\n"
        "                                                    durationMs = caratulasRuntime.durationMs,\n"
        "                                                    active = caratulasRuntime.active,\n"
    )

    def resolve(m):
        ours, theirs = m.group(1), m.group(2)
        if "CaratulasTransitionBox(" in ours:
            # The cover hand-over: keep the branch's transition wrapper and
            # take upstream's single shown-cover source (shownArt). The common
            # tail after the markers (modifier, the content lambda with the
            # inner AlbumArtSection) closes the call, so both designs coexist.
            return RESOLVED_NP
        # The import block: keep both sides (upstream's imports, then the
        # branch's CaratulasTransitionBox import).
        return theirs + ours

    s2 = pat.sub(resolve, s)
    if "<<<<<<<" in s2 or ">>>>>>>" in s2:
        raise SystemExit("ERROR: markers remain after resolution in " + p)
    open(p, "w", encoding="utf-8").write(s2)
    print("[sync-aid] resolved keeping both sides: " + p)
PYEOF
        RC=$?
        if [ "$RC" -ne 0 ]; then log "ERROR: resolution failed (rc=$RC) — aborting merge"; git merge --abort; exit 1; fi
        restore_workflows
        git add -A
        git commit -q -m "$MERGE_MSG" || { log "ERROR: merge commit failed"; exit 1; }
        log "conflicts resolved keeping both sides — merge committed"
    else
        log "ERROR: unexpected conflict set (expected: $EXPECTED_CONFLICTS) — aborting merge, nothing pushed"
        git merge --abort
        exit 1
    fi
fi

MERGED_STAT=$(git diff --stat "$(git merge-base HEAD "$UP")" "$UP" -- . ':(exclude).github/workflows' 2>/dev/null | tail -1 || true)

if git push origin "HEAD:$BRANCH" 2>>"$OUT"; then
    log "pushed the merge to $BRANCH (tip $(git rev-parse --short HEAD))"
else
    git fetch -q origin "$BRANCH"
    if [ "$(git rev-parse "origin/$BRANCH^{tree}")" = "$(git rev-parse HEAD^{tree})" ]; then
        log "a concurrent run already pushed an equivalent merge — continuing"
    else
        log "ERROR: push failed:"; tail -5 "$OUT"; exit 1
    fi
fi

log "done — $BRANCH now contains upstream master ${UP:0:9} plus every branch change (nothing discarded)"