package loop.runner.acp

import loop.api.SandboxNeeds
import loop.runner.process.AgentHome
import loop.runner.process.AgentKeychain
import loop.runner.process.SafeTree
import loop.runner.process.SecurityCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant

/**
 * agy's agent home (m5-22b, the spec's open question 12, decided 2026-12-03): `<LOOP_HOME>/agy-home`, outside every
 * workspace, that `agy` runs with as its `HOME` under `sandbox.kind: seatbelt`. `agy` keeps its login only in the
 * default keychain of its `HOME` (it stores it with `/usr/bin/security`, the item of service [SERVICE] and account
 * [ACCOUNT]), so under this `HOME` the login lands in the agent keychain `Library/Keychains/agent.keychain-db`, never in
 * the owner's login keychain, which no profile reads.
 *
 * The home is shared by every attempt and the merge risk reviewer, so nothing a session writes lives there: each
 * session's `--gemini-dir` is a folder of its own in `<LOOP_HOME>/agy` ([AgyIsolationDir]), named relative to this home.
 * What `agy` loads there at start is written by Loop ([writeConfig]) and unwritable in every profile ([config]): its
 * default gemini dir `.gemini`, which its language server reads whatever `--gemini-dir` says, and `Library/Preferences`,
 * where `security` keeps the search list. Of the home, every profile writes only the keychain folder ([needs]); the sign
 * in also writes its own gemini dir [signInDir], emptied before each sign in and never read by a session.
 */
class AgyAgentHome(
    root: Path,
) : AgentHome {
    override val root: Path = root.toAbsolutePath().normalize()

    override val agentKeychain: AgentKeychain = AgentKeychain(this.root)

    override val runtime: String = "agy"

    override val signInCommand: String = SIGN_IN_COMMAND

    override val loginItem: String = "$SERVICE of the account $ACCOUNT"

    /** `agy`'s default gemini dir under this `HOME`, written by Loop with the strict settings, never writable. */
    val defaultGeminiDir: Path = this.root.resolve(DEFAULT_GEMINI_DIR)

    /** The `--gemini-dir` of the sign in, relative to the home: [SIGN_IN_DIR]. */
    val signInDir: Path = this.root.resolve(SIGN_IN_DIR)

    override val config: List<Path> = listOf(agentKeychain.preferences, defaultGeminiDir)

    /**
     * What a session needs in the agent's or the reviewer's profile, which also writes its own `--gemini-dir` as its
     * temporary folder: the agent home readable, of it only the keychain folder writable (`security` makes a lock file
     * there, and a token refresh stores the new token), its config never, the mach services of
     * [AgentKeychain.MACH_SERVICES], the hosts of [AgySandbox.HOSTS], and the DNS resolver's socket of [UNIX_SOCKETS],
     * which only the reviewer's profile keeps.
     */
    fun needs(): SandboxNeeds =
        SandboxNeeds(
            home = root,
            stateFolders = listOf(agentKeychain.keychains),
            config = config,
            machServices = AgentKeychain.MACH_SERVICES,
            hosts = AgySandbox.HOSTS,
            unixSockets = UNIX_SOCKETS.map { Path.of(it) },
        )

    /**
     * What the sign in needs: as a session, keeping the DNS resolver's socket of [UNIX_SOCKETS], and its own gemini dir
     * [signInDir] writable.
     */
    override fun signInNeeds(): SandboxNeeds = needs().copy(stateFolders = listOf(agentKeychain.keychains, signInDir))

    /**
     * Makes the agent home's folders, mode 0700, and rewrites what `agy` loads there: `.gemini` emptied and given only
     * `antigravity-cli/settings.json` with the strict settings ([AgyIsolationDir.SETTINGS_JSON]). Removals never follow
     * a link. Run before each start of `agy` in the agent home; [writeSignInDir] also empties the sign in's gemini dir.
     */
    override fun writeConfig() =
        AgentHome.withConfigLock(root) {
            listOf(root, agentKeychain.preferences).forEach(AgentKeychain::ownFolder)
            agentKeychain.ownKeychains()
            removeMovedAside()
            SafeTree.deleteTree(defaultGeminiDir, "could not empty $defaultGeminiDir")?.let { throw IllegalStateException(it) }
            val settings = defaultGeminiDir.resolve(SETTINGS_SUBDIR)
            listOf(defaultGeminiDir, settings).forEach(AgentKeychain::ownFolder)
            SafeTree.writeAtomically(settings, SETTINGS_FILE, AgyIsolationDir.SETTINGS_JSON)
        }

    /**
     * Empties the sign in's gemini dir [signInDir], so the sign in starts from nothing. The sign in's profile writes it,
     * so a process the sign in left running may swap a folder of it for a link: it is first moved aside in one rename into
     * the agent home's root, which no profile writes ([SafeTree.remove]), then made again, mode 0700, never through a
     * link. A link in its place is removed alone. Throws naming why it could not.
     */
    fun writeSignInDir() {
        if (Files.isSymbolicLink(signInDir)) Files.delete(signInDir)
        SafeTree.remove(signInDir, root, "could not empty $signInDir")?.let { throw IllegalStateException(it) }
        Files.createDirectory(signInDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(AgentKeychain.FOLDER_MODE)))
        AgentKeychain.chmod(signInDir, AgentKeychain.FOLDER_MODE)
        AgentKeychain.checkFolder(signInDir, root)
    }

    /** Removes what a removal moved aside in the agent home's root and could not delete, which no profile writes. */
    private fun removeMovedAside() {
        val moved = Files.newDirectoryStream(root, "${SafeTree.QUARANTINE_PREFIX}*").use { it.toList() }
        moved.forEach { SafeTree.deleteTree(it, "could not remove $it")?.let { why -> throw IllegalStateException(why) } }
    }

    /**
     * Whether the agent keychain holds `agy`'s login item, service [SERVICE] and account [ACCOUNT], read by its
     * attributes, never its value, see [AgentKeychain.hasItem].
     */
    override fun hasLogin(security: SecurityCommand): Result<Boolean> = agentKeychain.hasItem(security, SERVICE, ACCOUNT)

    /** When `agy` last saved its login item, from its attributes, see [AgentKeychain.itemSavedAt]. */
    override fun loginSavedAt(security: SecurityCommand): Result<Instant?> = agentKeychain.itemSavedAt(security, SERVICE, ACCOUNT)

    /**
     * `agy`'s binary holds "Already authenticated." and "User already authenticated": whether `agy acp --login` ends well
     * without a save when its login still works is not known without a real login (Loop-300), so an unchanged item from
     * before the sign in is taken as the login, and the sign in says so.
     */
    override val loginMayBeKept: Boolean = true

    /** The argv of `agy`'s own login at the real path [agy]: `acp --login` with the sign in's gemini dir. */
    fun signInArgv(agy: Path): List<String> = listOf(agy.toString(), "acp", "--login", "--gemini-dir", SIGN_IN_DIR)

    override fun toString(): String = "AgyAgentHome($root)"

    companion object {
        /**
         * The DNS resolver's socket, through which `agy` resolves its hosts' names outside a proxy: the sign in of its
         * agent home and the Gemini merge risk reviewer (Loop-311). A profile that reaches only loopback, the agent's,
         * leaves it out (m5-33, review round 1 of #277): the proxy resolves the names, and a lookup of a name made of
         * data would carry it out past the proxy.
         */
        val UNIX_SOCKETS: List<String> = listOf("/private/var/run/mDNSResponder")

        /** The folder of the agent home in `LOOP_HOME`. */
        const val FOLDER = "agy-home"

        /** The command that makes the agent home and its keychain and signs `agy` in there. */
        const val SIGN_IN_COMMAND = "loop sign-in agy"

        /** The service of `agy`'s login item, as agy 1.5.24 stores it. */
        const val SERVICE = "gemini"

        /** The account of `agy`'s login item, as agy 1.5.24 stores it. */
        const val ACCOUNT = "antigravity"

        /** The agent home of `LOOP_HOME` [loopHome]. */
        fun of(loopHome: Path): AgyAgentHome = AgyAgentHome(loopHome.resolve(FOLDER))

        private const val DEFAULT_GEMINI_DIR = ".gemini"
        private const val SIGN_IN_DIR = "sign-in"
        private const val SETTINGS_SUBDIR = "antigravity-cli"
        private const val SETTINGS_FILE = "settings.json"
    }
}
