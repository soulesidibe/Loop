#!/bin/sh
# Installs Loop from a GitHub release, with its own Java runtime (r1-04, #238):
#
#   curl -fsSL https://raw.githubusercontent.com/soulesidibe/Loop/main/install.sh | sh
#
# Settings, all optional:
#   LOOP_VERSION           the release to install, such as 0.5.2. Default: the latest release.
#   LOOP_HOME              where Loop keeps its releases and its state. Default: ~/.loop.
#   LOOP_RELEASE_BASE_URL  replaces https://github.com/soulesidibe/Loop/releases/download, file:// included.
#                          The archives are read from <base>/<version>/. With it, LOOP_VERSION is required.
#
# It installs the archive of this machine under $LOOP_HOME/releases/<version>/, points $LOOP_HOME/current at it and
# links ~/.local/bin/loop to $LOOP_HOME/current/bin/loop. It never deletes an older release: a live run's agents call
# the launcher through its versioned path. It refuses to switch current while a run is live under LOOP_HOME.
#
# Everything runs from main, called on the last line, so a download cut short runs nothing.

set -eu

REPO="soulesidibe/Loop"
DEFAULT_BASE_URL="https://github.com/$REPO/releases/download"
LATEST_URL="https://github.com/$REPO/releases/latest"
# Written as is, so the profile line reads $HOME when the shell starts.
# shellcheck disable=SC2016
PATH_LINE='export PATH="$HOME/.local/bin:$PATH"'
# shellcheck disable=SC2016
CSH_PATH_LINE='setenv PATH "$HOME/.local/bin:$PATH"'
# shellcheck disable=SC2016
FISH_PATH_LINE='fish_add_path "$HOME/.local/bin"'
PATH_COMMENT="# Added by the Loop installer"
# The command that puts loop on the PATH of this terminal, set by add_to_path, empty when it is there already.
path_command=""

# The temporary paths, removed on any exit.
tmp_dir=""
stage_dir=""
link_tmp=""

cleanup() {
    if [ -n "$link_tmp" ]; then rm -f "$link_tmp"; fi
    if [ -n "$stage_dir" ]; then rm -rf "$stage_dir"; fi
    if [ -n "$tmp_dir" ]; then rm -rf "$tmp_dir"; fi
}

say() {
    printf '%s\n' "$*"
}

die() {
    printf 'loop install: %s.\n' "$*" >&2
    exit 1
}

need() {
    command -v "$1" >/dev/null 2>&1 || die "$1 is needed and was not found on the PATH"
}

# Sets os_name and arch_name, refusing any platform without an archive.
detect_platform() {
    os=$(uname -s)
    arch=$(uname -m)
    case "$os" in
        Darwin) os_name=macos ;;
        Linux) os_name=linux ;;
        *) die "this platform is not supported: $os $arch. Loop installs on macOS and Linux, arm64 or x64" ;;
    esac
    case "$arch" in
        arm64 | aarch64) arch_name=arm64 ;;
        x86_64 | amd64) arch_name=x64 ;;
        *) die "this platform is not supported: $os $arch. Loop installs on macOS and Linux, arm64 or x64" ;;
    esac
    # A shell under Rosetta on an Apple silicon Mac reports x86_64: the arm64 archive is the right one.
    if [ "$os_name" = macos ] && [ "$arch_name" = x64 ]; then
        if [ "$(/usr/sbin/sysctl -n sysctl.proc_translated 2>/dev/null || true)" = 1 ]; then
            arch_name=arm64
        fi
    fi
}

# True for a release version: 0.5.2, or 0.5.2 with a suffix such as -rc.1. Never a path.
valid_version() {
    case "$1" in
        "" | *[!0-9A-Za-z.-]* | *..*) return 1 ;;
    esac
    printf '%s\n' "$1" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$'
}

# Downloads $1 to $2: https, or file:// for a local release.
fetch() {
    curl -fsSL --proto '=https,file' --proto-redir '=https' --retry 2 -o "$2" "$1" ||
        die "cannot download $1. Nothing was installed"
}

# Sets version: LOOP_VERSION, or the tag the latest release redirects to.
resolve_version() {
    if [ -n "${LOOP_VERSION:-}" ]; then
        version=$LOOP_VERSION
    elif [ "$base_url" != "$DEFAULT_BASE_URL" ]; then
        die "LOOP_RELEASE_BASE_URL is set, so LOOP_VERSION must name the release to install"
    else
        effective=$(curl -fsSL --proto '=https' --proto-redir '=https' -o /dev/null -w '%{url_effective}' "$LATEST_URL") ||
            die "cannot find the latest release at $LATEST_URL"
        case "$effective" in
            */releases/tag/*) version=${effective##*/releases/tag/} ;;
            *) die "cannot find the latest release: $LATEST_URL led to $effective" ;;
        esac
    fi
    valid_version "$version" || die "$version is not a Loop version, such as 0.5.2"
}

# The SHA-256 of file $1, with shasum on macOS and sha256sum on Linux.
sha256_of() {
    if [ "$os_name" = macos ]; then
        need shasum
        shasum -a 256 "$1" | awk '{ print $1 }'
    else
        need sha256sum
        sha256sum "$1" | awk '{ print $1 }'
    fi
}

# Checks the archive $1 against its one line in SHA256SUMS $2.
verify_checksum() {
    expected=$(awk -v name="$asset" '$2 == name || $2 == "*" name { n++; digest = $1 } END { if (n != 1) exit 1; print digest }' "$2") ||
        die "SHA256SUMS of $version has no single line for $asset. Nothing was installed"
    expected=$(printf '%s' "$expected" | tr 'A-F' 'a-f')
    case "$expected" in
        *[!0-9a-f]*) die "SHA256SUMS of $version holds no SHA-256 for $asset. Nothing was installed" ;;
    esac
    [ "${#expected}" -eq 64 ] || die "SHA256SUMS of $version holds no SHA-256 for $asset. Nothing was installed"
    actual=$(sha256_of "$1")
    [ "$actual" = "$expected" ] ||
        die "$asset does not match SHA256SUMS: expected $expected, got $actual. Nothing was installed"
    say "Checked $asset against SHA256SUMS."
}

# Runs gh attestation verify on the archive $1 when gh is installed and signed in. A failed check refuses.
verify_attestation() {
    if ! command -v gh >/dev/null 2>&1; then
        say "gh is not installed, so the build provenance attestation was not checked."
        return
    fi
    if ! gh attestation --help </dev/null >/dev/null 2>&1; then
        say "This gh has no attestation command, so the build provenance attestation was not checked."
        return
    fi
    if ! gh auth status </dev/null >/dev/null 2>&1; then
        say "gh is not signed in, so the build provenance attestation was not checked."
        return
    fi
    if ! gh attestation verify "$1" --repo "$REPO" </dev/null >"$tmp_dir/attestation.log" 2>&1; then
        cat "$tmp_dir/attestation.log" >&2
        die "$asset failed gh attestation verify --repo $REPO. Nothing was installed"
    fi
    say "Checked the build provenance attestation of $asset with gh."
}

# Refuses an archive $1 with an entry outside loop-<version>/: an absolute path, a .. part, or another top folder.
verify_entries() {
    tar -tzf "$1" >"$tmp_dir/entries" || die "cannot read $asset. Nothing was installed"
    awk -v top="loop-$version" '
        {
            if (substr($0, 1, 1) == "/") bad = 1
            if ($0 != top && substr($0, 1, length(top) + 1) != top "/") bad = 1
            n = split($0, parts, "/")
            for (i = 1; i <= n; i++) if (parts[i] == "..") bad = 1
        }
        END { exit bad }
    ' "$tmp_dir/entries" || die "$asset holds a path outside loop-$version/. Nothing was installed"
}

# Refuses a release folder $1 whose bin/loop --version is not this version.
check_build() {
    [ -x "$1/bin/loop" ] || die "$1 has no bin/loop. Nothing was installed"
    printed=$("$1/bin/loop" --version </dev/null 2>&1) || true
    [ "$printed" = "loop $version" ] ||
        die "$1/bin/loop --version printed \"$printed\", not \"loop $version\". Nothing was installed"
}

# True when the launcher $1 has loop status --live-runs: a release older than r1-04 does not.
has_live_runs_check() {
    [ -x "$1" ] && "$1" status --help </dev/null 2>/dev/null | grep -q -- '--live-runs'
}

# Refuses while any run under LOOP_HOME is live. The check runs with the new launcher $1, else, for a release older
# than the check, with the launcher current points at. With neither, it refuses unless there is no current to switch.
refuse_live_runs() {
    if has_live_runs_check "$1"; then
        checker=$1
    elif has_live_runs_check "$current/bin/loop"; then
        checker="$current/bin/loop"
    elif [ -e "$current" ] || [ -L "$current" ]; then
        die "cannot check for a live run: neither $1 nor $current/bin/loop has loop status --live-runs. Nothing was installed"
    else
        say "loop $version cannot check for a live run and there is no current release yet, so the install goes on."
        return
    fi
    # Exit 2 means a live run here: the call passes no workflow, so it cannot be a usage error of a launcher with the flag.
    if output=$(LOOP_HOME="$loop_home" "$checker" status --live-runs </dev/null 2>&1); then
        return
    else
        code=$?
    fi
    if [ "$code" -eq 2 ]; then
        printf '%s\n' "$output" >&2
        die "a run is live under $loop_home, so current was not switched. Run loop stop for it first, then run the installer again. Nothing was installed"
    fi
    printf '%s\n' "$output" >&2
    die "the live run check, loop status --live-runs, failed with exit $code. Nothing was installed"
}

# Points current at releases/<version> in one rename, falling back to ln -sfn where mv has no flag for it.
switch_current() {
    link_tmp="$loop_home/.current.tmp.$$"
    rm -f "$link_tmp"
    ln -s "$target" "$link_tmp"
    if [ "$os_name" = macos ]; then
        mv -hf "$link_tmp" "$current" 2>/dev/null || ln -sfn "$target" "$current"
    else
        mv -Tf "$link_tmp" "$current" 2>/dev/null || ln -sfn "$target" "$current"
    fi
    rm -f "$link_tmp"
    link_tmp=""
    [ "$(readlink "$current")" = "$target" ] || die "cannot point $current at $target"
}

# Adds ~/.local/bin to the shell profile when it is not on the PATH and the profile does not add it yet. Sets
# path_command, which say_next prints last: a line in the middle of the output is easy to miss.
add_to_path() {
    case ":$PATH:" in
        *":$bin_dir:"* | *":$bin_dir/:"*) return ;;
    esac
    shell_name=$(basename -- "${SHELL:-sh}")
    # A login shell's name can start with a dash, as in -zsh.
    shell_name=${shell_name#-}
    case "$shell_name" in
        zsh) profile="${ZDOTDIR:-$HOME}/.zshrc" ;;
        bash)
            if [ "$os_name" = macos ]; then profile="$HOME/.bash_profile"; else profile="$HOME/.bashrc"; fi
            ;;
        fish)
            path_command=$FISH_PATH_LINE
            say "$bin_dir is not on your PATH. The command below puts it there, for each new terminal too."
            return
            ;;
        csh | tcsh)
            # csh and tcsh never read ~/.profile, so nothing is written: the user adds the line to their own file.
            rc="$HOME/.cshrc"
            if [ "$shell_name" = tcsh ] && [ -f "$HOME/.tcshrc" ]; then rc="$HOME/.tcshrc"; fi
            path_command=$CSH_PATH_LINE
            say "$bin_dir is not on your PATH. The command below puts it there for this terminal only."
            say "For each new terminal, add the same command to $rc."
            return
            ;;
        *) profile="$HOME/.profile" ;;
    esac
    path_command=$PATH_LINE
    if [ -f "$profile" ] && grep -Fqx "$PATH_LINE" "$profile"; then
        say "$profile already adds $bin_dir to the PATH of each new terminal."
        return
    fi
    # A profile whose last line has no newline gets one first, so the comment starts a line of its own.
    lead=""
    if [ -s "$profile" ] && [ -n "$(tail -c 1 "$profile")" ]; then lead="
"
    fi
    printf '%s%s\n%s\n' "$lead" "$PATH_COMMENT" "$PATH_LINE" >>"$profile" ||
        die "cannot write $profile. Add $bin_dir to your PATH yourself"
    say "Added $bin_dir to the PATH in $profile, for each new terminal."
}

# The last lines: the command for this terminal when it does not find loop yet, then the next step.
say_next() {
    if [ -z "$path_command" ]; then
        say "Next, in a project folder: loop init"
        return
    fi
    say ""
    say "This terminal does not find loop $version yet. First, run this line here:"
    say ""
    say "    $path_command"
    say ""
    say "Then, in a project folder, run: loop init"
}

main() {
    trap cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM

    need curl
    need tar
    need awk
    [ -n "${HOME:-}" ] || die "HOME is not set"

    detect_platform

    base_url=${LOOP_RELEASE_BASE_URL:-$DEFAULT_BASE_URL}
    while :; do
        case "$base_url" in
            */) base_url=${base_url%/} ;;
            *) break ;;
        esac
    done
    resolve_version

    loop_home=${LOOP_HOME:-$HOME/.loop}
    case "$loop_home" in
        /*) ;;
        *) loop_home="$(pwd)/$loop_home" ;;
    esac
    releases="$loop_home/releases"
    release="$releases/$version"
    current="$loop_home/current"
    target="releases/$version"
    bin_dir="$HOME/.local/bin"
    bin_link="$bin_dir/loop"
    link_target="$current/bin/loop"

    # Every refusal that does not need the archive comes before anything is written under LOOP_HOME.
    if [ -e "$current" ] && [ ! -L "$current" ]; then
        die "$current exists and is not a symlink. Move it away, then run the installer again. Nothing was installed"
    fi
    if [ -e "$bin_link" ] && [ ! -L "$bin_link" ]; then
        die "$bin_link exists and is not a symlink. Move it away, then run the installer again. Nothing was installed"
    fi

    asset="loop-$version-$os_name-$arch_name.tar.gz"
    say "Installing loop $version for $os_name $arch_name."
    tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/loop-install.XXXXXX")
    fetch "$base_url/$version/$asset" "$tmp_dir/$asset"
    fetch "$base_url/$version/SHA256SUMS" "$tmp_dir/SHA256SUMS"
    verify_checksum "$tmp_dir/$asset" "$tmp_dir/SHA256SUMS"
    verify_attestation "$tmp_dir/$asset"
    verify_entries "$tmp_dir/$asset"

    mkdir -p "$releases"
    if [ -e "$release" ] || [ -L "$release" ]; then
        # Installed before: reused as it is, since a live run may use it.
        check_build "$release"
        release_dir="$release"
    else
        stage_dir=$(mktemp -d "$releases/.tmp-$version-XXXXXX")
        tar -xzf "$tmp_dir/$asset" -C "$stage_dir" || die "cannot unpack $asset. Nothing was installed"
        check_build "$stage_dir/loop-$version"
        release_dir="$stage_dir/loop-$version"
    fi

    previous=""
    if [ -L "$current" ]; then previous=$(readlink "$current"); fi
    if [ "$previous" != "$target" ]; then
        refuse_live_runs "$release_dir/bin/loop"
    fi

    if [ "$release_dir" != "$release" ]; then
        mv "$release_dir" "$release" || die "cannot move the new release to $release. Nothing was installed"
        rm -rf "$stage_dir"
        stage_dir=""
        say "Installed loop $version in $release."
    else
        say "loop $version was already in $release."
    fi

    if [ "$previous" != "$target" ]; then
        switch_current
        if [ -n "$previous" ]; then
            say "Pointed $current at $target, it pointed at $previous. The older release stays in place."
        else
            say "Pointed $current at $target."
        fi
    fi

    mkdir -p "$bin_dir"
    if [ -L "$bin_link" ] && [ "$(readlink "$bin_link")" = "$link_target" ]; then
        :
    elif [ -L "$bin_link" ]; then
        old_link=$(readlink "$bin_link")
        ln -sfn "$link_target" "$bin_link"
        say "Linked $bin_link to $link_target, it pointed at $old_link."
    else
        ln -s "$link_target" "$bin_link"
        say "Linked $bin_link to $link_target."
    fi

    add_to_path

    say ""
    "$bin_link" --version </dev/null
    say_next
}

main "$@"
