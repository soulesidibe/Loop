#!/bin/sh
# Loop before_run hook: makes sure the workspace (the current directory) is the
# worktree of the branch loop/<workspace key>, with the .loop/issues/ folder left
# out. See docs/workspaces.md.
#
# Self healing: runs worktree-after-create.sh first, which does nothing when the
# workspace already is a worktree. Never resets or cleans: a branch switch that
# would lose local changes fails the hook, and with it the attempt.
#
# A branch switch lists the other worktrees, so it runs under the lock of
# worktree-lock.sh. The lock is taken after worktree-after-create.sh returns,
# never around it: that hook takes the same lock.
#
# A workspace Loop made a clone of the project (workspace.git: clone) is left as it
# is: Loop's own git checks it out on the branch and hides .loop/issues/ before
# every attempt (Loop-304), so this hook stops there and runs no git in it.
set -eu

: "${LOOP_WORKFLOW:?LOOP_WORKFLOW is not set}"
: "${LOOP_WORKSPACE_KEY:?LOOP_WORKSPACE_KEY is not set}"

# Loop-304: in clone mode Loop's own git puts the clone on loop/<key> with the
# sparse pattern before this hook, and sets LOOP_WORKSPACE_GIT=clone. Exit here
# without inspecting .git or running git in the workspace.
if [ "${LOOP_WORKSPACE_GIT:-}" = clone ]; then
    exit 0
fi

sh "$(dirname "$0")/worktree-after-create.sh"

. "$(dirname "$0")/worktree-lock.sh"

workspace=$(pwd -P)
repo=$(cd "$(dirname "$LOOP_WORKFLOW")" && pwd -P)
if is_clone "$workspace" "$repo"; then
    exit 0
fi

# Defense in depth when invoked without LOOP_WORKSPACE_GIT: never fall through
# to the worktree checkout on a folder or symlink .git (for example a clone that
# is_clone refused between worktree-after-create.sh and this check).
if [ ! -f "$workspace/.git" ] || [ -L "$workspace/.git" ]; then
    echo "loop: $workspace has no worktree .git file and is not a clone of $repo" >&2
    exit 1
fi

branch="loop/$LOOP_WORKSPACE_KEY"
current=$(git symbolic-ref --quiet --short HEAD || true)
if [ "$current" != "$branch" ]; then
    loop_lock_take "$(common_dir .)"
    git checkout --quiet "$branch"
    loop_lock_release
fi

if ! git sparse-checkout list 2>/dev/null | grep -qxF '!/.loop/issues/'; then
    git sparse-checkout set --no-cone '/*' '!/.loop/issues/'
fi
