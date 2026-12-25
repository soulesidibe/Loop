package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.workflow.DeferredSecret
import loop.core.workflow.WorkflowFile
import loop.tracker.github.BranchRules
import loop.tracker.github.GitHubClients
import loop.tracker.github.GitHubRulesets
import loop.tracker.github.JdkGitHubTransport
import kotlin.time.Duration.Companion.seconds

/** The workflow key of the pull request delivery of the `code` kind. */
internal const val PULL_REQUEST_KEY = "kinds.code.delivery.pull_request"

/**
 * The rules of [base], the base branch of the pull requests of [workflow] ([pullRequestBase]), read with the worker token
 * for `loop status` and `loop doctor`. It never throws: whatever fails, a missing token included, is
 * [BranchRules.Unreadable] with the reason. [learn] gets every secret value the read loads, before anything can print it.
 */
internal fun baseBranchRules(
    workflow: WorkflowFile,
    base: String,
    host: Host,
    learn: (Map<String, String>) -> Unit,
): BranchRules =
    try {
        rulesReader(workflow, host, learn).fold(
            onSuccess = { reader -> runBlocking { reader.read(base) } },
            onFailure = { BranchRules.Unreadable(it.sentence()) },
        )
    } catch (e: Exception) {
        // Loop-201: named by its class alone, since a message of the request could quote the token.
        BranchRules.Unreadable("the read failed, ${e.javaClass.simpleName}")
    }

/**
 * The reader of the base's rules with the worker token, or a failure saying why there is none. A read only load
 * defers its secrets (bl-70), so when the token was not read the workflow is loaded again requiring them, which
 * reads a `$NAME` from the environment and a `keychain:<service>` from the Keychain like `loop run` (m5-13). [learn]
 * gets every value that load read, whether it passed or failed. Since Loop-201 the first load is used
 * only when it deferred neither the pull request token nor a secret of the tracker: with either deferred, its
 * settings would stand the tracker's token or GitHub's address in for what `loop run` reads. The read waits at most
 * [RULES_TIMEOUT] for GitHub.
 */
private fun rulesReader(
    workflow: WorkflowFile,
    host: Host,
    learn: (Map<String, String>) -> Unit,
): Result<GitHubRulesets> {
    val clients = GitHubClients(JdkGitHubTransport(RULES_TIMEOUT))
    if (workflow.deferredSecrets.none { shapesDelivery(it) }) {
        pullRequestRulesets(workflow, host.rawEnv, clients)?.let { return Result.success(it) }
    }
    if (workflow.deferredSecrets.isEmpty()) return Result.failure(IllegalStateException(NO_READER))
    val loaded =
        try {
            // The line never fails the command, so a load that throws is a reason like one that fails.
            runCatching { host.workflowLoader().load(workflow.path) }.getOrElse { Result.failure(it) }
        } finally {
            learn(keychainSecrets(host.keychain))
        }
    return loaded.mapCatching { full ->
        learn(secretValues(full, host.rawEnv))
        pullRequestRulesets(full, host.rawEnv, clients) ?: throw IllegalStateException(NO_READER)
    }
}

/**
 * Loop-201: whether [secret] is one the pull request delivery is built from, its own token or a setting of the
 * tracker, whose token, repository and address the delivery defaults to.
 */
private fun shapesDelivery(secret: DeferredSecret): Boolean =
    secret.keyPath == "$PULL_REQUEST_KEY.token" || secret.keyPath.startsWith(TRACKER_PROVIDER)

/** m5-28: the reason of a delivery whose repository, token or push address does not resolve. */
private const val NO_READER = "no repository, token or push address resolves for $PULL_REQUEST_KEY"

/** Loop-201: the prefix of the primary tracker's settings, whose deferred secret drops them all. */
private const val TRACKER_PROVIDER = "tracker.provider."

/** Loop-201: the longest the rules wait for GitHub, shorter than the 30 seconds of `loop run`. */
private val RULES_TIMEOUT = 10.seconds
