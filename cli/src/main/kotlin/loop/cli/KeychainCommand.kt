package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import loop.api.Redactor
import loop.api.SecretRedactor
import loop.core.secrets.KeychainReference
import loop.core.workflow.KeychainKeys
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * `loop keychain <subcommand>` (Loop-207): sets up Loop's own keychain file, `LOOP_KEYCHAIN` or
 * `~/Library/Keychains/loop.keychain-db` (#196), so no user of Loop ever types a password for it. Loop-240: lists the
 * services of its items and removes the items of one.
 */
class KeychainCommand(
    host: Host,
) : CliktCommand(name = "keychain") {
    init {
        subcommands(KeychainInitCommand(host), KeychainSetCommand(host), KeychainListCommand(host), KeychainRemoveCommand(host))
    }

    override fun help(context: Context): String =
        "Set up Loop's own keychain file, which holds the tokens WORKFLOW.md names as keychain:<service>"

    override fun run() = Unit
}

/**
 * `loop keychain init` (Loop-207): makes Loop's keychain file with the empty password and no lock on sleep or after a
 * timeout, unless it exists, and gives it mode 0600. An existing file is checked: it must unlock with the empty
 * password, and its lock is turned off. Never touches the login keychain, the search list or the default keychain.
 */
class KeychainInitCommand(
    private val host: Host,
) : KeychainSubcommand("init", host) {
    override fun help(context: Context): String = "Make Loop's keychain file, with the empty password and no lock, unless it exists"

    override fun body(scope: RedactorScope) {
        val file = host.keychain.file
        val made = host.keychain.create().getOrElse { fail(it) }
        if (made) {
            echo("Made Loop's keychain file $file, with the empty password and no lock.")
        } else {
            echo("Loop's keychain file $file exists, it unlocks with the empty password and its lock is off.")
        }
    }
}

/**
 * `loop keychain set <service>` (Loop-207): stores the first line of standard input as the item of the service in Loop's
 * keychain file, read hidden when standard input is a terminal, so the token is typed on no command line and lands in no
 * shell history. The value reaches `security` on its standard input, never in an argument, with `/usr/bin/security` on
 * the item's access list, so a read never asks for access. Replaces any item of the service the file holds.
 *
 * Loop-240: before the prompt, and only when standard input is a terminal, it says on stderr which GitHub token to make
 * ([TOKEN_HELP]). After storing, it says which keys of the workflow, the one given or else `WORKFLOW.md` in the working
 * folder when present, already name `keychain:<service>`, read past the workflow's other problems, or gives an example line.
 */
class KeychainSetCommand(
    private val host: Host,
) : KeychainSubcommand("set", host) {
    private val service by argument(help = "The service of the item, the name WORKFLOW.md writes as keychain:<service>")

    private val workflow by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow to look in for keys that name keychain:<service>, ./WORKFLOW.md when present by default",
    ).optional()

    override fun help(context: Context): String = "Store a token, read from standard input, in Loop's keychain file"

    override fun body(scope: RedactorScope) {
        host.keychain.writable().getOrElse { fail(it) }
        val interactive = terminal.terminalInfo.inputInteractive
        if (interactive) {
            TOKEN_HELP.forEach { echo(it, err = true) }
            echo("Paste the value of $service, then press Return. It is not shown.", err = true)
        }
        val value = terminal.readLineOrNull(hideInput = interactive) ?: fail("standard input gave no value for $service")
        learnKeychainValue(scope, service, value)
        host.keychain.store(service, value).getOrElse { fail(it) }
        echo("Stored the item $service in Loop's keychain file ${host.keychain.file}.")
        echo(redact(workflowHint()))
    }

    /** Which keys of the workflow name `keychain:<service>`, or an example line. Never fails: the item is stored. */
    private fun workflowHint(): String {
        val reference = KeychainReference.PREFIX + service
        val example = "a line such as tracker.provider.token: $reference"
        val path: Path =
            workflow?.let { host.workingDir.resolve(it).normalize() }
                ?: host.workingDir.resolve("WORKFLOW.md").takeIf { Files.isRegularFile(it) }
                ?: return "Name it in WORKFLOW.md with $example."
        val text =
            try {
                Files.readString(path)
            } catch (e: IOException) {
                return "Could not read $path, so name it in WORKFLOW.md with $example."
            }
        val keys =
            KeychainKeys.naming(text, service).getOrElse { error ->
                return "Could not read the keys of $path, ${error.message}, so name it in WORKFLOW.md with $example."
            }
        if (keys.isEmpty()) return "No key of $path names $reference yet. Name it with $example."
        return "$path names $reference at ${keys.joinedWithAnd()}."
    }

    private fun List<String>.joinedWithAnd(): String =
        if (size <= 2) joinToString(" and ") else dropLast(1).joinToString(", ") + ", and " + last()

    companion object {
        /** Loop-240: which GitHub token to make, and with which permissions, printed before a terminal prompt. */
        val TOKEN_HELP: List<String> =
            listOf(
                "Make a fine grained GitHub token at https://github.com/settings/personal-access-tokens/new, " +
                    "limited to the repositories Loop works.",
                "For the tracker token, give it Issues read and write.",
                "For the pull request token, give it Contents read and write, Pull requests read and write, and Actions read.",
            )
    }
}

/**
 * `loop keychain list` (Loop-240): prints the service of each item in Loop's keychain file, one per line, sorted, read
 * from metadata that shows no secret, so it prints no value and no account. An empty file prints one sentence.
 */
class KeychainListCommand(
    private val host: Host,
) : KeychainSubcommand("list", host) {
    override fun help(context: Context): String = "Print the service of each item in Loop's keychain file, never a value"

    override fun body(scope: RedactorScope) {
        val services = host.keychain.services().getOrElse { fail(it) }
        if (services.isEmpty()) {
            echo("Loop's keychain file ${host.keychain.file} holds no item.")
        } else {
            services.forEach { echo(it) }
        }
    }
}

/**
 * `loop keychain remove <service>` (Loop-240): deletes every item of the service from Loop's keychain file. A service with
 * no item fails naming it and changes nothing. Never touches the login keychain, the search list or the default keychain.
 */
class KeychainRemoveCommand(
    private val host: Host,
) : KeychainSubcommand("remove", host) {
    private val service by argument(help = "The service of the items to delete, the name WORKFLOW.md writes as keychain:<service>")

    override fun help(context: Context): String = "Delete every item of a service from Loop's keychain file"

    override fun body(scope: RedactorScope) {
        val deleted = host.keychain.remove(service).getOrElse { fail(it) }
        val file = host.keychain.file
        if (deleted == 1) {
            echo("Removed the item $service from Loop's keychain file $file.")
        } else {
            echo("Removed the $deleted items of $service from Loop's keychain file $file.")
        }
    }
}

/** A `loop keychain` subcommand, whose failures print `loop keychain <name>: <sentence>.` through the redactor, exit 1. */
abstract class KeychainSubcommand(
    private val name: String,
    host: Host,
) : GuardedCommand(name, host) {
    protected fun fail(error: Throwable): Nothing = fail(error.sentence())

    protected fun fail(sentence: String): Nothing {
        echo(redact("loop keychain $name: $sentence."), err = true)
        throw ProgramResult(EXIT_STARTUP)
    }
}

/**
 * Loop-207: teaches the redactor of [scope] the [value] `loop keychain set` read for [service], trimmed as it is stored,
 * under its reference `keychain:<service>`, the moment it is read, so no line the command prints after shows it.
 */
internal fun learnKeychainValue(
    scope: RedactorScope,
    service: String,
    value: String,
) {
    val learned = SecretRedactor().apply { learn(mapOf(KeychainReference.PREFIX + service to value.trim())) }
    val before = scope.redactor
    scope.redactor = Redactor { text -> before.redact(learned.redact(text)) }
}
