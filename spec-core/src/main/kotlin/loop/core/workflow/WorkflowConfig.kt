package loop.core.workflow

import loop.api.MergeMethod
import loop.api.ResourceDeclaration
import loop.core.approvals.ApprovalsConfig
import loop.core.approvals.GuardConfig
import loop.core.reactions.ReactionsConfig
import loop.core.sandbox.DenyList
import loop.core.sandbox.SandboxConfig
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

/**
 * The typed front matter sections of `WORKFLOW.md`, each with the spec's
 * defaults (5.3). A new section is one data class here and one parse function
 * in [WorkflowLoader].
 */
data class WorkflowConfig(
    val polling: PollingConfig = PollingConfig(),
    val hooks: HooksConfig = HooksConfig(),
    val agent: AgentConfig = AgentConfig(),
    val codex: CodexConfig = CodexConfig(),
    val retries: RetriesConfig = RetriesConfig(),
    val budgets: BudgetsConfig = BudgetsConfig(),
    val context: ContextConfig = ContextConfig(),
    val observability: ObservabilityConfig = ObservabilityConfig(),
    /** The `kinds:` key (m2-03): null is Symphony mode, a value is Loop mode. */
    val kinds: KindsConfig? = null,
    /**
     * Every `tracker.provider` key as written, adapter owned keys included, for the
     * adapter to validate (spec 5.3.1). `$NAME` values are kept unresolved here.
     */
    val trackerProvider: Map<String, ConfigValue> = emptyMap(),
    /** Every `$NAME` the loader resolved, by name only, for redaction. */
    val envRefs: List<EnvRef> = emptyList(),
    /**
     * Every name a front matter string value at any depth references as exactly `$NAME`,
     * resolved by the loader or left as written (m1-23, kept out of the agent env).
     */
    val referencedEnvNames: Set<String> = emptySet(),
    /**
     * m4-24: the entries of `resources:`, in the order written, none when it is absent. A kind no provider serves is a
     * plain lock, which the load names in one warning per kind.
     */
    val resources: List<ResourceDeclaration> = emptyList(),
    /** m4-30: the `channel:` key, the channel through which Loop tells a human that a run needs them. */
    val channel: ChannelConfig = ChannelConfig(),
    /** m4-34: the `reactions:` key, what Loop does when something happens to a waiting pull request; none when absent. */
    val reactions: ReactionsConfig = ReactionsConfig(),
    /** m5-08: the deny list, its built in entries then those `deny:` adds, which Loop hands to the runner it creates. */
    val deny: DenyList = DenyList(),
    /** m5-30: the `approvals:` key, the commands an agent may ask a human to approve with `request_approval`. */
    val approvals: ApprovalsConfig = ApprovalsConfig(),
    /** m5-18: the `sandbox:` key, the sandbox provider's kind and the paths of the agent's profile; null when absent. */
    val sandbox: SandboxConfig? = null,
    /** m5-36: the `guard:` key, the model that judges approval requests and gray findings; null, the default, is none. */
    val guard: GuardConfig? = null,
) {
    /**
     * The host names a hook keeps beside the basic ones (m5-12): `hooks.env_allow` less every name `WORKFLOW.md`
     * references as `$NAME` ([envRefs] and [referencedEnvNames]), so a tracker token never reaches a hook, even listed.
     */
    val hookEnvAllowed: Set<String>
        get() = hooks.envAllow - envRefs.map { it.name }.toSet() - referencedEnvNames
}

/**
 * The `channel:` key (m4-30, PLAN 6.5 and 12): the [kind] of the channel through which Loop tells a human that a run
 * needs them, [TERMINAL] by default, the only kind in M4. Since op-01, [comments], `channel.comments`, turns the comment
 * channel on, off by default: an approver's comment that starts with `loop:` on a GitHub tracker issue answers its
 * question. [approvers], `channel.approvers`, are the GitHub logins whose comments count, null for the default, the
 * owner of the tracker token alone. Since op-03, [reader], `channel.reader`, is the model that reads an approver's
 * comment on a verified result waiting for approval, as an approval, a send back or a remark, [DEFAULT_READER] when
 * absent; its runtime follows the model name, as `risk.reviewer`'s does.
 */
data class ChannelConfig(
    val kind: String = TERMINAL,
    val comments: Boolean = false,
    val approvers: List<String>? = null,
    val reader: String = DEFAULT_READER,
) {
    companion object {
        /** One line per notice on the `loop run` terminal, the core channel. */
        const val TERMINAL: String = "terminal"

        /** Every kind this Loop knows. */
        val KINDS: List<String> = listOf(TERMINAL)

        /** The key of the comment channel's switch (op-01). */
        const val COMMENTS: String = "comments"

        /** The key of the approvers (op-01). */
        const val APPROVERS: String = "approvers"

        /** The key of the model that reads a comment on a result waiting for approval (op-03). */
        const val READER: String = "reader"

        /** The reader's model when `channel.reader` is absent (op-03): a small model, the comment is short. */
        const val DEFAULT_READER: String = "claude-haiku-4-5"

        /** Every key `channel:` takes (op-11): any other fails the load. */
        val KEYS: List<String> = listOf("kind", COMMENTS, APPROVERS, READER)

        /** A GitHub login: letters, digits and single hyphens inside, 1 to 39 characters. */
        private val LOGIN = Regex("^[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}$")

        /**
         * The approvers of `channel.approvers` as written, [written] null when the key is absent. Each entry is trimmed and
         * must be a GitHub login; the list must hold one. Logins are compared case insensitively, as GitHub does, so a
         * login given twice is kept once. A bad value fails with [WorkflowError.InvalidConfig] naming the setting.
         */
        fun approvers(written: List<String>?): List<String>? {
            val name = "channel.$APPROVERS"
            val logins = written?.map { it.trim() } ?: return null
            if (logins.isEmpty()) {
                throw WorkflowError.InvalidConfig("$name is empty, list at least one GitHub login, or leave it out for the token's owner")
            }
            logins.firstOrNull { !LOGIN.matches(it) }?.let { bad ->
                throw WorkflowError.InvalidConfig("$name holds \"$bad\", which is not a GitHub login")
            }
            return logins.distinctBy { it.lowercase() }
        }
    }
}

/**
 * Loop mode (m2-03, plan 6.0 and 6.2). Since m4-18 a map of named kinds, [named], in the order written, which always
 * holds the `code` kind. Each issue gets the first kind whose match holds, else the default kind
 * (`loop.core.kinds.KindMatcher`). [code] reads the `code` kind, for the paths that are code only so far.
 */
data class KindsConfig(
    val named: Map<String, KindConfig>,
) {
    /** A workflow whose only kind is `code`, the default. */
    constructor(code: KindConfig) : this(mapOf(CODE to code))

    init {
        require(CODE in named) { "kinds must hold a $CODE kind: ${named.keys}" }
    }

    /** The kind named `code`. */
    val code: KindConfig get() = named.getValue(CODE)

    companion object {
        /** The kind every workflow in Loop mode has, the default when it has no `match`. */
        const val CODE = "code"
    }
}

/**
 * One kind: its verify contract and its readiness check. An empty [checks] list is valid config: nothing
 * proves the work, so nothing moves. A null [ready] runs no readiness check (m2-11). [guards] is the
 * `verify.guards` key (m2-12); its protected paths are already in each [CheckConfig.DiffPolicy] of [checks].
 * [holdout] holds the hidden checks (m2-14), run after every visible check passed, from the holdout folder
 * outside every workspace; empty when the kind declares none. [delivery] is how a verified result is delivered
 * (m2-24), `human` by default. [match] says which issues the kind takes (m4-18), the default kind by default.
 * [context] holds the kind's context sources and [template] its own prompt template, null to render the
 * `WORKFLOW.md` body (m4-19). [workspace] says whether Loop reads the workspace with git, and [populate] who fills it
 * (m4-20). [deliverable] names the files the work produces (m4-21) or its report (m4-23), none by default.
 * [requireSections] is `verify.require_sections`, the sections the report must hold (m4-23), none by default.
 * [followupTracker] is `followup.tracker`, the tracker id the kind's follow ups go to (m4-33), null for the tracker of
 * the parent issue.
 */
data class KindConfig(
    val checks: List<CheckConfig>,
    val ready: ReadyConfig? = null,
    val guards: GuardsConfig? = null,
    val holdout: List<CheckConfig> = emptyList(),
    val delivery: DeliveryConfig = DeliveryConfig(),
    val match: KindMatch = KindMatch.DEFAULT,
    val context: KindContext = KindContext(),
    val template: KindTemplate? = null,
    val workspace: KindWorkspace = KindWorkspace.Git,
    val populate: KindPopulate = KindPopulate.Hooks,
    val deliverable: KindDeliverable = KindDeliverable(),
    val requireSections: List<String> = emptyList(),
    val followupTracker: String? = null,
)

/**
 * A kind's `deliverable` (m4-21): [files], globs relative to the workspace and anchored at its root like the globs of
 * `guards.protect`. When it holds any, verification lists the files that match and records them with the verdict, and
 * no match refutes the result. Behavior follows this key, never the kind's name. Empty when the kind declares none.
 * [report] is `deliverable.report` instead (m4-23): one file, a path relative to the workspace, listed like a file of
 * [files] and read, so a missing or empty report, or one missing a required section, refutes the result. A kind
 * declares one of the two.
 */
data class KindDeliverable(
    val files: List<String> = emptyList(),
    val report: String? = null,
) {
    /** What verification lists: the [report] path alone, which holds no wildcard, else the globs of [files]. */
    val globs: List<String> get() = report?.let { listOf(it) } ?: files
}

/**
 * bl-28: `workspace.git`. [Hooks] leaves the workspace folder to the hooks, today a git worktree that shares the
 * project's refs and config. [Clone] makes each new workspace a `git clone --shared` of the project with its own refs,
 * config, hooks and info, see `docs/workspaces.md`. m5-17: both are written values, and [defaultFor] gives the mode of
 * a workflow that writes none.
 */
enum class WorkspaceGitMode(
    val wire: String,
) {
    Hooks("hooks"),
    Clone("clone"),
    ;

    companion object {
        /**
         * m5-17: the mode of a workflow in [folder] with no `workspace.git`: [Clone] when [folder] is a git repository,
         * a `.git` folder or file right in it (`git clone` of a path needs the repository there, never above it),
         * [Hooks] otherwise, so a kind on a project that is not one runs as before. No git runs to tell.
         */
        fun defaultFor(folder: Path): WorkspaceGitMode = if (Files.exists(folder.resolve(".git"))) Clone else Hooks
    }
}

/**
 * A kind's `workspace` (m4-20), decided by the declaration, never by looking at the folder. [Git], the default, is a git
 * work tree: verification, `diff_policy`, the restore and the pinned base read it with git. [Plain] is a folder Loop
 * never reads with git, fingerprinted `tree:<hash>` even inside a work tree.
 */
enum class KindWorkspace(
    val wire: String,
) {
    Git("git"),
    Plain("plain"),
}

/**
 * A kind's `populate` (m4-20): [Hooks], the default, runs the workflow's workspace hooks. [Empty] gets a folder Loop
 * creates and runs none of `after_create`, `before_run`, `after_run` and `before_remove` for it; only a
 * [KindWorkspace.Plain] kind may declare it.
 */
enum class KindPopulate(
    val wire: String,
) {
    Hooks("hooks"),
    Empty("empty"),
}

/**
 * A kind's `context` (m4-19, plan 8.6): [files], paths relative to the workspace that the agent reads on demand, in the
 * order written. Loop lists them in the prompt where the template places `loop.context_sources`, never their text.
 */
data class KindContext(
    val files: List<String> = emptyList(),
)

/**
 * A kind's own prompt template (m4-19): [path] as `kinds.<kind>.template` writes it, relative to the folder of
 * `WORKFLOW.md`, and [text], the file read with the workflow. It is rendered instead of the `WORKFLOW.md` body for the
 * issues of the kind.
 */
data class KindTemplate(
    val path: String,
    val text: String,
)

/**
 * A kind's `match` (m4-18, plan 6.2): [default] for the kind an issue gets when no other kind matches, alone in its
 * match; otherwise every key set must hold: the issue carries the [label], comes from the tracker of id [tracker], or
 * is in the [state]. The loader keeps [label] lowercase like the labels of an issue, and [state] trimmed.
 */
data class KindMatch(
    val default: Boolean = false,
    val label: String? = null,
    val tracker: String? = null,
    val state: String? = null,
) {
    companion object {
        val DEFAULT = KindMatch(default = true)
    }
}

/**
 * A kind's delivery (m2-24, plan 6.5, story 77): with [DeliveryPolicy.Human] a verified result waits for
 * `loop approve`, with [DeliveryPolicy.Auto] it is delivered at once.
 */
data class DeliveryConfig(
    val policy: DeliveryPolicy = DeliveryPolicy.Human,
    /** `delivery.pull_request` (m2-25): present, a verified result is delivered as a pull request; null keeps the m2-24 move. */
    val pullRequest: PullRequestConfig? = null,
    /**
     * `delivery.on_delivered.move_to` (m2-26): the terminal state an issue moves to once its pull request is merged.
     * Required with [PullRequestConfig.merge], null when absent.
     */
    val onDeliveredMoveTo: String? = null,
    /** `delivery.auto_merge` (m2-28): the opt in of `policy: auto`, the protected paths and the size limit of an auto merge. */
    val autoMerge: AutoMergeConfig = AutoMergeConfig(),
    /** `delivery.risk` (m2-28): the merge risk assessment of an auto merge, its reviewer and the paths its facts read. */
    val risk: RiskConfig = RiskConfig(),
    /**
     * `delivery.attach` (m4-22): a verified result's deliverable files are posted on the issue as one comment, and the
     * delivery moves the issue to [onDeliveredMoveTo], or to its handoff state when absent. Needs `deliverable.files`.
     */
    val attach: Boolean = false,
    /** `delivery.attach_auto.enabled` (m4-22): the opt in of `policy: auto` on a kind with [attach], off by default. */
    val attachAutoEnabled: Boolean = false,
    /**
     * `delivery.on_delivered.move_to` written as a map (bl-266): the state by tracker id, empty when it is a string,
     * which [onDeliveredMoveTo] then holds. The loader checks that every tracker the kind can match has an entry.
     */
    val onDeliveredMoveToByTracker: Map<String, String> = emptyMap(),
) {
    /**
     * The state `on_delivered.move_to` names for an issue of the tracker [trackerId] (bl-266): the map's entry for it,
     * else the string, null when neither is set.
     */
    fun onDeliveredMoveToOf(trackerId: String): String? = onDeliveredMoveToByTracker[trackerId] ?: onDeliveredMoveTo
}

/**
 * `delivery.auto_merge.judgment_calls`: what an acceptance criterion with no command, which no check can prove, does to an
 * auto merge.
 */
enum class JudgmentCallsMode(
    val wire: String,
) {
    /** The result waits for a human. Needs the `acceptance_commands` check, the only one that reads the criteria. */
    Wait("wait"),

    /** It stops nothing, the default: only the merge risk reviewer compares the criterion with the change. */
    Allow("allow"),
}

/**
 * `delivery.auto_merge` (m2-28, story 100): [enabled] is the opt in every `policy: auto` on a `code` kind needs. With
 * `pull_request.merge`, an auto merge also needs a diff that touches none of the [protectedPaths], globs anchored at
 * the workspace root like `guards.protect`, the `extra_protected_paths` of the workflow included, and changes at most
 * [maxDiffLines] lines, added plus deleted, in files that are neither a test (the guards' language globs) nor a doc,
 * one of the [docPaths] (bl-96). [judgmentCalls] says whether an acceptance criterion with no command stops it.
 */
data class AutoMergeConfig(
    val enabled: Boolean = false,
    val protectedPaths: List<String> = DEFAULT_PROTECTED_PATHS,
    val maxDiffLines: Int = DEFAULT_MAX_DIFF_LINES,
    val docPaths: List<String> = DEFAULT_DOC_PATHS,
    val judgmentCalls: JudgmentCallsMode = JudgmentCallsMode.Allow,
) {
    companion object {
        /**
         * What only a human merges by default: the harness, its build and its decisions, and what steers an agent or the
         * merge risk reviewer or changes how git diffs (send back 3 of PR #75): Claude Code settings and memory files,
         * the MCP config and git attributes. The last eight are what Codex and Gemini load from a project as
         * instructions or settings.
         */
        val DEFAULT_PROTECTED_PATHS: List<String> =
            listOf(
                "WORKFLOW.md",
                "scripts/",
                ".github/",
                "**/*.gradle",
                "**/*.gradle.kts",
                "**/gradle.properties",
                "**/gradlew",
                "**/gradlew.bat",
                "build-logic/",
                "gradle/",
                ".loop/",
                "docs/adr/",
                "CONTEXT.md",
                "**/.claude/",
                "**/CLAUDE.md",
                "**/AGENTS.md",
                "**/.mcp.json",
                "**/.gitattributes",
                "**/CLAUDE.local.md",
                "**/.gitmodules",
                "**/GEMINI.md",
                "**/AGENTS.override.md",
                "**/.codex/",
                "**/.gemini/",
                "**/.agents/",
                "**/.agent/",
                "**/_agents/",
                "**/_agent/",
            )
        const val DEFAULT_MAX_DIFF_LINES: Int = 400

        /** The docs whose lines `max_diff_lines` does not count (bl-96): Markdown and other prose files, and `docs/`. */
        val DEFAULT_DOC_PATHS: List<String> =
            listOf(
                "**/*.md",
                "**/*.mdx",
                "**/*.markdown",
                "**/*.adoc",
                "**/*.rst",
                "docs/",
            )
    }
}

/**
 * `delivery.risk` (m2-28): the merge risk assessment that follows a passing merge check under `policy: auto`. The
 * [reviewer] model judges the five dimensions in a read only session of [timeoutMs] at most; code facts read the
 * [sensitivePaths] (impact) and the [oneWayPaths] (rollback cost), globs anchored like `guards.protect`.
 */
data class RiskConfig(
    val reviewer: String? = null,
    val sensitivePaths: List<String> = DEFAULT_SENSITIVE_PATHS,
    val oneWayPaths: List<String> = DEFAULT_ONE_WAY_PATHS,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    companion object {
        /** Dependency and lock files, build and CI config, migrations and SQL. */
        val DEFAULT_SENSITIVE_PATHS: List<String> =
            listOf(
                "**/package.json",
                "**/package-lock.json",
                "**/yarn.lock",
                "**/pnpm-lock.yaml",
                "**/Gemfile",
                "**/Gemfile.lock",
                "**/Cargo.toml",
                "**/Cargo.lock",
                "**/go.mod",
                "**/go.sum",
                "**/requirements*.txt",
                "**/poetry.lock",
                "**/Podfile",
                "**/Podfile.lock",
                "**/Package.resolved",
                "**/*.gradle",
                "**/*.gradle.kts",
                "**/gradle.properties",
                "**/libs.versions.toml",
                "**/gradle/",
                "**/build-logic/",
                "**/Makefile",
                "**/Dockerfile",
                ".github/",
                "**/project.yml",
                "**/Fastfile",
                "**/migrations/**",
                "**/*.sql",
            )
        val DEFAULT_ONE_WAY_PATHS: List<String> = listOf("**/migrations/**")
        const val DEFAULT_TIMEOUT_MS: Long = 600_000
    }
}

/**
 * A kind's pull request delivery (m2-25, story 79): the verified commit is pushed to `loop/<workspace key>` on
 * [remote] from the project repository, and a pull request against [base] is opened or updated on [repo] with the
 * token of [tokenEnvName]. [repo] (`owner/name`) and [tokenEnvName] default to the tracker's own when null, which only
 * a `github` tracker allows. [apiUrl] defaults to the tracker's, else GitHub's. Only the variable's name is kept here,
 * never the token: the host reads it from its env when it delivers.
 */
data class PullRequestConfig(
    val repo: String? = null,
    val tokenEnvName: String? = null,
    /**
     * m5-13: the service of a `keychain:<service>` token, in place of [tokenEnvName]. The value is read by the loader
     * and kept in [WorkflowFile.keychainValues], never here.
     */
    val tokenKeychainService: String? = null,
    val base: String = DEFAULT_BASE,
    val remote: String = DEFAULT_REMOTE,
    val apiUrl: String? = null,
    /** `pull_request.merge` (m2-26): present, an approved pull request is merge checked and merged; null keeps m2-25. */
    val merge: MergeConfig? = null,
    /**
     * m5-14: `allow_classic_token`, true lets the preflight accept a token of its own that is neither fine grained
     * (`github_pat_`) nor a GitHub App installation token (`ghs_`). False by default. With no token of its own the pull
     * request uses the tracker's, which the tracker's own `allow_classic_token` covers.
     */
    val allowClassicToken: Boolean = false,
    /**
     * Loop-221: `milestone_bases`, the branch each milestone title maps to, such as `{ M5: release/m5 }`, each a name
     * [loop.api.BranchName.isBase] takes. An issue in a mapped milestone has that branch as its base, any other has
     * [base]; empty by default. See `loop.core.delivery.IssueBase`.
     */
    val milestoneBases: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_BASE: String = "main"
        const val DEFAULT_REMOTE: String = "origin"
    }
}

/**
 * A kind's merge of its pull request (m2-26): merged with [method] once the merge check passed, after the CI wait of
 * [ci]. A rebase is never a method, since it rewrites the commits and what merges is no longer what was checked. With
 * [CiMode.Actions] (m3-15) the merge waits for the Actions runs of the merged head: at most [ciTimeoutMs] of answered
 * polls while runs are pending, and [ciNoRun] decides once no run showed up after [ciNoRunGraceMs]. A base that moved
 * after the check only in files that match [recheckSkipPaths] (bl-176), globs anchored at the workspace root like
 * `guards.protect` and empty by default, costs no new round when the pull request changed none of those files.
 */
data class MergeConfig(
    val method: MergeMethod = MergeMethod.Merge,
    val ci: CiMode,
    val ciTimeoutMs: Long = DEFAULT_CI_TIMEOUT_MS,
    val ciNoRun: CiNoRun = CiNoRun.Fail,
    val ciNoRunGraceMs: Long = DEFAULT_CI_NO_RUN_GRACE_MS,
    val recheckSkipPaths: List<String> = emptyList(),
) {
    companion object {
        /** 45 minutes of answered polls while runs are pending. */
        const val DEFAULT_CI_TIMEOUT_MS: Long = 45 * 60_000L

        /** 5 minutes of answered polls with no run before the no run rule decides. */
        const val DEFAULT_CI_NO_RUN_GRACE_MS: Long = 5 * 60_000L
    }
}

/** What a merge waits for on the provider's CI (m2-26): nothing, or the GitHub Actions runs of the merged head (m3-15). */
enum class CiMode(
    val wire: String,
) {
    /** No CI run is waited for: the merge check of Loop is the only gate. */
    None("none"),

    /** The Actions runs of the merged head must be green before the merge (m3-15). */
    Actions("actions"),
}

/**
 * What a merged head with no Actions run at all gets once the grace is over (m3-15): a workflow with `paths-ignore` may
 * start no run for a docs only change, so the operator says whether that passes.
 */
enum class CiNoRun(
    val wire: String,
) {
    /** No run fails the CI wait, the default. */
    Fail("fail"),

    /** No run passes the CI wait. */
    Pass("pass"),
}

/** How a verified result is delivered, by its `delivery.policy` name. */
enum class DeliveryPolicy(
    val wire: String,
) {
    /** It waits as `Waiting(approval)` until `loop approve`, then it is delivered. The default. */
    Human("human"),

    /**
     * It is delivered at once: on the files tracker, the move to the handoff state (m2-03). Needs the opt in
     * `delivery.auto_merge.enabled` (m2-28); with `pull_request.merge` it merges only when the auto merge conditions
     * hold and the merge risk band is low, else it falls back to [Human].
     */
    Auto("auto"),
}

/**
 * A kind's guards (m2-12 and m2-13, plan 6.4): the [protect]ed path globs, anchored at the workspace root, that an
 * attempt's diff against its merge base with [base] must not touch, and the [deny] guards that refute the shortcuts
 * found in that diff, in the test files of the [languages]. [namedLanguages] are the names that `guards.languages` lists,
 * in its order, since [languages] also holds the built in ones, which nobody had to name.
 */
data class GuardsConfig(
    val protect: List<String>,
    val base: String = DEFAULT_BASE,
    val deny: List<DenyGuard> = emptyList(),
    val languages: List<TestLanguage> = TestLanguage.BUILT_IN,
    val namedLanguages: List<String> = emptyList(),
) {
    companion object {
        const val DEFAULT_BASE: String = "main"
    }
}

/** A `guards.deny` entry (m2-13): a shortcut that refutes the diff it is found in. */
enum class DenyGuard(
    val key: String,
) {
    DELETED_TESTS("deleted_tests"),
    ADDED_SKIPS("added_skips"),
    WEAKER_ASSERTIONS("weaker_assertions"),
    ;

    companion object {
        fun of(key: String): DenyGuard? = entries.firstOrNull { it.key == key }
    }
}

/** A line that starts with [start], white space aside, is a comment, unless it starts with [except]. */
data class LineComment(
    val start: String,
    val except: String? = null,
) {
    fun opens(line: String): Boolean = line.startsWith(start) && (except == null || !line.startsWith(except))
}

/**
 * How the deny guards read the tests of one language (m2-13): its test [files] as anchored globs, like
 * `guards.protect`, and the Java regular expressions, `^` and `$` matching at each line, that find a [test]
 * (group 1, when the pattern has one, is the test's name), a [skip] and an [assertion]. A null pattern turns off
 * the guards that need it. Lines that one of [lineComments] opens, and [blockComment] spans that start a line, are
 * left out first, so commenting out a test or an assertion counts as removing it.
 *
 * [testFiles] are the globs of the files that hold nothing but tests, whose lines `diff_size` and the merge risk facts
 * leave out. They are [files], unless the language keeps tests inside its source files, or in files whose name a source
 * file can have too, which must still count.
 *
 * [stringsAndComments] matches a comment or a string, whole, and its second group is what a raw string holds. It reads
 * the file before the lines are read: what spans several lines is taken out, so nothing in it reads as code, and a raw
 * string on one line keeps no quote that could seem to end it. Null for a language that is read line by line.
 *
 * [replaces] names the built in language whose tests this one reads too. The first language whose globs match a file
 * reads it alone, so when a workflow names this one, it takes the place of the built in one.
 *
 * [collected] are the globs of the files, among [files], that the usual test runners of the language collect by their
 * name. `deleted_tests` counts a test of such a file as kept only when such a file still holds it. They are [files],
 * unless the guards also read every file of a test folder, where a runner leaves out a helper.
 */
data class TestLanguage(
    val name: String,
    val files: List<String>,
    val test: String? = null,
    val skip: String? = null,
    val assertion: String? = null,
    val lineComments: List<LineComment> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val testFiles: List<String> = files,
    val replaces: String? = null,
    val stringsAndComments: String? = null,
    val collected: List<String> = files,
) {
    /** True when [other] has the same patterns, whatever its name and its files are, as C and C++ do. */
    fun readsLike(other: TestLanguage): Boolean =
        this == other.copy(name = name, files = files, testFiles = testFiles, collected = collected)

    companion object {
        /**
         * An annotation's arguments, one level of parentheses nested. Every repeated group of the built in patterns
         * is possessive: Java runs a possessive group loop without recursion, so a long input cannot overflow the
         * stack, and nothing is given back to try again.
         */
        private const val ARGS = """(?:\((?:[^()]++|\([^()]*+\))*+\))?+"""

        /** Kotlin with JUnit 4, JUnit 5 and kotlin.test. */
        val KOTLIN =
            TestLanguage(
                name = "kotlin",
                files = listOf("**/src/test/**/*.kt", "**/src/*Test/**/*.kt", "**/*Test.kt", "**/*Tests.kt"),
                test =
                    """@(?:[\w.]+\.)?(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b$ARGS\s*+""" +
                        """(?:@[\w.:]++$ARGS\s*+|(?:public|internal|private|protected|override|open|final|suspend)\s++)*+""" +
                        """fun\s+(`[^`\n]+`|\w+)""",
                skip = """@(?:[\w.]+\.)?(?:Disabled\w*|Ignore)\b""",
                assertion = """\b(?:assert\w*|fail|(?:coV|v)erify\w*)\s*+(?:<(?:[^<>\n]++|<[^<>\n]*+>)*+>\s*+)?+[({]|\bshould[A-Z]\w*+""",
                lineComments = listOf(LineComment("//")),
                blockComment = "/*" to "*/",
            )

        /** Swift with XCTest and Swift Testing. */
        val SWIFT =
            TestLanguage(
                name = "swift",
                files = listOf("**/*Tests.swift", "**/*Test.swift", "**/*Tests/**/*.swift"),
                test =
                    """@Test\b$ARGS\s*+(?:@\w++$ARGS\s*+|(?:public|private|internal|fileprivate|static|final|override|""" +
                        """open|nonisolated|mutating)\s++)*+func\s+(\w+)|\bfunc\s+(test\w*+)\s*+\(""",
                skip = """\bXCTSkip\w*\b|@(?:Test|Suite)\s*\([^\n]*\.disabled\b""",
                assertion = """\bXCT(?:Assert\w*|Fail|Unwrap)\s*\(|#expect\b|#require\b""",
                lineComments = listOf(LineComment("//")),
                blockComment = "/*" to "*/",
            )

        /**
         * The languages every deny guard reads; `guards.languages` adds others, such as those of [NamedTestLanguages], or
         * replaces one by name.
         */
        val BUILT_IN: List<TestLanguage> = listOf(KOTLIN, SWIFT)
    }
}

/**
 * A kind's readiness check (m2-11, plan 6.2): the description sections an issue needs before it is
 * dispatched, by heading text, at least one.
 */
data class ReadyConfig(
    val requireSections: List<String>,
)

/**
 * One check of a verify contract (plan 6.4), one of the core types `command` (m2-03), `file_exists`,
 * `file_matches` and `diff_policy` (m2-12), `changed_line_coverage` (bl-117), or `acceptance_commands` (m2-09),
 * which expands to command checks at verification. [label] is how its events, evidence and findings show it.
 */
sealed interface CheckConfig {
    val label: String

    /**
     * `sh -lc <run>` in the workspace, in a sandbox with the `PATH` order of Loop kept; it passes on exit 0 within
     * [timeoutMs]. [resource] is the kind of resource the
     * check holds while it runs (m4-26), with what its prepare returned as `LOOP_RESOURCE_<KEY>` env, null for none.
     */
    data class Command(
        val run: String,
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        val resource: String? = null,
    ) : CheckConfig {
        override val label: String get() = run
    }

    /** Passes when [path], relative to the workspace and inside it, is a file or a folder. */
    data class FileExists(
        val path: String,
    ) : CheckConfig {
        override val label: String get() = "file_exists $path"
    }

    /** Passes when the regular expression [pattern] is found in the file at [path], `^` and `$` matching at each line. */
    data class FileMatches(
        val path: String,
        val pattern: String,
    ) : CheckConfig {
        override val label: String get() = "file_matches $path /$pattern/"
    }

    /**
     * Passes when the workspace's diff against its merge base with [base] touches none of the [protect]ed path globs
     * (m2-12) and breaks none of the [deny] guards in the test files of the [languages] (m2-13).
     */
    data class DiffPolicy(
        val protect: List<String>,
        val base: String = GuardsConfig.DEFAULT_BASE,
        val deny: List<DenyGuard> = emptyList(),
        val languages: List<TestLanguage> = TestLanguage.BUILT_IN,
    ) : CheckConfig {
        override val label: String
            get() =
                "diff_policy base=$base" +
                    (if (protect.isEmpty()) "" else " protect=${protect.joinToString(",")}") +
                    (if (deny.isEmpty()) "" else " deny=${deny.joinToString(",") { it.key }}")
    }

    /**
     * Passes when the lines the workspace's diff against its merge base with [base] adds or changes are covered at
     * least [minPercent] percent, by the JaCoCo XML reports the [reports] globs find in the workspace (bl-117). Only
     * the lines a report lists with instructions count, so it also passes when no changed line counts. No report, or
     * one that cannot be parsed, means it could not run.
     */
    data class ChangedLineCoverage(
        val reports: List<String>,
        val minPercent: Double,
        val base: String = GuardsConfig.DEFAULT_BASE,
    ) : CheckConfig {
        override val label: String
            get() = "changed_line_coverage base=$base min_percent=${percent(minPercent)} reports=${reports.joinToString(",")}"
    }

    /**
     * The commands of the issue's acceptance criteria (m2-09): at verification each one becomes a [Command]
     * check with [timeoutMs], in criteria order, in its place in the check list. The criteria without a
     * command are judgment calls, listed in the evidence and never passed.
     */
    data class AcceptanceCommands(
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ) : CheckConfig {
        override val label: String get() = "acceptance_commands"
    }

    /**
     * First-class iOS test check: builds inside Loop's closed check sandbox, stages and audits Mach-O bundles on the
     * host, confines the app and runner (when [sandboxMode] is [IosSandboxMode.Sandboxed]), and runs only
     * `xcodebuild test-without-building` on an ephemeral simulator.
     */
    data class IosUiTest(
        val project: String? = null,
        val workspace: String? = null,
        val scheme: String,
        /** The test plan of [scheme] to run, null for its default one. */
        val testPlan: String? = null,
        val sandboxMode: IosSandboxMode = IosSandboxMode.Sandboxed,
        val deviceType: String? = null,
        val runtime: String? = null,
        val onlyTesting: List<String> = emptyList(),
        val allowLocalhost: Boolean = false,
        val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ) : CheckConfig {
        override val label: String
            get() {
                val target = workspace ?: project.orEmpty()
                val mode = if (sandboxMode == IosSandboxMode.Unconfined) " (unconfined)" else ""
                val plan = testPlan?.let { " -testPlan $it" }.orEmpty()
                return "ios_ui_test $target -scheme $scheme$plan$mode"
            }
    }

    companion object {
        /** One hour: a check is the only limit on itself, stall detection only watches runner events. */
        const val DEFAULT_TIMEOUT_MS: Long = 3_600_000L

        /** A percentage as written for people: `80` for a whole number, else its shortest decimal form, `62.5`. */
        fun percent(value: Double): String =
            BigDecimal
                .valueOf(value)
                .stripTrailingZeros()
                .toPlainString()
    }
}

/** How `ios_ui_test` runs the iOS app and test runner on the ephemeral simulator. */
enum class IosSandboxMode(
    val wire: String,
) {
    /** Confines the app, runner, and simulator daemons via injected Seatbelt dylibs. Auto merge stays allowed. */
    Sandboxed("sandboxed"),

    /** Runs `test-without-building` on a normal simulator without app confinement. Auto merge is vetoed. */
    Unconfined("unconfined"),
}

/** Validation rules for Xcode `-only-testing:` identifiers accepted from workflow config and agent broker calls. */
object IosTestIdentifiers {
    const val MAX_COUNT = 50
    const val MAX_LENGTH = 200

    /** Letters, digits and `_./-`, plus `(`, `)` and `:` for a Swift Testing function such as `AppTests/Cart/total(of:)`. */
    val VALID = Regex("^[A-Za-z0-9_][A-Za-z0-9_./():-]*$")

    fun isValid(identifier: String): Boolean =
        identifier.length in 1..MAX_LENGTH &&
            ".." !in identifier &&
            !identifier.startsWith("-") &&
            VALID.matches(identifier)
}

/** A resolved `$NAME` reference: the variable and the key that used it. Never its value. */
data class EnvRef(
    val name: String,
    val keyPath: String,
)

/**
 * Plan 10.3 (m2-18): attempt files older than [retentionDays] are pruned when `loop run` starts. The
 * plan's machine level `store` and `otlp` keys are not read: `LOOP_HOME` sets the store, and OTLP is M3.
 */
data class ObservabilityConfig(
    val retentionDays: Int = DEFAULT_RETENTION_DAYS,
) {
    companion object {
        const val DEFAULT_RETENTION_DAYS: Int = 90
    }
}

/** Spec 5.3.2. */
data class PollingConfig(
    val intervalMs: Long = 30_000L,
)

/**
 * Spec 5.3.4. Parsed and validated here, run by the workspace hooks. [onTokenThreshold] (m1-38) and
 * [onBudgetWarning] (m2-20) are Loop's own hooks, run on the host, in the project folder with `LOOP_WORKSPACE` since
 * Loop-304, once per `token_threshold` or `budget_warning` event; they never fail or stop the attempt.
 * [onHumanNeeded] (m4-30) runs on the host, in the project folder, once per notice to a human, with the notice as JSON
 * on stdin; a failure records `hook_failed` and the run goes on.
 */
data class HooksConfig(
    val afterCreate: String? = null,
    val beforeRun: String? = null,
    val afterRun: String? = null,
    val beforeRemove: String? = null,
    val timeoutMs: Long = 60_000L,
    val onTokenThreshold: String? = null,
    val onBudgetWarning: String? = null,
    val onHumanNeeded: String? = null,
    /**
     * `hooks.env_allow` (m5-12): the host variable names every hook keeps, notice hooks included, beside the basic
     * names, the `LOOP_*` variables Loop sets and the git pins. Every other host variable is left out. A name
     * `WORKFLOW.md` references as `$NAME` still never passes, see [WorkflowConfig.hookEnvAllowed].
     */
    val envAllow: Set<String> = emptySet(),
)

/**
 * Spec 5.3.5, plus Loop's `agent.env` (bl-01), `agent.env_allow` (m5-11), `agent.max_wake_turns` (m4-03), `agent.max_concurrent_agents_by_tracker`
 * (m4-15) and `agent.max_concurrent_verifications` (bl-188).
 */
data class AgentConfig(
    val maxConcurrentAgents: Int = 10,
    val maxTurns: Int = 20,
    val maxRetryBackoffMs: Long = 300_000L,
    /** Keys are trimmed and lowercased states; invalid entries are dropped. */
    val maxConcurrentAgentsByState: Map<String, Int> = emptyMap(),
    /**
     * `agent.max_concurrent_agents_by_tracker` (m4-15): the attempts each tracker id may run at once, beside the two
     * limits above. A tracker with no entry has no limit of its own. Keys are tracker ids of the workflow and values are
     * positive, which the loader checked: unlike the per state caps, a bad entry is refused, not ignored.
     */
    val maxConcurrentAgentsByTracker: Map<String, Int> = emptyMap(),
    /**
     * `agent.env`: names added to the agent env of every attempt, values as written. Each `{workspace}` is
     * replaced by the attempt's workspace path when the runner builds the env, nothing else is expanded.
     */
    val env: Map<String, String> = emptyMap(),
    /**
     * `agent.env_allow` (m5-11): the host variable names an agent, a check and the merge risk reviewer keep, beside the
     * basic names, the runner's own and Loop's. Every other host variable is left out. A name `WORKFLOW.md` references
     * as `$NAME` still never passes.
     */
    val envAllow: Set<String> = emptySet(),
    /**
     * `agent.max_wake_turns`: the wake turns an attempt may run, turns that read the notification of a background task
     * run an earlier turn started. They never count against [maxTurns]; reaching this cap ends the attempt with
     * `max_wake_turns`, so a chatty background task cannot keep it alive forever.
     */
    val maxWakeTurns: Int = 30,
    /**
     * `agent.max_concurrent_verifications` (bl-188): the verification builds and merge check builds that run at once,
     * a positive integer. Null, the default, falls back to [maxConcurrentAgents], see [buildCapacity].
     */
    val maxConcurrentVerifications: Int? = null,
) {
    /** The capacity of the build gate: [maxConcurrentVerifications], else [maxConcurrentAgents]. */
    val buildCapacity: Int
        get() = maxConcurrentVerifications ?: maxConcurrentAgents
}

/**
 * Loop's spend budgets (m2-20) and token thresholds (m1-38). Each budget is opt in: null, the default, is no
 * budget. Tokens are the absolute total, cache reads included (m1-08), dollars the runner's `total_cost_usd`.
 * [perAttemptTokens] and [perAttemptUsd] measure one attempt, [perIssueTokens] and [perIssueUsd] every attempt of
 * the issue, [perDayTokens] and [perDayUsd] every attempt of the project in the last 24 hours. At 80 percent of a
 * budget the attempt warns, past it the attempt stops and the issue is parked with `budget`. Every
 * [tokenThresholdEvery] tokens the attempt records a `token_threshold` event and goes on; 0 turns thresholds off.
 */
data class BudgetsConfig(
    val perAttemptTokens: Long? = null,
    val tokenThresholdEvery: Long = 10_000_000L,
    val perAttemptUsd: Double? = null,
    val perIssueTokens: Long? = null,
    val perIssueUsd: Double? = null,
    val perDayTokens: Long? = null,
    val perDayUsd: Double? = null,
)

/**
 * Loop's context limits (plan 8.2 and 8.4), parsed and validated from m1-17 and enforced from M3. The
 * limits are fractions of a model's window: [softLimit] rotates the session at the next turn boundary,
 * [hardLimit] stops the turn and rotates, [promptLimit] caps the rendered prompt alone, with
 * `prompt_limit <= soft_limit <= hard_limit`. [toolOutputTokens] caps a tool output shown to the model,
 * [maxRotations] the rotations of one attempt. [windows] maps `provider/model` to its window in tokens:
 * [DEFAULT_WINDOWS] with the configured entries added or overriding them.
 */
data class ContextConfig(
    val softLimit: Double = DEFAULT_SOFT_LIMIT,
    val hardLimit: Double = DEFAULT_HARD_LIMIT,
    val promptLimit: Double = 0.05,
    val toolOutputTokens: Int = 2000,
    val maxRotations: Int = 5,
    val windows: Map<String, Long> = DEFAULT_WINDOWS,
) {
    companion object {
        /** The soft limit when the workflow sets none, the early rotation at a turn's end. */
        const val DEFAULT_SOFT_LIMIT = 0.20

        /**
         * The hard limit when the workflow sets none (m4-02, bl-144): 0.21, not 0.25. The hard limit fires on the first
         * report at or above it, so a session peaks above it by up to one request; 0.21 leaves room for that jump under
         * the 25 percent rule.
         */
        const val DEFAULT_HARD_LIMIT = 0.21

        /**
         * The windows Loop ships: the current Claude models with the window of Anthropic's models overview, the window of the pinned Codex model, the
         * `modelContextWindow` codex reported in the M3 exit run (m4-02), and the shipped Gemini models supported
         * through the ACP runner. A model with a smaller window than the others, such as Claude Haiku 4.5, is left out on
         * purpose: a runner with no known model takes the smallest window here for its prompt limit (m3-13). Its sessions
         * get their limits from the window Claude Code reports.
         */
        val DEFAULT_WINDOWS: Map<String, Long> =
            mapOf(
                "anthropic/claude-fable-5-2" to 1_000_000L,
                "anthropic/claude-opus-5-6" to 1_000_000L,
                "anthropic/claude-opus-5-5" to 1_000_000L,
                "anthropic/claude-sonnet-5-6" to 1_000_000L,
                "anthropic/claude-sonnet-5-5" to 1_000_000L,
                "anthropic/claude-haiku-5-5" to 1_000_000L,
                "openai/gpt-6.1-sol" to 475_000L,
                "google/gemini-4-neon-high" to 1_048_576L,
                "google/gemini-4-neon-medium" to 1_048_576L,
                "google/gemini-4-neon-low" to 1_048_576L,
                "google/gemini-4-neon-xhigh" to 1_048_576L,
                "google/gemini-3.8-flash-high" to 1_048_576L,
                "google/gemini-3.8-flash-medium" to 1_048_576L,
                "google/gemini-3.8-flash-low" to 1_048_576L,
            )
    }
}

/**
 * Loop's attempt caps (spec decisions answer 5). After [maxAttempts] consecutive
 * failed attempts the issue is parked. After [maxContinuations] consecutive normal
 * exits that change neither the issue state nor its labels, the issue is parked too.
 */
data class RetriesConfig(
    val maxAttempts: Int = 5,
    val maxContinuations: Int = 3,
)

/**
 * Spec 5.3.6. [command] is kept as the raw shell string, the policy values
 * pass through untouched.
 */
data class CodexConfig(
    val command: String = "codex app-server",
    val approvalPolicy: ConfigValue? = null,
    val threadSandbox: ConfigValue? = null,
    val turnSandboxPolicy: ConfigValue? = null,
    val turnTimeoutMs: Long = 3_600_000L,
    val readTimeoutMs: Long = 5_000L,
    /** Zero or negative disables stall detection. */
    val stallTimeoutMs: Long = 300_000L,
)

/** A front matter value with no kaml types, for adapter owned and pass-through keys. */
sealed interface ConfigValue {
    data class Str(
        val value: String,
    ) : ConfigValue

    data class ListValue(
        val items: List<ConfigValue>,
    ) : ConfigValue

    data class MapValue(
        val entries: Map<String, ConfigValue>,
    ) : ConfigValue

    data object Null : ConfigValue
}
