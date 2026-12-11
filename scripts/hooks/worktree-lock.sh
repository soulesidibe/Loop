# Sourced by Loop's worktree hooks, never run on its own. See docs/workspaces.md.
#
# Parallel hooks on one repository share its common git folder: `git worktree add`
# writes .git/worktrees/<name>/commondir with a plain create then write, and a git
# in another hook that lists the worktrees in between dies on the empty file. The
# first `sparse-checkout set` also writes the shared .git/config. So the hooks run
# the steps that change or list the shared worktree metadata under one lock,
# loop-worktree-hooks.lock in the common git folder, and the per worktree work
# (read-tree, the checkout of files) outside it.
#
# The lock is a folder made with mkdir, which only one process can win, with the
# holder's PID in a pid file inside. A waiter gives up after
# $LOOP_HOOK_LOCK_TIMEOUT seconds (20 by default), under Loop's hook timeout, and
# takes over a stale lock: one whose PID is dead, whose pid file is older than 2
# minutes (longer than any hook may run), or that has had no PID for 5 seconds.
# Takeovers go one at a time behind a second folder, <lock>.takeover, and check
# again under it that the lock is still the stale one before moving it aside, so
# a waiter never moves a lock that another hook has just taken. The lock is
# released on exit, so a failing step still frees it, and the step's exit code
# is kept. A hook killed with SIGKILL leaves a stale lock, which the next hook
# takes over.
#
# Never take the lock while calling another hook that takes it: the child would
# wait on its live parent until the timeout.
#
# A workspace that is a clone of the project (workspace.git: clone, bl-28) shares
# nothing with the project but its objects, read only, so the hooks take no lock
# for it, except for the worktree prune of before_remove, which runs in the
# project, and run no git in it (Loop-304): see is_clone.
#
# Every variable and function here starts with loop_lock_, except common_dir,
# has_own_git_dir and is_clone, whose own variables and helpers start with loop_clone_.

loop_lock=
loop_lock_guard=

# The real path of a repository's common git folder, shared by all its worktrees.
common_dir() {
    (cd "$1" && cd "$(git rev-parse --git-common-dir)" && pwd -P)
}

# True when the worktree $1 has a git folder of its own, other than the common git
# folder $2, as a linked worktree has. A .git file naming the project's own git
# folder (gitdir: <project>/.git) does not.
has_own_git_dir() {
    loop_clone_gitdir=$(git -C "$1" rev-parse --absolute-git-dir 2>/dev/null) || return 1
    loop_clone_gitdir=$(cd "$loop_clone_gitdir" 2>/dev/null && pwd -P) || return 1
    [ -n "$loop_clone_gitdir" ] && [ "$loop_clone_gitdir" != "$2" ]
}

# True when the folder $1 is a clone Loop made of the repository $2: its .git is a
# folder, not a symlink, whose objects/info/alternates (a regular file, not a
# symlink) names the object folder of $2 on a line, trimmed, that does not start
# with #. That is the test of Loop's WorkspaceClones.state. More refusals come on
# top, since git follows them to another repository even with GIT_DIR and
# GIT_COMMON_DIR set, and would write its refs or config (bl-253):
# - a commondir file, which git's ref store reads itself;
# - a symlink at the top of .git (config, refs, packed-refs, HEAD, index, ...) or
#   anywhere under refs/, logs/ or info/;
# - an extensions.refStorage other than files or reftable: a value such as
#   files://<project>/.git puts the ref store in the project. It is read from the
#   clone's config file only, without includes, as git reads extensions;
# - a regular file with more than one link at the top of .git or under logs/: a
#   hard link into the project's git folder.
# Runs git in $2 only, never in $1, and the hooks run no git in a clone at all
# (Loop-304): Loop's own git checks a clone out on its branch with its sparse
# pattern. The main checkout and a clone of another repository are not clones of $2.
#
# Loop-304: a refusal prints its reason on stderr, `loop: <folder> is not a clone
# of <repository>: <reason>`. A folder with no .git, or a .git file as a linked
# worktree has, is no clone either, and returns 1 without a word: the worktree path
# of the hooks takes it.
is_clone() {
    if [ ! -e "$1/.git" ] && [ ! -L "$1/.git" ]; then
        return 1
    fi
    if [ -f "$1/.git" ] && [ ! -L "$1/.git" ]; then
        return 1
    fi
    if [ -L "$1/.git" ] || [ ! -d "$1/.git" ]; then
        loop_clone_refuse "$1" "$2" ".git is a symbolic link or not a folder"
        return 1
    fi
    if [ -e "$1/.git/commondir" ] || [ -L "$1/.git/commondir" ]; then
        loop_clone_refuse "$1" "$2" "it has a .git/commondir"
        return 1
    fi
    loop_clone_links=$(find "$1/.git" -maxdepth 1 -type l -print) || {
        loop_clone_refuse "$1" "$2" "cannot list $1/.git"
        return 1
    }
    if [ -n "$loop_clone_links" ]; then
        loop_clone_refuse "$1" "$2" "symbolic link in .git: $(loop_clone_first "$loop_clone_links")"
        return 1
    fi
    for loop_clone_sub in refs logs info; do
        [ -d "$1/.git/$loop_clone_sub" ] || continue
        loop_clone_links=$(find "$1/.git/$loop_clone_sub" -type l -print) || {
            loop_clone_refuse "$1" "$2" "cannot list $1/.git/$loop_clone_sub"
            return 1
        }
        if [ -n "$loop_clone_links" ]; then
            loop_clone_refuse "$1" "$2" "symbolic link in .git/$loop_clone_sub: $(loop_clone_first "$loop_clone_links")"
            return 1
        fi
    done
    loop_clone_links=$(find "$1/.git" -maxdepth 1 -type f -links +1 -print) || {
        loop_clone_refuse "$1" "$2" "cannot list $1/.git"
        return 1
    }
    if [ -n "$loop_clone_links" ]; then
        loop_clone_refuse "$1" "$2" "hard linked file in .git: $(loop_clone_first "$loop_clone_links")"
        return 1
    fi
    if [ -d "$1/.git/logs" ]; then
        loop_clone_links=$(find "$1/.git/logs" -type f -links +1 -print) || {
            loop_clone_refuse "$1" "$2" "cannot list $1/.git/logs"
            return 1
        }
        if [ -n "$loop_clone_links" ]; then
            loop_clone_refuse "$1" "$2" "hard linked file in .git/logs: $(loop_clone_first "$loop_clone_links")"
            return 1
        fi
    fi
    if [ ! -f "$1/.git/config" ] || [ -L "$1/.git/config" ]; then
        loop_clone_refuse "$1" "$2" ".git/config is missing, a symbolic link or not a regular file"
        return 1
    fi
    loop_clone_status=0
    loop_clone_storage=$(git -C "$2" config --file "$1/.git/config" --no-includes --get-all extensions.refStorage && printf .) || loop_clone_status=$?
    case $loop_clone_status in
        0)
            loop_clone_storage=${loop_clone_storage%.}
            if [ -z "$loop_clone_storage" ]; then
                loop_clone_refuse "$1" "$2" "extensions.refStorage is empty, not files or reftable"
                return 1
            fi
            if ! printf '%s' "$loop_clone_storage" | while IFS= read -r loop_clone_value; do
                case $loop_clone_value in
                    files | reftable) ;;
                    *)
                        loop_clone_refuse "$1" "$2" "extensions.refStorage is not files or reftable"
                        exit 1
                        ;;
                esac
            done; then
                return 1
            fi
            ;;
        1) ;;
        *)
            loop_clone_refuse "$1" "$2" "cannot read extensions.refStorage in $1/.git/config"
            return 1
            ;;
    esac
    loop_clone_alternates="$1/.git/objects/info/alternates"
    if [ ! -f "$loop_clone_alternates" ] || [ -L "$loop_clone_alternates" ]; then
        loop_clone_refuse "$1" "$2" ".git/objects/info/alternates is missing, a symbolic link or not a file"
        return 1
    fi
    loop_clone_objects=$(cd "$(common_dir "$2")/objects" && pwd -P) || {
        loop_clone_refuse "$1" "$2" "cannot find the object folder of $2"
        return 1
    }
    while IFS= read -r loop_clone_line || [ -n "$loop_clone_line" ]; do
        loop_clone_line=$(printf '%s' "$loop_clone_line" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')
        case $loop_clone_line in
            '' | '#'*) continue ;;
        esac
        loop_clone_borrowed=$(cd "$1/.git/objects" && cd -- "$loop_clone_line" 2>/dev/null && pwd -P) || continue
        if [ "$loop_clone_borrowed" = "$loop_clone_objects" ]; then
            return 0
        fi
    done <"$loop_clone_alternates"
    loop_clone_refuse "$1" "$2" ".git/objects/info/alternates does not name $loop_clone_objects"
    return 1
}

# Prints why is_clone refused the folder $1 as a clone of $2: the reason $3.
loop_clone_refuse() {
    echo "loop: $1 is not a clone of $2: $3" >&2
}

# The first line of $1, a list find printed.
loop_clone_first() {
    printf '%s\n' "$1" | sed -n 1p
}

# Removes the lock folder, and a takeover guard, if this shell holds them. Always
# succeeds, so the exit trap never changes the exit code of the hook.
loop_lock_release() {
    if [ -n "${loop_lock_guard:-}" ]; then
        if [ "$(cat "$loop_lock_guard/pid" 2>/dev/null || :)" = "$$" ]; then
            rm -rf "$loop_lock_guard" 2>/dev/null || :
        fi
        loop_lock_guard=
    fi
    if [ -n "${loop_lock:-}" ]; then
        if [ "$(cat "$loop_lock/pid" 2>/dev/null || :)" = "$$" ] || [ -e "$loop_lock/pid.$$" ]; then
            rm -rf "$loop_lock" 2>/dev/null || :
        fi
        loop_lock=
    fi
    trap - HUP INT TERM
    return 0
}

# Prints the inode of the folder $1, or nothing when it is gone.
loop_lock_inode() {
    ls -di "$1" 2>/dev/null | awk '{ print $1 }' || :
}

# True when the holder $2 of the lock $1 is gone: its PID is dead, or its pid file
# is older than 2 minutes.
loop_lock_holder_gone() {
    if ! kill -0 "$2" 2>/dev/null; then
        return 0
    fi
    [ -n "$(find "$1/pid" -mmin +2 2>/dev/null || :)" ]
}

# Moves the stale lock $1 aside, judged stale with the holder $2 (empty when it had
# no PID) and the folder inode $3. Behind the guard <lock>.takeover it reads the
# lock again and moves it only if it still is that holder's and still stale.
loop_lock_takeover() {
    loop_lock_g="$1.takeover"
    if ! mkdir "$loop_lock_g" 2>/dev/null; then
        # Another waiter is taking over. A guard left by a waiter that was killed
        # in those few milliseconds is cleared: dead PID, or no PID for 5 seconds.
        loop_lock_gpid=$(cat "$loop_lock_g/pid" 2>/dev/null || :)
        case $loop_lock_gpid in
            '' | *[!0-9]*)
                loop_lock_now=$(date +%s)
                if [ -z "$loop_lock_guard_since" ]; then
                    loop_lock_guard_since=$loop_lock_now
                elif [ $((loop_lock_now - loop_lock_guard_since)) -ge 5 ]; then
                    rm -rf "$loop_lock_g" 2>/dev/null || :
                    loop_lock_guard_since=
                fi
                ;;
            *)
                loop_lock_guard_since=
                if ! kill -0 "$loop_lock_gpid" 2>/dev/null; then
                    rm -rf "$loop_lock_g" 2>/dev/null || :
                fi
                ;;
        esac
        return 0
    fi
    loop_lock_guard=$loop_lock_g
    loop_lock_guard_since=
    echo "$$" >"$loop_lock_g/pid" 2>/dev/null || :

    loop_lock_again=$(cat "$1/pid" 2>/dev/null || :)
    loop_lock_still=
    if [ -n "$2" ]; then
        if [ "$loop_lock_again" = "$2" ] && loop_lock_holder_gone "$1" "$2"; then
            loop_lock_still=yes
        fi
    elif [ -z "$loop_lock_again" ] && [ -n "$3" ] && [ "$(loop_lock_inode "$1")" = "$3" ]; then
        loop_lock_still=yes
    fi
    if [ -n "$loop_lock_still" ]; then
        loop_lock_aside="$1.stale.$$"
        rm -rf "$loop_lock_aside" 2>/dev/null || :
        if mv "$1" "$loop_lock_aside" 2>/dev/null; then
            echo "loop: took over the stale lock $1 of pid ${2:-unknown}" >&2
            rm -rf "$loop_lock_aside" 2>/dev/null || :
        fi
    fi

    rm -rf "$loop_lock_g" 2>/dev/null || :
    loop_lock_guard=
    return 0
}

# Takes the lock of the common git folder $1, waiting for it with a time bound.
# A hook that cannot take it in time fails, naming the lock and its holder.
loop_lock_take() {
    if [ -z "$1" ] || [ ! -d "$1" ]; then
        echo "loop: no common git folder to hold the hook lock in ('$1')" >&2
        exit 1
    fi
    loop_lock_path="$1/loop-worktree-hooks.lock"
    loop_lock_timeout=${LOOP_HOOK_LOCK_TIMEOUT:-20}
    case $loop_lock_timeout in
        '' | *[!0-9]*)
            echo "loop: LOOP_HOOK_LOCK_TIMEOUT must be a whole number of seconds, not '$loop_lock_timeout'" >&2
            exit 1
            ;;
    esac
    trap loop_lock_release EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    loop_lock_deadline=$(($(date +%s) + loop_lock_timeout))
    loop_lock_pidless_since=
    loop_lock_pidless_inode=
    loop_lock_guard_since=
    while :; do
        if mkdir "$loop_lock_path" 2>/dev/null; then
            loop_lock=$loop_lock_path
            if echo "$$" >"$loop_lock_path/pid.$$" 2>/dev/null && mv "$loop_lock_path/pid.$$" "$loop_lock_path/pid" 2>/dev/null &&
                [ "$(cat "$loop_lock_path/pid" 2>/dev/null || :)" = "$$" ]; then
                return 0
            fi
            # The new lock was moved aside before its PID was written: wait again.
            loop_lock=
        fi
        loop_lock_holder=$(cat "$loop_lock_path/pid" 2>/dev/null || :)
        loop_lock_now=$(date +%s)
        loop_lock_ino=
        loop_lock_stale=
        case $loop_lock_holder in
            '' | *[!0-9]*)
                # The holder is between mkdir and writing its PID, or died there.
                # Another folder, or none, starts the count again.
                loop_lock_holder=
                loop_lock_ino=$(loop_lock_inode "$loop_lock_path")
                if [ -z "$loop_lock_ino" ] || [ "$loop_lock_ino" != "$loop_lock_pidless_inode" ]; then
                    loop_lock_pidless_since=$loop_lock_now
                    loop_lock_pidless_inode=$loop_lock_ino
                elif [ $((loop_lock_now - loop_lock_pidless_since)) -ge 5 ]; then
                    loop_lock_stale=yes
                fi
                ;;
            *)
                loop_lock_pidless_since=
                loop_lock_pidless_inode=
                if loop_lock_holder_gone "$loop_lock_path" "$loop_lock_holder"; then
                    loop_lock_stale=yes
                fi
                ;;
        esac
        if [ -n "$loop_lock_stale" ]; then
            loop_lock_takeover "$loop_lock_path" "$loop_lock_holder" "$loop_lock_ino"
            loop_lock_pidless_since=
            loop_lock_pidless_inode=
        fi
        if [ "$loop_lock_now" -ge "$loop_lock_deadline" ] && [ -d "$loop_lock_path" ]; then
            echo "loop: could not take the lock $loop_lock_path within $loop_lock_timeout s, held by pid ${loop_lock_holder:-unknown}" >&2
            exit 1
        fi
        if [ -d "$loop_lock_path" ]; then
            sleep 0.1 2>/dev/null || sleep 1
        fi
    done
}
