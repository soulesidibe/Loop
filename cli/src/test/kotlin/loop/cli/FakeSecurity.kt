package loop.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * Loop-240: a fake `/usr/bin/security` that keeps the items of one keychain file in a folder, one file per item at
 * `<store>/<service>/<account>` holding its value, for the `loop keychain` tests where the keychain server is out of
 * reach, inside an outer sandbox. It answers the commands [loop.core.secrets.KeychainSecrets] runs, with the exit codes of
 * the real one: `create-keychain`, `set-keychain-settings`, `unlock-keychain`, `dump-keychain`, which shows the account
 * and the service of each item and never its value, `add-generic-password`, alone or as a line of `security -i`,
 * `find-generic-password -s <service> -w` and `delete-generic-password`, which exits 44 when no item matches. Needs
 * `/bin/sh`, so it runs on macOS and Linux.
 */
object FakeSecurity {
    /** Writes the fake as `security` in [folder], with its store beside it, and gives its path. */
    fun write(folder: Path): Path {
        val store = folder.resolve("store").createDirectories()
        val script = folder.resolve("security")
        script.writeText(
            """
            |#!/bin/sh
            |store="$store"
            |cmd="${'$'}1"; shift
            |case "${'$'}cmd" in
            |  create-keychain) for last; do :; done; : > "${'$'}last"; exit 0 ;;
            |  set-keychain-settings|unlock-keychain) exit 0 ;;
            |  -i)
            |    while IFS= read -r line; do
            |      eval "set -- ${'$'}line"
            |      "${'$'}0" "${'$'}@" || exit ${'$'}?
            |    done
            |    exit 0 ;;
            |  dump-keychain)
            |    for last; do :; done
            |    for item in "${'$'}store"/*/*; do
            |      [ -f "${'$'}item" ] || continue
            |      account=${'$'}(basename "${'$'}item"); service=${'$'}(basename "${'$'}(dirname "${'$'}item")")
            |      printf 'keychain: "%s"\nversion: 512\nclass: "genp"\nattributes:\n' "${'$'}last"
            |      printf '    "acct"<blob>="%s"\n    "svce"<blob>="%s"\n' "${'$'}account" "${'$'}service"
            |    done
            |    exit 0 ;;
            |esac
            |account=""; service=""; value=""
            |while [ ${'$'}# -gt 1 ]; do
            |  case "${'$'}1" in
            |    -a) account="${'$'}2"; shift 2 ;;
            |    -s) service="${'$'}2"; shift 2 ;;
            |    -T) shift 2 ;;
            |    -w) if [ "${'$'}cmd" = add-generic-password ]; then value="${'$'}2"; shift 2; else shift; fi ;;
            |    *) shift ;;
            |  esac
            |done
            |case "${'$'}cmd" in
            |  add-generic-password)
            |    [ -e "${'$'}store/${'$'}service/${'$'}account" ] && exit 45
            |    mkdir -p "${'$'}store/${'$'}service" && printf '%s' "${'$'}value" > "${'$'}store/${'$'}service/${'$'}account" ;;
            |  find-generic-password)
            |    for item in "${'$'}store/${'$'}service"/*; do
            |      [ -f "${'$'}item" ] && { cat "${'$'}item"; echo; exit 0; }
            |    done
            |    echo "security: SecKeychainSearchCopyNext: The specified item could not be found in the keychain." >&2
            |    exit 44 ;;
            |  delete-generic-password)
            |    for item in "${'$'}store/${'$'}service"/*; do
            |      [ -f "${'$'}item" ] || continue
            |      if [ -z "${'$'}account" ] || [ "${'$'}(basename "${'$'}item")" = "${'$'}account" ]; then
            |        rm "${'$'}item"; rmdir "${'$'}store/${'$'}service" 2>/dev/null; exit 0
            |      fi
            |    done
            |    echo "security: SecKeychainSearchCopyNext: The specified item could not be found in the keychain." >&2
            |    exit 44 ;;
            |  *) exit 2 ;;
            |esac
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return script
    }
}
