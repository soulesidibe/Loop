#!/bin/sh
# Builds a release archive with a bundled Java runtime for one platform (r1-03, #237).
#
#   bundle-runtime.sh bundle <jdk-home> <loop-<version>.tar.gz> <version> <platform> <out-dir>
#       Adds a jlink runtime of <jdk-home> (Java 25) as runtime/ to the platform independent archive, packs
#       <out-dir>/loop-<version>-<platform>.tar.gz, unpacks that copy and checks that it runs on its own runtime.
#       <platform> is macos-arm64, macos-x64, linux-arm64 or linux-x64 and must be this machine's, since the check
#       runs the bundled java. Prints archive=<path> and sha256=<hex> on stdout (for GITHUB_OUTPUT), the rest on stderr.
#   bundle-runtime.sh check-modules <jdk-home> <lib-dir>
#       Fails when a jar in <lib-dir> needs a JDK module outside MODULES, as jdeps of <jdk-home> reports it.
#   bundle-runtime.sh sha256 <file>
#       Prints the file's SHA-256 with sha256sum or shasum, whichever this machine has.
#
# Needs a POSIX shell, tar, gzip, zip, python3 (for the pseudo terminal check) and the JDK's jdeps and jlink.
set -eu
# POSIX sh has no local variables: bundle runs check_modules and check_unpacked in subshells so their names stay apart.

# The Java feature release the archives bundle. Loop's bytecode targets 21; only the bundled runtime is 25.
RUNTIME_JAVA=25

# The JDK modules the runtime holds: what jdeps finds in Loop's jars, plus jdk.charsets and jdk.zipfs, which code
# reaches through charset names and the zip file system provider, so jdeps cannot see them. jdk.localedata is left out:
# Loop prints English only. On Java 25 SunEC is in java.base, so no jdk.crypto.ec.
MODULES=java.base,java.desktop,java.instrument,java.logging,java.management,java.net.http,java.sql,java.xml,jdk.charsets,jdk.net,jdk.unsupported,jdk.zipfs

# A platform archive must stay under this many bytes (100 MB).
MAX_BYTES=100000000

die() {
    echo "bundle-runtime: $*" >&2
    exit 1
}

log() {
    echo "bundle-runtime: $*" >&2
}

sha256() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        die "neither sha256sum nor shasum is on the PATH"
    fi
}

# The feature release of the Java home $1, from its release file: 25 for 25.0.1, 21 for 21.0.10.
java_major() {
    [ -r "$1/release" ] || die "no release file in $1"
    version=$(sed -n 's/^JAVA_VERSION="\(.*\)"$/\1/p' "$1/release")
    major=${version%%[!0-9]*}
    [ -n "$major" ] || die "no JAVA_VERSION in $1/release"
    echo "$major"
}

# This machine's platform, named as the archives are.
host_platform() {
    case $(uname -s) in
      Darwin) os=macos ;;
      Linux) os=linux ;;
      *) die "unsupported operating system $(uname -s)" ;;
    esac
    case $(uname -m) in
      arm64 | aarch64) arch=arm64 ;;
      x86_64 | amd64) arch=x64 ;;
      *) die "unsupported architecture $(uname -m)" ;;
    esac
    echo "$os-$arch"
}

check_modules() {
    jdk=$1
    lib=$2
    [ -x "$jdk/bin/jdeps" ] || die "no jdeps in $jdk"
    [ -d "$lib" ] || die "no folder $lib"
    jdeps_work=$(mktemp -d)
    # Modular jars fail jdeps on their own module graph (okhttp3 requires a module named okio that no jar declares,
    # and two Clikt jars split a package), so the check reads copies without module-info. The multi-release entries
    # up to the JDK's own release are still read.
    found_jar=false
    for jar in "$lib"/*.jar; do
        [ -f "$jar" ] || continue
        found_jar=true
        copy="$jdeps_work/$(basename "$jar")"
        cp "$jar" "$copy"
        # zip -d exits 12 when no entry matched, which is the usual case.
        zip -q -d "$copy" 'module-info.class' 'META-INF/versions/*/module-info.class' >/dev/null 2>&1 || {
            code=$?
            [ "$code" -eq 12 ] || { rm -rf "$jdeps_work"; die "zip could not strip module-info from $jar (exit $code)"; }
        }
    done
    $found_jar || { rm -rf "$jdeps_work"; die "no jars in $lib"; }
    release=$(java_major "$jdk")
    if ! deps=$("$jdk/bin/jdeps" --multi-release "$release" --ignore-missing-deps --list-deps "$jdeps_work"/*.jar); then
        rm -rf "$jdeps_work"
        die "jdeps failed on the jars of $lib"
    fi
    rm -rf "$jdeps_work"
    # One module per line, indented; JDK internal packages show as module/package. Any other line, such as a JDK
    # internal API that is gone, fails the check rather than being skipped.
    needed=$(printf '%s\n' "$deps" | sed -e 's/^[[:space:]]*//' -e 's|/.*||' | grep -v '^$' | sort -u)
    [ -n "$needed" ] || die "jdeps listed no modules for $lib"
    unreadable=$(printf '%s\n' "$needed" | grep -v -E '^[a-z][a-z0-9.]*$' || true)
    [ -z "$unreadable" ] || die "jdeps reported something other than a module for $lib: $unreadable"
    missing=""
    for module in $needed; do
        case ",$MODULES," in
          *",$module,"*) ;;
          *) missing="$missing $module" ;;
        esac
    done
    if [ -n "$missing" ]; then
        die "jars in $lib need modules the bundled runtime leaves out:$missing. Add them to MODULES in $0"
    fi
    log "jdeps modules all in the runtime: $(printf "%s" "$needed" | tr "\n" ",")"
}

# Runs the unpacked app home $1 with no Java on the PATH and JAVA_HOME at a Java 20 home that fails if used.
check_unpacked() {
    home=$1
    version=$2
    scratch=$3
    [ -x "$home/bin/loop" ] || die "$home/bin/loop is missing or not executable"
    [ -x "$home/runtime/bin/java" ] || die "$home/runtime/bin/java is missing or not executable"
    [ "$(java_major "$home/runtime")" = "$RUNTIME_JAVA" ] || die "the bundled runtime is not Java $RUNTIME_JAVA"

    old_java="$scratch/java20"
    mkdir -p "$old_java/bin"
    printf 'IMPLEMENTOR="Test"\nJAVA_VERSION="20.0.2"\n' > "$old_java/release"
    printf '#!/bin/sh\necho "the Java 20 JAVA_HOME ran" >&2\nexit 1\n' > "$old_java/bin/java"
    chmod +x "$old_java/bin/java"

    expected="loop $version"
    actual=$(env -i HOME="$scratch" PATH=/usr/bin:/bin JAVA_HOME="$old_java" "$home/bin/loop" --version 2>&1) ||
        die "bin/loop --version failed: $actual"
    [ "$actual" = "$expected" ] || die "bin/loop --version printed '$actual', expected '$expected'"
    log "bin/loop --version, no java on the PATH, JAVA_HOME at Java 20: $actual"

    # In a pseudo terminal too, where Mordant queries the terminal through FFM (r1-02, #233).
    python=$(command -v python3) || die "no python3 to open a pseudo terminal"
    actual=$(env -i HOME="$scratch" PATH=/usr/bin:/bin TERM=xterm-256color JAVA_HOME="$old_java" \
        "$python" -I -c "$PTY_RUN" "$home/bin/loop" --version 2>&1) || die "bin/loop --version in a terminal failed: $actual"
    actual=$(printf '%s' "$actual" | tr -d '\r')
    [ "$actual" = "$expected" ] || die "bin/loop --version in a terminal printed '$actual', expected '$expected'"
    log "bin/loop --version in a pseudo terminal: $actual"
}

# Runs argv[1:] on a new pseudo terminal, copies what it prints, and exits with its exit code (as TerminalJavaTest).
PTY_RUN='
import os, pty, sys
pid, fd = pty.fork()
if pid == 0:
    os.execv(sys.argv[1], sys.argv[1:])
while True:
    try:
        data = os.read(fd, 4096)
    except OSError:
        break
    if not data:
        break
    sys.stdout.buffer.write(data)
sys.stdout.flush()
_, status = os.waitpid(pid, 0)
sys.exit(os.waitstatus_to_exitcode(status))
'

bundle() {
    jdk=$1
    dist=$2
    version=$3
    platform=$4
    out=$5
    case $platform in
      macos-arm64 | macos-x64 | linux-arm64 | linux-x64) ;;
      *) die "unknown platform $platform" ;;
    esac
    host=$(host_platform)
    [ "$platform" = "$host" ] || die "this machine is $host, not $platform: the check runs the bundled java"
    [ -x "$jdk/bin/jlink" ] || die "no jlink in $jdk"
    [ "$(java_major "$jdk")" = "$RUNTIME_JAVA" ] || die "$jdk is not Java $RUNTIME_JAVA"
    [ -f "$dist" ] || die "no archive $dist"
    mkdir -p "$out"
    out=$(cd "$out" && pwd)

    work=$(mktemp -d)
    trap 'rm -rf "$work"' EXIT
    mkdir "$work/stage" "$work/unpacked" "$work/scratch"
    tar -xzf "$dist" -C "$work/stage"
    app="$work/stage/loop-$version"
    [ -x "$app/bin/loop" ] || die "$dist has no loop-$version/bin/loop"
    [ ! -e "$app/runtime" ] || die "$dist already holds a runtime/ folder"

    (check_modules "$jdk" "$app/lib")

    log "jlink of $MODULES"
    "$jdk/bin/jlink" --add-modules "$MODULES" --strip-debug --no-header-files --no-man-pages \
        --compress=zip-0 --output "$app/runtime" >&2

    archive="$out/loop-$version-$platform.tar.gz"
    rm -f "$archive"
    # Owner 0 rather than the runner's user, as Gradle's own archives. bsdtar (macOS) would also add AppleDouble files
    # and extended attributes; GNU tar has neither option.
    if tar --version 2>/dev/null | grep -q bsdtar; then
        (cd "$work/stage" && COPYFILE_DISABLE=1 tar --no-xattrs --no-mac-metadata --uid 0 --gid 0 \
            -czf "$archive" "loop-$version")
    else
        (cd "$work/stage" && tar --owner=0 --group=0 --numeric-owner -czf "$archive" "loop-$version")
    fi

    bytes=$(wc -c < "$archive" | tr -d ' ')
    [ "$bytes" -le "$MAX_BYTES" ] || die "$archive is $bytes bytes, over $MAX_BYTES"
    log "$archive: $bytes bytes"

    # Check the packed copy, not the staging folder: the top folder, the modes and a new location all come from tar.
    tar -xzf "$archive" -C "$work/unpacked"
    [ "$(ls "$work/unpacked")" = "loop-$version" ] || die "$archive does not hold the single top folder loop-$version/"
    (check_unpacked "$work/unpacked/loop-$version" "$version" "$work/scratch")

    echo "archive=$archive"
    echo "sha256=$(sha256 "$archive")"
}

[ $# -ge 1 ] || die "usage: $0 bundle|check-modules|sha256 ..."
command=$1
shift
case $command in
  bundle)
      [ $# -eq 5 ] || die "usage: $0 bundle <jdk-home> <loop-<version>.tar.gz> <version> <platform> <out-dir>"
      bundle "$@"
      ;;
  check-modules)
      [ $# -eq 2 ] || die "usage: $0 check-modules <jdk-home> <lib-dir>"
      check_modules "$@"
      ;;
  sha256)
      [ $# -eq 1 ] || die "usage: $0 sha256 <file>"
      sha256 "$1"
      ;;
  *) die "unknown command $command" ;;
esac
