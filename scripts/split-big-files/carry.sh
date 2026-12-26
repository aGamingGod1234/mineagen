#!/bin/bash
# carry.sh [CUT [SPEC...]] : brings your branch over the split of the big files (see split.py). Run it in your own checkout,
# on your own branch, with nothing uncommitted. It never pushes.
# CUT = the commit that made the split; without it, the one on origin/main is taken. Its parent is the same program unsplit.
# 1. merges that parent (an ordinary merge: conflicts here are real ones, yours to solve, then run this again);
# 2. splits your version by the same lists; 3. merges CUT, with every file the split writes taken from step 2, never from a text merge.
# So your changes land in the file their code moved to. It ends by naming what of yours is new and on no list: that stayed in the big file.
# If anything is not as it should be it says so and puts your branch back where it was.
set -euo pipefail
stop(){ echo "STOP: $*"; exit 1; }
# git's shared memory of solved conflicts stays out of this: what it noted here would be offered to other checkouts
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=rerere.enabled GIT_CONFIG_VALUE_0=false
T=$(cd "$(dirname "$0")"; pwd)
if [ $# = 0 ]; then
  FIRST=src/main/java/dev/agaminggod/mineagen/server/runtime/controller/TravelMoves.java
  set -- "$(git log --diff-filter=A --format=%H origin/main -- "$(git rev-parse --show-toplevel)/$FIRST" | tail -1)"
  [ -n "$1" ] || stop "origin/main is not split yet as far as this checkout knows (git fetch first)"
fi
CUT=$(git rev-parse --verify -q "$1^{commit}") || stop "no such commit here: $1 (git fetch first)"; shift
SPECS=("$@"); [ $# -gt 0 ] || SPECS=("$T/travel.cut" "$T/dig.cut" "$T/screen.cut")
cd "$(git rev-parse --show-toplevel)"
SUBJECT="Bring this branch over the cut of the big files"
if OPEN=$(git rev-parse -q --verify MERGE_HEAD); then
  [ "$OPEN" = "$CUT" ] || stop "a merge of yours is still open here: finish it first"
  [ "$(head -1 "$(git rev-parse --git-path MERGE_MSG)")" != "$SUBJECT" ] || stop "only the clashing texts are left: solve them, git add them, git commit --no-edit"
  stop "an earlier run was broken off half way. Do not commit it: git merge --abort, then run this again"
fi
[ -z "$(git status --porcelain --untracked-files=no)" ] || stop "commit your work first"
! git merge-base --is-ancestor $CUT HEAD || { echo "already past the cut"; exit 0; }
PIECES=(); for l in "${SPECS[@]}"; do d=$(dirname "$(awk '$1=="FILE"{print $2}' "$l")"); for p in $(awk '$1=="PIECE"||$1=="STATIC"{print $2}' "$l"); do PIECES+=("$d/$p.java"); done; done
for p in "${PIECES[@]}"; do [ ! -e "$p" ] && [ ! -L "$p" ] || stop "$p is already in your checkout and the cut would write over it: move it away first"; done
# neither merge may write over a file of yours that git does not know, also not one it ignores
LOST=$(comm -13 <(git ls-files | sort) <(git ls-tree -r --name-only $CUT | sort) | while read -r f; do [ ! -e "$f" ] && [ ! -L "$f" ] || echo "$f"; done)
[ -z "$LOST" ] || stop "in your checkout, unknown to git, and main has a file of that name: move away first:" $LOST
# every step says "|| exit 1" itself: bash does not stop at a failed step inside a function that is asked with ||
cutin(){ # DIR COMMIT : prints a commit on top of COMMIT that holds its cut version; DIR is a clean checkout of COMMIT
  ( cd "$1" || exit 1; python3 -B "$T/split.py" . "${SPECS[@]}" >&2 || exit 1; git add -u src coordinator scripts || exit 1
    for p in "${PIECES[@]}"; do [ ! -f "$p" ] || git add -f "$p" || exit 1; done
    [ -z "$(git diff --name-only)" ] || { echo "the cut wrote outside src, coordinator and scripts" >&2; exit 1; }
    TREE=$(git write-tree) && git commit-tree $TREE -p $2 -m "Cut as on main" || exit 1 ) ; }
W=$(mktemp -d); trap 'git worktree remove --force "$W/t" 2>/dev/null || true; rm -rf "$W"' EXIT
# is CUT what the script makes of its parent? A hand fix in it would otherwise be lost without a word.
git worktree add -q --detach "$W/t" $CUT^; python3 -B "$T/split.py" --unlisted "$W/t" "${SPECS[@]}" | sort > "$W/theirs"
FRESH=$(cutin "$W/t" $CUT^ 2>"$W/log") || { cat "$W/log"; stop "the script does not go through on the cut's own parent"; }
HAND=$(git diff --name-only $FRESH $CUT | grep -v '\.md$' || true)
[ -z "$HAND" ] || stop "the cut's commit holds more than the script writes, tell its lane:" $HAND
git merge-base --is-ancestor $CUT^ HEAD || git merge -q --no-edit $CUT^ || stop "main does not merge into your branch by itself: finish that merge as you would any other, commit, run this again"
MINE=$(git rev-parse HEAD)
back(){ git reset -q --hard $MINE; stop "$*. Your branch is back at $(git rev-parse --short $MINE)"; }
# your version is cut in the side checkout too, so nothing lying around in yours can be written over
git -C "$W/t" reset -q --hard $MINE; git -C "$W/t" clean -fdqx
python3 -B "$T/split.py" --unlisted "$W/t" "${SPECS[@]}" | sort > "$W/yours"
X=$(cutin "$W/t" $MINE 2>"$W/log") || { cat "$W/log"; stop "the script does not go through on your version. Main is merged in, nothing is cut: tell the cut's lane"; }
cat "$W/log"
git merge -q --no-commit --no-ff $CUT >"$W/merge" 2>&1 || true
[ "$(git rev-parse -q --verify MERGE_HEAD || true)" = "$CUT" ] || { cat "$W/merge"; back "git refused the merge"; }
{ git diff --no-renames --name-only $CUT^ $CUT; git diff --no-renames --name-only $MINE $X; } | sort -u | grep -v '\.md$' > "$W/files"
while read -r f; do
  if git cat-file -e "$X:$f" 2>/dev/null; then git checkout -q $X -- "$f"; else git rm -qf --ignore-unmatch -- "$f"; fi || back "could not write $f"
done < "$W/files"
MSG="$SUBJECT

Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>"
named(){ local n; n=$(comm -13 "$W/theirs" "$W/yours"); [ -z "$n" ] || { echo "new in your branch and on no list, so it stayed in the big file (move it yourself if it belongs to a new one):"; echo "$n" | sed 's/^/  /'; }; }
LEFT=$(git diff --name-only --diff-filter=U)
if [ -n "$LEFT" ]; then
  echo "$MSG" > "$(git rev-parse --git-path MERGE_MSG)"
  [ -z "$(echo "$LEFT" | grep -v '\.md$' || true)" ] || back "a conflict the cut does not explain: $LEFT"
  named; echo "only these texts are left for you: solve them, git add them, git commit --no-edit. (git merge --abort goes back.)"; echo "$LEFT"; exit 1
fi
# all but the texts must now be exactly your version, cut
ODD=$(git diff --cached --no-renames --name-only $X | grep -v '\.md$' || true); git diff --quiet && [ -z "$ODD" ] || back "not the same as your version cut: $ODD"
git commit -q -m "$MSG" || back "the commit did not go through"
named
echo "done: $(git rev-parse --short HEAD). Your own changes against the cut:"; git diff --stat $CUT HEAD | tail -25
