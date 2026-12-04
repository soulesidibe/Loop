package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.arguments.argument
import loop.api.Redactor
import loop.api.SecretRedactor
import loop.core.secrets.KeychainReference

/**
 * `loop keychain <subcommand>` (Loop-207): sets up Loop's own keychain file, `LOOP_KEYCHAIN` or
 * `~/Library/Keychains/loop.keychain-db` (#196), so no user of Loop ever types a password for it.
 */
class KeychainCommand(
    host: Host,
) : CliktCommand(name = "keychain") {
    init {
        subcommands(KeychainInitCommand(host), KeychainSetCommand(host))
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
 */
class KeychainSetCommand(
    private val host: Host,
) : KeychainSubcommand("set", host) {
    private val service by argument(help = "The service of the item, the name WORKFLOW.md writes as keychain:<service>")

    override fun help(context: Context): String = "Store a token, read from standard input, in Loop's keychain file"

    override fun body(scope: RedactorScope) {
        host.keychain.writable().getOrElse { fail(it) }
        val interactive = terminal.terminalInfo.inputInteractive
        if (interactive) echo("Paste the value of $service, then press Return. It is not shown.", err = true)
        val value = terminal.readLineOrNull(hideInput = interactive) ?: fail("standard input gave no value for $service")
        learnKeychainValue(scope, service, value)
        host.keychain.store(service, value).getOrElse { fail(it) }
        echo("Stored the item $service in Loop's keychain file ${host.keychain.file}.")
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
