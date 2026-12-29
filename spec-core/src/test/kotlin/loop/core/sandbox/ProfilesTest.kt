package loop.core.sandbox

import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.ResourceSandboxNeeds
import loop.api.SandboxNeeds
import loop.api.SandboxNetwork
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.core.audit.DenyPaths
import loop.core.workflow.WorkflowError
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-18, story 151: the agent's profile, built in the core from the workflow's `sandbox:` block, the deny list, the
 * runner's declared needs and the attempt's paths. Every rule names a real path, so the test's folders are real paths
 * too, and it runs on Linux as on macOS. The root sits in the module's `build/tmp`, never in the JVM's temporary folder,
 * and its name never starts with `loop`: on Linux, and inside Loop's own check profile, where the JVM's temporary folder
 * is the check's `/private/tmp/loop-check-*` (m5-40), every profile denies Loop's entries `/tmp/loop*`, which would deny
 * the whole test home.
 */
class ProfilesTest {
    private val root: Path = createTempDirectory(Path.of("build/tmp").createDirectories(), "sandbox-profiles").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val userTemp: Path = root.resolve("T").createDirectories()
    private val userCache: Path = root.resolve("C").createDirectories()
    private val loopHome: Path = home.resolve(".loop").createDirectories()
    private val workspaceRoot: Path = userTemp.resolve("loop_workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("Loop-131").createDirectories()
    private val attemptTemp: Path = userTemp.resolve("loop-attempt-7").createDirectories()
    private val settings: Path = userTemp.resolve("loop-claude-settings-7/settings.json")
    private val socket: Path = userTemp.resolve("loop/a1b2c3d4.sock")
    private val state: Path = home.resolve(".claude").createDirectories()
    private val login: Path = home.resolve(".claude.json")
    private val bin: Path = root.resolve("bin").createDirectories()
    private val gitCore: Path = root.resolve("git-core").createDirectories()

    private val host =
        HostPaths(
            home = home,
            userTemp = userTemp,
            userCache = userCache,
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = listOf(bin, root.resolve("absent")).joinToString(":"),
            gitExecPath = listOf(gitCore),
        )

    private val attempt =
        AttemptPaths(
            workspace = workspace,
            workspaceRoot = workspaceRoot,
            temp = attemptTemp,
            loopHome = loopHome,
            settingsFile = settings,
            brokerSocket = socket,
        )

    private val sandbox =
        SandboxConfig(
            kind = "seatbelt",
            writable = listOf(home.resolve(".gradle")),
            readOnly = listOf(home.resolve(".gradle/init.d")),
            readHome = listOf(home.resolve(".m2")),
            denyRead = listOf(home.resolve("secrets"), Path.of("/opt/company/keys")),
        )

    private fun profile(
        config: SandboxConfig = sandbox,
        deny: DenyList = DenyList(),
        needs: SandboxNeeds = SandboxNeeds(stateFolders = listOf(state), login = listOf(login)),
        hostPaths: HostPaths = host,
    ): SandboxProfile = Profiles.agent(config, deny, needs, attempt, hostPaths).getOrThrow()

    /** The folder `sandbox.writable` names, pinned in every profile that writes it (review round 5 of #220). */
    private val gradle: Path = home.resolve(".gradle")

    private fun subpath(path: Path) = SandboxPath(path.toString(), Match.Subpath)

    private fun literal(path: Path) = SandboxPath(path.toString(), Match.Literal)

    /** The pin of the attempt's temporary folder, which only the check and holdout profiles carry (m5-40). */
    private fun checkTempPin(name: String) = if (name == "check" || name == "holdout") listOf(literal(attemptTemp)) else emptyList()

    /** Whether [rules] cover [path] as a sandbox would match it. */
    private fun covers(
        rules: List<SandboxPath>,
        path: Path,
    ): Boolean =
        rules.any { rule ->
            val text = path.toString()
            when (rule.match) {
                Match.Literal -> text == rule.path
                Match.Subpath -> text == rule.path || text.startsWith(rule.path + "/")
                Match.Prefix -> text.startsWith(rule.path)
            }
        }

    private val agentHome: Path = loopHome.resolve("claude-code-home").createDirectories()

    /**
     * The folder of one issue's Claude Code sessions, its temporary folder in the profile, under the `loop` prefix of the
     * user temporary folder: its config folder `config` (`CLAUDE_CONFIG_DIR`) and its `tmp`.
     */
    private val issueFolder: Path = userTemp.resolve("loop-claude-issue-1").createDirectories()
    private val sessionConfig: Path = issueFolder.resolve("config")
    private val otherIssue: Path = userTemp.resolve("loop-claude-issue-2").createDirectories()
    private val claudeAttempt = attempt.copy(temp = issueFolder)

    /** Claude Code's session state, written in the issue's config folder. */
    private val sessionState =
        listOf(
            "projects/-w/s-1.jsonl",
            "sessions/x",
            "backups/.claude.json.backup.1",
            "shell-snapshots/snapshot-zsh-1.sh",
            "session-env/s-1/hook-0.sh",
            "todos/x",
            ".claude.json",
            ".claude.json.tmp.9140.014b21e0d2ae",
            "history.jsonl",
        ).map { sessionConfig.resolve(it) }

    /** What Claude Code loads as config, instructions or code, and Loop writes: in the agent home and the issue's config folder. */
    private val configNames = listOf("settings.json", "CLAUDE.md", "agents", "skills", "commands", "plugins")
    private val unwritableInHome =
        listOf(
            "Library/Preferences/com.apple.security.plist",
            ".claude/settings.json",
            ".claude/CLAUDE.md",
            ".claude/agents/x.md",
            ".claude/skills/x/SKILL.md",
            ".claude/commands/x.md",
            ".claude/plugins/x.json",
        ).map { agentHome.resolve(it) } +
            listOf("settings.json", "CLAUDE.md", "agents/x.md", "skills/x/SKILL.md", "commands/x.md", "plugins/x.json").map {
                sessionConfig.resolve(it)
            }

    /**
     * What Claude Code's runner declares (ClaudeAgentHome.needs): of the agent home only the keychain folder writable, and
     * the locks of its secure storage by their literal path (Loop-300).
     */
    private val claudeNeeds =
        SandboxNeeds(
            home = agentHome,
            stateFolders = listOf(agentHome.resolve("Library/Keychains")),
            stateLocks = listOf(".storage-write.lock", ".oauth_refresh.lock").map { agentHome.resolve(".claude/$it") },
            config =
                listOf(agentHome.resolve("Library/Preferences")) + configNames.map { agentHome.resolve(".claude/$it") } +
                    configNames.map { sessionConfig.resolve(it) },
        )

    /** What the sign in declares (ClaudeAgentHome.signInNeeds): the keychain folder, the agent home's claude json and its storage lock. */
    private val signInNeeds =
        claudeNeeds.copy(
            stateFiles = listOf(agentHome.resolve(".claude/.claude.json")),
            stateLocks = listOf(agentHome.resolve(".claude/.storage-write.lock")),
            config = listOf(agentHome.resolve("Library/Preferences")) + configNames.map { agentHome.resolve(".claude/$it") },
        )

    private fun reviewer(needs: SandboxNeeds) = Profiles.reviewer(sandbox, DenyList(), needs, claudeAttempt, host)

    /** Whether a process under [profile] reads [path], the rules applied in the order Seatbelt applies them, the last match winning. */
    private fun readable(
        profile: SandboxProfile,
        path: Path,
    ): Boolean {
        var allowed = !covers(profile.closed, path)
        if (covers(profile.writable + profile.readable + profile.readOnly, path)) allowed = true
        if (covers(profile.denied, path)) allowed = false
        if (covers(profile.exceptions, path)) allowed = true
        if (covers(profile.secrets, path)) allowed = false
        return allowed
    }

    /** Whether a process under [profile] writes [path], in the same order. */
    private fun writable(
        profile: SandboxProfile,
        path: Path,
    ): Boolean {
        var allowed = covers(profile.writable, path)
        if (covers(profile.denied, path)) allowed = false
        if (covers(profile.exceptions, path) && covers(profile.writable, path)) allowed = true
        if (covers(profile.readOnly + profile.unwritable, path)) allowed = false
        if (covers(profile.secrets, path)) allowed = false
        return allowed
    }

    @Test
    fun `Loop-252 a runner's config denies writes and opens no read, in the agent, reviewer and sign in profiles`() {
        val documents = home.resolve("Documents").createDirectories()
        val needs = claudeNeeds.copy(config = claudeNeeds.config + listOf(documents))
        val profiles =
            listOf(
                "agent" to Profiles.agent(sandbox, DenyList(), needs, claudeAttempt, host),
                "reviewer" to reviewer(needs),
                "sign in" to Profiles.agentHome(sandbox, DenyList(), signInNeeds.copy(config = needs.config), loopHome, signInTemp, host),
            )
        for ((name, built) in profiles) {
            val profile = built.getOrThrow()
            assertFalse(readable(profile, documents.resolve("x")), "the $name profile reads a config path no other rule opens")
            assertFalse(writable(profile, documents.resolve("x")), "the $name profile writes a config path")
            assertContains(profile.unwritable, subpath(documents), "the $name profile")
            assertFalse(covers(profile.readOnly + profile.readable, documents), "the $name profile opens the config path to reading")
            unwritableInHome.forEach { assertFalse(writable(profile, it), "the $name profile writes $it") }
        }
    }

    /** Every kind of profile, built with [deny]: agent, reviewer, check, holdout, hook (through `build`), git and agent home. */
    private fun everyProfile(deny: DenyList): List<Pair<String, SandboxProfile>> {
        val project = root.resolve("project").createDirectories()
        return listOf(
            "agent" to Profiles.agent(sandbox, deny, claudeNeeds, claudeAttempt, host),
            "reviewer" to Profiles.reviewer(sandbox, deny, claudeNeeds, claudeAttempt, host),
            "check" to Profiles.check(sandbox, deny, attempt, host),
            "holdout" to Profiles.holdout(sandbox, deny, attempt, host),
            "hook" to Profiles.hook(sandbox, deny, attempt, host, project),
            "git" to Profiles.git(sandbox, deny, attempt, host),
            "agent home" to Profiles.agentHome(sandbox, deny, signInNeeds, loopHome, signInTemp, host),
        ).map { (name, built) -> name to built.getOrThrow() }
    }

    @Test
    fun `the tool caches of the user temporary and cache folders are read only in every profile, the folders stay writable`() {
        val caches =
            listOf(
                SandboxPath(userTemp.resolve("xcrun_db").toString(), Match.Prefix),
                subpath(userCache.resolve("clang")),
                subpath(userCache.resolve("com.apple.DeveloperTools")),
            )
        for ((name, profile) in everyProfile(DenyList())) {
            assertTrue(profile.unwritable.containsAll(caches), "$name: every tool cache is unwritable: ${profile.unwritable}")
            // An unwritable path is denied writes only, after every allow: it stays readable, and is no audit violation.
            for (cache in caches) {
                assertFalse(cache in profile.denied + profile.secrets + profile.readOnly, "$name: $cache is denied writes only")
            }
        }
        for (name in listOf("agent", "check", "holdout", "hook")) {
            val profile = everyProfile(DenyList()).first { it.first == name }.second
            assertTrue(subpath(userTemp) in profile.writable, "$name: the user temporary folder stays writable")
            assertTrue(subpath(userCache) in profile.writable, "$name: the user cache folder stays writable")
        }
    }

    @Test
    fun `a link at the name of a tool cache folder is named itself, never followed`() {
        val elsewhere = root.resolve("elsewhere").createDirectories()
        Files.createSymbolicLink(userCache.resolve("clang"), elsewhere)
        for ((name, profile) in everyProfile(DenyList())) {
            assertTrue(subpath(userCache.resolve("clang")) in profile.unwritable, "$name: the rule names the link")
            assertFalse(profile.unwritable.any { it.path.startsWith(elsewhere.toString()) }, "$name: no rule names the link's target")
        }
    }

    @Test
    fun `gh-334 no silent path of any profile matches DenyPaths, holds a deny path or sits under Library Keychains`() {
        val deploy = bin.resolve("deploy").toString()
        val deny = DenyList(DenyList.BUILT_IN + DenyEntry("deploy", DenyClass.Violation, listOf("deploy"), listOf(deploy)))
        val denyPaths = DenyPaths.of(loopHome, home, host.keychainFile, deny, sandbox.denyRead)
        val keychains = home.resolve("Library/Keychains")
        for ((name, profile) in everyProfile(deny)) {
            val silent = profile.silentRead + profile.silentWrite
            assertTrue(profile.silentRead.isNotEmpty() && profile.silentWrite.isNotEmpty(), "the $name profile has no silent path")
            for (entry in silent) {
                assertFalse(denyPaths.matches(entry.path), "the $name profile silences ${entry.path}, a deny path")
                assertFalse(Path.of(entry.path).startsWith(keychains), "the $name profile silences ${entry.path} in Library/Keychains")
                assertFalse(keychains.toString().startsWith(entry.path), "the $name profile silences a path that covers Library/Keychains")
                if (entry.match != Match.Literal) {
                    val held =
                        denyPaths.entryPaths.filter {
                            if (entry.match == Match.Prefix) it.toString().startsWith(entry.path) else it.startsWith(Path.of(entry.path))
                        }
                    assertEquals(emptyList(), held, "the $name profile silences ${entry.path}, which holds a deny path")
                }
            }
            for (entry in profile.silentRead) {
                assertTrue(covers(profile.closed, Path.of(entry.path)), "the $name profile silences ${entry.path}, outside a closed folder")
            }
        }
    }

    @Test
    fun `gh-334 every builder carries the same silent lists`() {
        val profiles = everyProfile(DenyList())
        val expectedRead =
            listOf(
                literal(home.resolve(".CFUserTextEncoding")),
                literal(home.resolve("Library/Preferences/.GlobalPreferences.plist")),
                literal(home.resolve("Library/Preferences/.GlobalPreferences_m.plist")),
                SandboxPath(home.resolve("Library/Preferences/ByHost").toString() + "/.GlobalPreferences.", Match.Prefix),
                literal(home.resolve("Library/Preferences/com.apple.dt.Xcode.plist")),
                literal(home.resolve("Library/Preferences/com.apple.dt.xcodebuild.plist")),
                literal(home.resolve("Library/Internet Plug-Ins")),
            )
        val expectedMach =
            listOf(
                "com.apple.SystemConfiguration.configd",
                "com.apple.DiskArbitration.diskarbitrationd",
                "com.apple.CoreServices.coreservicesd",
            )
        // The low count lookups every process makes about once stay reported (review of #338).
        val reported = listOf("com.apple.analyticsd", "com.apple.system.notification_center", "com.apple.system.opendirectoryd.libinfo")
        for ((name, profile) in profiles) {
            assertEquals(expectedRead, profile.silentRead, "the $name profile's silent reads")
            assertEquals(listOf(SandboxPath("/dev/tty", Match.Literal)), profile.silentWrite, "the $name profile's silent writes")
            assertEquals(expectedMach, profile.silentMachServices, "the $name profile's silent mach services")
            assertTrue(reported.none { it in profile.silentMachServices }, "the $name profile silences a low count lookup")
        }
    }

    @Test
    fun `review of 338 a silent entry linked out of the home is dropped, in every builder, the git one included`() {
        val outside = root.resolve("outside").createDirectories().toRealPath()
        val encoding = outside.resolve("encoding").also { it.writeText("0:0") }
        val plugIns = outside.resolve("plug-ins").createDirectories()
        Files.createSymbolicLink(home.resolve(".CFUserTextEncoding"), encoding)
        Files.createSymbolicLink(home.resolve("Library").createDirectories().resolve("Internet Plug-Ins"), plugIns)
        val realHome = home.toRealPath()
        for ((name, profile) in everyProfile(DenyList())) {
            assertEquals(5, profile.silentRead.size, "the $name profile keeps the 5 silent reads that stay in the home")
            for (entry in profile.silentRead) {
                assertTrue(Path.of(entry.path).startsWith(realHome), "the $name profile silences ${entry.path}, outside the home")
                assertFalse(Path.of(entry.path).startsWith(outside), "the $name profile silences ${entry.path}, a link's target")
            }
        }
    }

    @Test
    fun `gh-334 a home folder given through a link keeps every silent read under the real home`() {
        val link = root.resolve("alias")
        Files.createSymbolicLink(link, home)
        val linked = host.copy(home = link)
        val profiles =
            listOf(
                "agent" to Profiles.agent(sandbox, DenyList(), claudeNeeds, claudeAttempt, linked),
                "agent home" to Profiles.agentHome(sandbox, DenyList(), signInNeeds, loopHome, signInTemp, linked),
            )
        for ((name, built) in profiles) {
            val profile = built.getOrThrow()
            assertTrue(profile.silentRead.isNotEmpty(), "the $name profile has no silent read")
            for (entry in profile.silentRead) {
                assertTrue(entry.path.startsWith(home.toString()), "the $name profile silences ${entry.path}, outside the real home")
                assertFalse(entry.path.startsWith(link.toString()), "the $name profile silences ${entry.path} through the link")
            }
            assertTrue(
                profile.silentRead.any {
                    it.match == Match.Prefix &&
                        it.path.startsWith(home.resolve("Library/Preferences/ByHost").toString())
                },
                "the $name profile has no ByHost prefix under the real home",
            )
        }
    }

    @Test
    fun `Loop-252 a link at a config name or at the keychain folder opens nothing of its target, the rule names the link`() {
        val documents = home.resolve("Documents").createDirectories()
        val projects = home.resolve("Projects").createDirectories()
        Files.createSymbolicLink(sessionConfig.createDirectories().resolve("rules"), documents)
        val keychains = agentHome.resolve("Library").createDirectories().resolve("Keychains")
        Files.createSymbolicLink(keychains, projects)
        val needs = claudeNeeds.copy(config = claudeNeeds.config + listOf(sessionConfig.resolve("rules")))
        // The sign in profile names the linked keychain folder itself. The agent and the reviewer, built by the core's
        // builder, refuse a state folder that is a link (review round 5 of #220), so their config rule is checked with the
        // keychain folder real.
        val signIn = Profiles.agentHome(sandbox, DenyList(), signInNeeds, loopHome, signInTemp, host).getOrThrow()
        for ((name, built) in listOf(
            "agent" to Profiles.agent(sandbox, DenyList(), needs, claudeAttempt, host),
            "reviewer" to reviewer(needs),
        )) {
            val message = assertNotNull(built.exceptionOrNull(), "the $name profile is built through a linked keychain folder").message
            assertContains(assertNotNull(message), "the symbolic link $keychains", message = "the $name refusal names the link")
        }
        Files.delete(keychains)
        keychains.createDirectories()
        val profiles =
            listOf(
                "agent" to Profiles.agent(sandbox, DenyList(), needs, claudeAttempt, host).getOrThrow(),
                "reviewer" to reviewer(needs).getOrThrow(),
                "sign in" to signIn,
            )
        for ((name, profile) in profiles) {
            val rules = profile.writable + profile.readable + profile.readOnly + profile.exceptions + profile.unwritable + profile.pinned
            val opened = rules.filter { it.path.startsWith(documents.toString()) || it.path.startsWith(projects.toString()) }
            assertEquals(emptyList(), opened, "the $name profile names a link's target")
            assertContains(profile.writable, subpath(keychains), "the $name profile names the keychain folder as written")
            listOf(documents, projects).forEach {
                assertFalse(readable(profile, it.resolve("x")), "the $name profile reads $it")
                assertFalse(writable(profile, it.resolve("x")), "the $name profile writes $it")
            }
        }
        val agent = profiles.first().second
        assertContains(agent.unwritable, subpath(sessionConfig.resolve("rules")), "the config rule names the link itself")
    }

    @Test
    fun `Loop-300 a state lock is writable by its literal path alone in the agent, reviewer and sign in profiles, a link named itself`() {
        val documents = home.resolve("Documents").createDirectories()
        val claude = agentHome.resolve(".claude").createDirectories()
        val storage = claude.resolve(".storage-write.lock")
        // A lock name an agent made a link to the owner's folder before the build.
        val refresh = claude.resolve(".oauth_refresh.lock")
        Files.createSymbolicLink(refresh, documents)
        val locks = listOf(storage, refresh)
        val profiles =
            listOf(
                "agent" to Profiles.agent(sandbox, DenyList(), claudeNeeds.copy(stateLocks = locks), claudeAttempt, host).getOrThrow(),
                "reviewer" to reviewer(claudeNeeds.copy(stateLocks = locks)).getOrThrow(),
                "sign in" to
                    Profiles
                        .agentHome(sandbox, DenyList(), signInNeeds.copy(stateLocks = locks), loopHome, signInTemp, host)
                        .getOrThrow(),
            )
        for ((name, profile) in profiles) {
            locks.forEach {
                assertContains(profile.writable, literal(it), "the $name profile names the lock $it as written")
                assertContains(profile.locks, literal(it), "the $name profile leaves the lock $it its mode, flags and ACL")
                assertTrue(writable(profile, it), "the $name profile cannot make the lock $it")
                assertFalse(writable(profile, it.resolve("x")), "the $name profile writes in the lock $it")
                assertFalse(writable(profile, Path.of("$it.x")), "the $name profile writes a name beside the lock $it")
            }
            assertFalse(writable(profile, claude.resolve("x")), "the $name profile writes the agent home's .claude")
            unwritableInHome.forEach { assertFalse(writable(profile, it), "the $name profile writes $it") }
            val rules = profile.writable + profile.readable + profile.readOnly + profile.exceptions + profile.pinned + profile.locks
            assertEquals(emptyList(), rules.filter { it.path.startsWith(documents.toString()) }, "the $name profile names a link's target")
            assertEquals(locks.map(::literal), profile.locks, "the $name profile's locks")
            assertFalse(writable(profile, documents.resolve("x")), "the $name profile writes the link's target")
        }
    }

    @Test
    fun `Loop-252 a state folder's node is pinned in the agent, reviewer and sign in profiles`() {
        val keychains = agentHome.resolve("Library/Keychains")
        val profiles =
            listOf(
                "agent" to Profiles.agent(sandbox, DenyList(), claudeNeeds, claudeAttempt, host),
                "reviewer" to reviewer(claudeNeeds),
                "sign in" to signIn(),
            )
        for ((name, built) in profiles) {
            assertContains(built.getOrThrow().pinned, literal(keychains), "the $name profile")
        }
        assertContains(setup().getOrThrow().pinned, literal(agentHome), "the setup pins the agent home it writes whole")
    }

    @Test
    fun `the workspace, its scratch folder, the attempt's temporary folder, the runner's state folder and sandbox writable are writable`() {
        workspace.resolve(".scratch").createDirectories()
        val profile = profile()
        val writable = profile.writable

        listOf(workspace, attemptTemp, state, home.resolve(".gradle"), userTemp, userCache).forEach {
            assertContains(writable, subpath(it), "$it writable")
        }
        assertTrue(writable(profile, workspace.resolve(".scratch/gradle-daemon/x")), "the workspace's own scratch folder is writable")
        assertFalse(writable.any { it.path.endsWith("/.scratch") }, "the scratch folder needs no rule of its own")
        listOf("/dev/null", "/dev/zero", "/dev/dtracehelper").forEach { assertContains(writable, SandboxPath(it, Match.Literal)) }
        assertContains(writable, SandboxPath("/dev/fd", Match.Subpath))
        assertFalse(covers(writable, home.resolve("Documents")), "nothing else of the home folder is writable")
    }

    @Test
    fun `the agent reads the folders of Loop's own tools and never writes them, and no other process gets them`() {
        val install = home.resolve("tools/loop").createDirectories()
        val java = home.resolve(".gradle/jdks/21").createDirectories()
        val withTools = attempt.copy(tools = listOf(install, java))
        val needs = SandboxNeeds(stateFolders = listOf(state))

        val agent = Profiles.agent(sandbox, DenyList(), needs, withTools, host).getOrThrow()

        for (folder in listOf(install, java)) {
            assertContains(agent.readOnly, subpath(folder))
            assertContains(agent.metadata, folder.parent.toString(), "getcwd walks up to the folder")
        }
        assertFalse(covers(agent.writable + agent.readable + agent.readOnly, home.resolve("tools/other")))
        val others =
            mapOf(
                "reviewer" to Profiles.reviewer(sandbox, DenyList(), needs, withTools, host).getOrThrow(),
                "check" to Profiles.check(sandbox, DenyList(), withTools, host).getOrThrow(),
                "holdout" to Profiles.holdout(sandbox, DenyList(), withTools, host).getOrThrow(),
            )
        others.forEach { (name, profile) ->
            assertFalse(covers(profile.writable + profile.readable + profile.readOnly + profile.exceptions, install), name)
        }
    }

    @Test
    fun `a folder of Loop's own tools that became a link refuses the profile`() {
        val elsewhere = home.resolve("private").createDirectories()
        val install = home.resolve("tools").createDirectories().resolve("loop")
        Files.createSymbolicLink(install, elsewhere)

        val refused =
            Profiles.agent(sandbox, DenyList(), SandboxNeeds(), attempt.copy(tools = listOf(install)), host).exceptionOrNull()

        assertContains(refused?.message.orEmpty(), "Loop's own install or Java")
    }

    @Test
    fun `a sandbox read_only path inside a writable path stays read only`() {
        val profile = profile()

        assertContains(profile.readOnly, subpath(home.resolve(".gradle/init.d")))
        assertTrue(covers(profile.writable, home.resolve(".gradle/init.d")), "inside a writable path")
    }

    @Test
    fun `the home folder is closed but for the attempt's paths, the runner's login and sandbox read_home`() {
        val profile = profile()

        assertEquals(listOf(subpath(home)), profile.closed)
        listOf(workspace, state, home.resolve(".gradle"), home.resolve(".m2")).forEach {
            assertContains(profile.readable, subpath(it), "$it readable")
        }
        assertContains(profile.readable, literal(login))
        assertTrue(home.toString() in profile.metadata, "the ancestors of an allowed path give their metadata")
        assertTrue("/" in profile.metadata)
    }

    @Test
    fun `the secret paths and sandbox deny_read are unreadable whatever allows them`() {
        val secrets = profile().secrets

        listOf(".ssh", ".config/gh", ".aws", "secrets").forEach { assertContains(secrets, subpath(home.resolve(it)), it) }
        listOf(".git-credentials", ".config/git/credentials", ".netrc", ".docker/config.json").forEach {
            assertContains(secrets, literal(home.resolve(it)), it)
        }
        assertContains(secrets, literal(home.resolve("Library/Keychains/loop.keychain-db")))
        assertContains(secrets, subpath(loopHome.resolve("holdout")))
        assertContains(secrets, subpath(Path.of("/opt/company/keys")))
    }

    @Test
    fun `the deny list's executables, every gh and the git credential helpers are denied, added entries included, security not`() {
        bin.resolve("gh").writeText("#!/bin/sh\n")
        gitCore.resolve("git-credential-osxkeychain").writeText("#!/bin/sh\n")
        val deny = DenyList(DenyList.BUILT_IN + DenyEntry("vault", DenyClass.Violation, listOf("vault read"), listOf("/opt/tools/vault")))

        val executables = profile(deny = deny).deniedExecutables

        assertContains(executables, literal(bin.resolve("gh")))
        Profiles.GH_INSTALL_PATHS.forEach { assertContains(executables, SandboxPath(it, Match.Literal)) }
        assertContains(executables, SandboxPath("$gitCore/git-credential-", Match.Prefix))
        assertContains(executables, SandboxPath("$bin/git-credential-", Match.Prefix))
        assertContains(executables, SandboxPath("/opt/tools/vault", Match.Literal))
        assertFalse(covers(executables, Path.of("/usr/bin/security")), "Claude Code reads its own login with security")
    }

    @Test
    fun `a git credential helper that links to git itself, and a gh that links to a shim launcher, leave git and the launcher runnable`() {
        val developer = root.resolve("Xcode.app/Contents/Developer/usr").createDirectories()
        val git =
            developer
                .resolve("bin")
                .createDirectories()
                .resolve("git")
                .also { it.writeText("#!/bin/sh\n") }
        val xcodeCore = developer.resolve("libexec/git-core").createDirectories()
        listOf("git-credential-store", "git-credential-cache", "git-credential-cache--daemon").forEach {
            Files.createSymbolicLink(xcodeCore.resolve(it), Path.of("../../bin/git"))
        }
        val mise =
            root
                .resolve("mise/bin")
                .createDirectories()
                .resolve("mise")
                .also { it.writeText("#!/bin/sh\n") }
        val shims = root.resolve("shims").createDirectories()
        Files.createSymbolicLink(shims.resolve("gh"), mise)
        val brew =
            root
                .resolve("Cellar/gh/2.80/bin")
                .createDirectories()
                .resolve("gh")
                .also { it.writeText("#!/bin/sh\n") }
        val brewBin = root.resolve("brew-bin").createDirectories()
        Files.createSymbolicLink(brewBin.resolve("gh"), brew)

        val executables =
            profile(hostPaths = host.copy(agentPath = "$shims:$brewBin", gitExecPath = listOf(xcodeCore))).deniedExecutables

        assertFalse(covers(executables, git), "git status and git commit run inside")
        assertFalse(covers(executables, mise), "the shim launcher runs every tool it serves")
        assertTrue(covers(executables, xcodeCore.resolve("git-credential-store")), "the helper by its own path")
        assertTrue(covers(executables, shims.resolve("gh")), "the shim by its own path")
        assertContains(executables, literal(brew), "a link to a real gh is denied by its real path too")
    }

    @Test
    fun `the helpers of a git on the agent's PATH are denied by their real path, with no exec path given`() {
        // Homebrew's layout: a link on the PATH to the keg's git, whose exec path holds a helper that links into the
        // keg's bin folder. The exec path a caller got may be another git's, or the link's folder, which does not exist.
        val keg = root.resolve("Cellar/git/2.52.0").createDirectories()
        val git =
            keg
                .resolve("bin")
                .createDirectories()
                .resolve("git")
                .also { it.writeText("#!/bin/sh\n") }
        val helper = keg.resolve("bin/git-credential-osxkeychain").also { it.writeText("#!/bin/sh\n") }
        val kegCore = keg.resolve("libexec/git-core").createDirectories()
        Files.createSymbolicLink(kegCore.resolve("git-credential-osxkeychain"), Path.of("../../bin/git-credential-osxkeychain"))
        val brewBin = root.resolve("brew-bin").createDirectories()
        Files.createSymbolicLink(brewBin.resolve("git"), git)

        val executables =
            profile(hostPaths = host.copy(agentPath = "$brewBin", gitExecPath = listOf(root.resolve("libexec/git-core")))).deniedExecutables

        assertContains(executables, SandboxPath("$kegCore/git-credential-", Match.Prefix))
        assertContains(executables, literal(helper), "the helper git runs, by its real path")
        assertFalse(covers(executables, git), "git itself runs inside")
    }

    @Test
    fun `a gh installed later in a folder of the agent's PATH is denied by its path`() {
        val later = root.resolve("later").createDirectories()

        val executables = profile(hostPaths = host.copy(agentPath = "$later:$bin")).deniedExecutables

        assertContains(executables, literal(later.resolve("gh")))
        assertContains(executables, literal(bin.resolve("gh")))
    }

    @Test
    fun `with no network proxy running, the agent, a check, a holdout and a hook reach only loopback, never open outbound`() {
        val project = root.resolve("project").createDirectories()

        val profiles =
            mapOf(
                "agent" to Profiles.agent(sandbox, DenyList(), SandboxNeeds.NONE, attempt, host).getOrThrow(),
                "check" to Profiles.check(sandbox, DenyList(), attempt, host).getOrThrow(),
                "holdout" to Profiles.holdout(sandbox, DenyList(), attempt, host).getOrThrow(),
                "hook" to Profiles.hook(sandbox, DenyList(), attempt, host, project).getOrThrow(),
            )

        profiles.forEach { (name, profile) ->
            assertEquals(SandboxNetwork(SandboxNetwork.Outbound.Loopback, loopback = true), profile.network, name)
            assertEquals(SandboxNetwork.CLOSED, profile.network, name)
            assertTrue(profile.network.audited, name)
        }
    }

    @Test
    fun `before the proxy, outbound connections are open, loopback allowed and the network not audited`() {
        // Since review round 1 of #277, the rule before the proxy is only that of the processes outside any attempt: the
        // merge risk reviewer and the sign in of an agent home. A process of an attempt never gets it.
        val reviewer = Profiles.reviewer(sandbox, DenyList(), SandboxNeeds.NONE, attempt, host).getOrThrow()
        val signIn = signIn().getOrThrow()

        listOf(reviewer, signIn).forEach { profile ->
            assertEquals(SandboxNetwork(SandboxNetwork.Outbound.Open, loopback = true), profile.network)
            assertFalse(profile.network.audited)
        }
    }

    @Test
    fun `behind the attempt's network proxy, the agent and the checks reach only loopback, the reviewer stays open`() {
        val proxied = attempt.copy(networkProxy = true)

        val agent = Profiles.agent(sandbox, DenyList(), SandboxNeeds.NONE, proxied, host).getOrThrow()
        val check = Profiles.check(sandbox, DenyList(), proxied, host).getOrThrow()
        val holdout = Profiles.holdout(sandbox, DenyList(), proxied, host).getOrThrow()
        val reviewer = Profiles.reviewer(sandbox, DenyList(), SandboxNeeds.NONE, proxied, host).getOrThrow()

        listOf(agent, check, holdout).forEach { profile ->
            assertEquals(SandboxNetwork.PROXY, profile.network)
            assertTrue(profile.network.audited)
        }
        assertEquals(SandboxNetwork.BEFORE_PROXY, reviewer.network, "a reviewer runs after its attempt, with no proxy")
    }

    @Test
    fun `Loop's own entries in the user temporary folder are denied, entries made later included, but the attempt's own`() {
        val profile = profile()

        assertContains(profile.denied, SandboxPath("$userTemp/loop", Match.Prefix))
        listOf(
            "loop/a1b2c3d4.sock",
            "loop-push-x1",
            "loop-notice-1.json",
            "loop-replay-2",
            "loop-risk-reviewer-3",
            "loop-attempt-8",
        ).forEach {
            assertTrue(covers(profile.denied, userTemp.resolve(it)), "$it denied")
            assertFalse(covers(profile.exceptions, userTemp.resolve(it)), "$it not excepted")
        }
        assertContains(profile.exceptions, subpath(attemptTemp))
        assertContains(profile.exceptions, literal(settings))
        assertContains(profile.exceptions, subpath(workspace))
        assertTrue(covers(profile.denied, workspaceRoot.resolve("Loop-132")), "another workspace")
        assertTrue(covers(profile.denied, loopHome.resolve("runs.db")), "LOOP_HOME")
        assertEquals(listOf(socket.toString()), profile.unixSockets, "the connect to the broker's socket, by its literal path")
        assertTrue(covers(profile.writable, userTemp.resolve("other-app.tmp")), "the rest of the user temporary folder, a named cost")
    }

    @Test
    fun `m5-21 no profile renames, deletes or replaces the user temporary and cache folders themselves, what they hold keeps its rules`() {
        val agent = profile()
        val reviewer = reviewer(SandboxNeeds()).getOrThrow()
        val signIn = signIn().getOrThrow()

        // m5-23: the check and holdout profiles too, so the entry of the default workspace root's parent stays where it is.
        val profiles = listOf("agent" to agent, "reviewer" to reviewer, "sign in" to signIn, "check" to check(), "holdout" to holdout())
        for ((name, built) in profiles) {
            listOf(userTemp, userCache).forEach {
                assertContains(built.readOnly, literal(it), "$name: $it itself is never writable")
                assertFalse(writable(built, it), "$name writes the node of $it")
            }
        }
        // A literal rule on a folder leaves its entries alone: the agent still writes the rest of both folders.
        assertTrue(writable(agent, userTemp.resolve("other-app.tmp")), "the rest of the user temporary folder")
        assertTrue(writable(agent, userCache.resolve("other-app/x")), "the rest of the user cache folder")
        assertTrue(writable(agent, attemptTemp.resolve("x")), "the attempt's own temporary folder")
        assertTrue(writable(reviewer, issueFolder.resolve("x")), "the reviewer's own temporary folder")
    }

    @Test
    fun `the attempt's own settings file, which carries its deny list, is readable and never writable`() {
        val profile = profile()

        assertContains(profile.exceptions, literal(settings))
        assertContains(profile.readOnly, literal(settings))
        assertTrue(covers(profile.denied, settings.parent), "the settings folder itself stays denied")
        assertFalse(covers(profile.exceptions, settings.parent))
    }

    @Test
    fun `an attempt path that holds a denied folder is refused, so it cannot reopen Loop's entries or the other workspaces`() {
        listOf(
            attempt.copy(temp = userTemp) to "temporary folder",
            attempt.copy(workspace = workspaceRoot) to "workspace",
            attempt.copy(loopHomeNeeds = listOf(loopHome)) to "LOOP_HOME",
        ).forEach { (paths, named) ->
            val refused = Profiles.agent(sandbox, DenyList(), SandboxNeeds.NONE, paths, host).exceptionOrNull()
            assertIs<IllegalArgumentException>(refused, named)
            assertContains(refused.message.orEmpty(), named)
        }
    }

    /** The agent's, the reviewer's, the check's and the holdout check's profile of [paths], or why each was refused. */
    private fun fourProfiles(
        paths: AttemptPaths,
        config: SandboxConfig = sandbox,
    ): Map<String, Result<SandboxProfile>> =
        mapOf(
            "agent" to Profiles.agent(config, DenyList(), SandboxNeeds.NONE, paths, host),
            "reviewer" to Profiles.reviewer(config, DenyList(), SandboxNeeds.NONE, paths, host),
            "check" to Profiles.check(config, DenyList(), paths, host),
            "holdout" to Profiles.holdout(config, DenyList(), paths, host),
        )

    @Test
    fun `a scratch folder that links out of the workspace opens nothing of its target, write or read`() {
        val documents = home.resolve("Documents").createDirectories()
        Files.createSymbolicLink(workspace.resolve(".scratch"), home)

        val writers = fourProfiles(attempt).filterKeys { it != "reviewer" }
        writers.forEach { (name, built) ->
            val profile = built.getOrThrow()
            listOf(home.resolve(".zshrc"), documents.resolve("x"), home.resolve(".gradle/init.d/evil.gradle")).forEach {
                assertFalse(writable(profile, it), "the $name profile writes $it through the scratch link")
            }
            assertFalse(readable(profile, home.resolve(".zshrc")), "the $name profile reads the home folder through the scratch link")
            assertFalse(covers(profile.writable + profile.readable, home), "the $name profile names the link's target")
        }
    }

    @Test
    fun `a workspace that is a link is refused in the four profiles, to a folder outside the root or to another workspace`() {
        val documents = home.resolve("Documents").createDirectories()
        val other = workspaceRoot.resolve("Loop-132").createDirectories()
        val toDocuments = Files.createSymbolicLink(workspaceRoot.resolve("Loop-133"), documents)
        val toOther = Files.createSymbolicLink(workspaceRoot.resolve("Loop-134"), other)

        for (link in listOf(toDocuments, toOther)) {
            fourProfiles(attempt.copy(workspace = link)).forEach { (name, built) ->
                val refused = built.exceptionOrNull()
                assertIs<IllegalArgumentException>(refused, "the $name profile of the workspace $link")
                assertContains(refused.message.orEmpty(), "is a link")
            }
        }
        fourProfiles(attempt).forEach { (name, built) -> assertTrue(built.isSuccess, "the $name profile of a real workspace: $built") }
    }

    @Test
    fun `the workspace itself is pinned in the four profiles, so no process moves it away and leaves a link in its place`() {
        fourProfiles(attempt).forEach { (name, built) ->
            assertEquals(listOf(literal(workspace), literal(gradle)) + checkTempPin(name), built.getOrThrow().pinned, "the $name profile")
        }
    }

    @Test
    fun `every rule of the workspace names the one real path its link check resolved, given through a linked root`() {
        val linkedRoot = Files.createSymbolicLink(root.resolve("workspaces-link"), workspaceRoot)
        val throughLink = attempt.copy(workspace = linkedRoot.resolve(workspace.fileName), workspaceRoot = linkedRoot)

        fourProfiles(throughLink).forEach { (name, built) ->
            val profile = built.getOrThrow()
            val rules = profile.writable + profile.readable + profile.readOnly + profile.exceptions + profile.pinned
            val named = rules.filter { it.path == workspace.toString() || it.path.startsWith("$linkedRoot") }
            assertTrue(named.isNotEmpty(), "the $name profile names its workspace")
            assertTrue(named.all { it.path == workspace.toString() }, "the $name profile names the workspace by another path: $named")
            assertEquals(listOf(literal(workspace), literal(gradle)) + checkTempPin(name), profile.pinned, "the $name profile")
        }
    }

    @Test
    fun `appleevent-send, lsopen and job-creation are denied`() {
        assertEquals(listOf("appleevent-send", "lsopen", "job-creation"), profile().deniedOperations)
    }

    @Test
    fun `the login keychain is readable only for a runner that declares it, and never writable`() {
        // Since m5-19 no runner can declare it: `SandboxNeeds.loginKeychain` is gone (the spec's open question 12,
        // decided 2026-12-03), so the login keychain is readable for none. The nearest declarations a runner has left,
        // its login paths and state folders, cannot open it either.
        val keychains = home.resolve("Library/Keychains")
        val loginKeychain = keychains.resolve("login.keychain-db")

        val without = profile(needs = SandboxNeeds.NONE)
        assertContains(without.denied, subpath(keychains))
        assertFalse(covers(without.exceptions + without.readable, loginKeychain))

        val asking = SandboxNeeds(login = listOf(loginKeychain), stateFiles = listOf(loginKeychain))
        val with = Profiles.agent(sandbox, DenyList(), asking, attempt, host).getOrThrow()
        assertContains(with.denied, subpath(keychains))
        assertFalse(readable(with, loginKeychain), "a runner asking for the login keychain reads it")
        assertFalse(writable(with, loginKeychain), "a runner asking for the login keychain writes it")
        assertFalse(covers(with.exceptions, keychains.resolve("other.keychain-db")), "the rest of the folder stays denied")
    }

    @Test
    fun `no profile reads or writes anything under the owner's Library Keychains, whatever the runner needs`() {
        val keychains = home.resolve("Library/Keychains")
        val files = listOf(keychains.resolve("login.keychain-db"), keychains.resolve("metadata.keychain-db"), keychains.resolve("x/y"))
        // Every profile Profiles builds: the agent's and the reviewer's, with no need and with Claude Code's agent home.
        // The check's and the hook's are built from the agent's in m5-23 and m5-24 and join this list there.
        val profiles =
            listOf(SandboxNeeds.NONE, claudeNeeds, SandboxNeeds(login = listOf(keychains), stateFolders = listOf(keychains))).flatMap {
                listOf("agent" to Profiles.agent(sandbox, DenyList(), it, attempt, host), "reviewer" to reviewer(it))
            } +
                listOf(
                    "sign in" to signIn(),
                    "agent home setup" to setup(),
                    "agent home setup asking for the keychains" to
                        Profiles.agentHome(sandbox, DenyList(), setupNeeds.copy(login = listOf(keychains)), loopHome, null, host),
                )
        for ((name, built) in profiles) {
            val profile = built.getOrNull() ?: continue
            assertContains(profile.denied, subpath(keychains), "$name denies the folder")
            for (file in files + listOf(keychains)) {
                assertFalse(readable(profile, file), "the $name profile reads $file")
                assertFalse(writable(profile, file), "the $name profile writes $file")
            }
        }
    }

    @Test
    fun `Claude Code's agent profile reads its agent home and writes only its keychain folder, its claude json and its session state`() {
        val profile = Profiles.agent(sandbox, DenyList(), claudeNeeds, claudeAttempt, host).getOrThrow()

        assertTrue(readable(profile, agentHome.resolve(".claude/settings.json")), "the agent home is readable")
        assertTrue(readable(profile, agentHome.resolve("Library/Keychains/agent.keychain-db")), "the agent keychain is readable")
        val written =
            listOf(
                agentHome.resolve("Library/Keychains/agent.keychain-db"),
                agentHome.resolve("Library/Keychains/.fl1234"),
                issueFolder.resolve("tmp/x"),
            ) + sessionState
        written.forEach { assertTrue(writable(profile, it), "$it writable") }
        unwritableInHome.forEach { assertFalse(writable(profile, it), "$it is config, never writable") }
        listOf(
            agentHome.resolve("other"),
            agentHome.resolve(".claude/.claude.json"),
            agentHome.resolve(".claude/projects/-w/s-1.jsonl"),
            agentHome.resolve(".claude/shell-snapshots/snapshot-zsh-1.sh"),
        ).forEach { assertFalse(writable(profile, it), "$it: of the shared agent home only the keychain folder is writable") }
        listOf(otherIssue.resolve("config/shell-snapshots/snapshot-zsh-1.sh"), otherIssue.resolve("config/.claude.json")).forEach {
            assertFalse(readable(profile, it), "another issue's $it")
            assertFalse(writable(profile, it), "another issue's $it")
        }
        assertFalse(readable(profile, loopHome.resolve("attempts/x/events.jsonl")), "the rest of LOOP_HOME stays denied")
    }

    @Test
    fun `the reviewer's profile writes only its temporary folder, the keychain folder and the claude json`() {
        val profile = reviewer(claudeNeeds).getOrThrow()

        assertTrue(writable(profile, issueFolder.resolve("tmp/x")), "its temporary folder")
        assertTrue(writable(profile, agentHome.resolve("Library/Keychains/agent.keychain-db")), "the keychain folder")
        assertTrue(writable(profile, sessionConfig.resolve(".claude.json.tmp.1.2")), "its own claude json")
        assertTrue(readable(profile, workspace.resolve("src/Main.kt")), "the workspace is readable")
        assertTrue(readable(profile, agentHome.resolve(".claude/settings.json")), "the agent home is readable")
        listOf(
            workspace.resolve("src/Main.kt"),
            workspace.resolve(".scratch/x"),
            home.resolve(".gradle/x"),
            userTemp.resolve("x"),
            userCache.resolve("x"),
            agentHome.resolve(".claude/.claude.json"),
            agentHome.resolve(".claude/projects/x"),
            otherIssue.resolve("config/x"),
        ).forEach { assertFalse(writable(profile, it), "the reviewer writes $it") }
        unwritableInHome.forEach { assertFalse(writable(profile, it), "the reviewer writes $it") }
        assertTrue(profile.unixSockets.isEmpty(), "the reviewer reaches no broker")
        assertFalse(readable(profile, loopHome.resolve("attempts/x/tool-config.json")), "nothing of LOOP_HOME")
        assertTrue(readable(profile, settings), "its settings file")
        assertFalse(writable(profile, settings), "its settings file is never writable")
    }

    /**
     * m5-21: what the Codex runner declares, the owner's `~/.codex` as its home: readable, `auth.json` readable, writable
     * only at its rollouts, their locks and its installation id, its config never, and the system's DNS socket.
     */
    private val codexHome: Path = home.resolve(".codex").createDirectories()
    private val dnsSocket: Path = root.resolve("var/run/mDNSResponder")
    private val codexNeeds =
        SandboxNeeds(
            home = codexHome,
            login = listOf(codexHome.resolve("auth.json")),
            stateFolders = listOf(codexHome.resolve("sessions"), codexHome.resolve("thread-writer-locks")),
            stateFiles = listOf(codexHome.resolve("installation_id")),
            config = listOf("config.toml", "AGENTS.md", "rules", "shell_snapshots").map(codexHome::resolve),
            unixSockets = listOf(dnsSocket),
        )

    @Test
    fun `a runner's declared system socket is reachable beside the broker's, by its real path, and the reviewer's too`() {
        // The DNS resolver's socket apart: a profile that reaches only loopback leaves it out (review round 1 of #277).
        val other = root.resolve("var/run/other.socket")
        val needs = codexNeeds.copy(unixSockets = listOf(dnsSocket, other))
        val agent = profile(needs = needs)
        val review = reviewer(needs).getOrThrow()

        assertEquals(listOf(socket.toString(), other.toString()), agent.unixSockets, "the agent reaches only loopback, so no DNS")
        assertEquals(listOf(dnsSocket.toString(), other.toString()), review.unixSockets, "the reviewer reaches no broker")
    }

    @Test
    fun `behind the proxy or with none, the agent and a check never reach the DNS resolver's socket, a way out past the proxy`() {
        val proxied = attempt.copy(networkProxy = true)
        val agent = Profiles.agent(sandbox, DenyList(), codexNeeds, proxied, host).getOrThrow()
        val closed = Profiles.agent(sandbox, DenyList(), codexNeeds, attempt, host).getOrThrow()
        val check = Profiles.check(sandbox, DenyList(), proxied, host, ResourceSandboxNeeds(unixSockets = listOf(dnsSocket))).getOrThrow()

        listOf(agent, closed, check).forEach { profile ->
            assertFalse(profile.unixSockets.contains(dnsSocket.toString()), "the DNS socket in ${profile.unixSockets}")
        }
    }

    @Test
    fun `Codex's home is readable, writable only at its declared state, its config and the rest never`() {
        val agent = profile(needs = codexNeeds)

        listOf("auth.json", "config.toml", "AGENTS.md", "sessions/2026/12/04/rollout-1.jsonl").forEach {
            assertTrue(readable(agent, codexHome.resolve(it)), "$it readable")
        }
        listOf("sessions/2026/12/04/rollout-1.jsonl", "thread-writer-locks/.coordination.lock", "installation_id").forEach {
            assertTrue(writable(agent, codexHome.resolve(it)), "$it writable")
        }
        listOf("config.toml", "AGENTS.md", "rules/default.rules", "shell_snapshots/t.sh", "auth.json", "tmp/arg0/x", "plugins/x")
            .forEach { assertFalse(writable(agent, codexHome.resolve(it)), "$it unwritable") }
    }

    private val signInTemp: Path = userTemp.resolve("claude-sign-in-1").createDirectories()

    /** What the keychain setup of the agent home needs: the agent home writable whole. */
    private val setupNeeds = SandboxNeeds(home = agentHome, stateFolders = listOf(agentHome))

    private fun signIn() = Profiles.agentHome(sandbox, DenyList(), signInNeeds, loopHome, signInTemp, host)

    private fun setup() = Profiles.agentHome(sandbox, DenyList(), setupNeeds, loopHome, null, host)

    @Test
    fun `the sign in reads only its agent home of the home folder and writes no more than the agent`() {
        val profile = signIn().getOrThrow()

        assertTrue(readable(profile, agentHome.resolve(".claude/settings.json")), "the agent home is readable")
        assertTrue(readable(profile, home.resolve(".m2/settings.xml")), "sandbox read_home stays readable")
        listOf(home.resolve("Documents/x"), home.resolve(".claude/settings.json"), home.resolve(".ssh/id_ed25519"), loopHome.resolve("x"))
            .forEach { assertFalse(readable(profile, it), "the sign in reads $it") }
        listOf(agentHome.resolve("Library/Keychains/agent.keychain-db"), agentHome.resolve(".claude/.claude.json"), signInTemp.resolve("x"))
            .forEach { assertTrue(writable(profile, it), "$it writable") }
        (
            unwritableInHome +
                listOf(home.resolve("Library/Preferences/com.apple.security.plist"), workspace.resolve("x"), userTemp.resolve("x"))
        ).forEach { assertFalse(writable(profile, it), "the sign in writes $it") }
        assertEquals(Profiles.DENIED_OPERATIONS, profile.deniedOperations)
        assertTrue(profile.unixSockets.isEmpty(), "the sign in reaches no broker")
    }

    @Test
    fun `m5-21 Codex's sign in reaches its declared DNS socket and writes only its login in the agent home, its config never`() {
        val codexAgentHome = loopHome.resolve("codex-home").createDirectories()
        val needs =
            SandboxNeeds(
                home = codexAgentHome,
                stateFiles = listOf("auth.json", ".auth-", "auth.lock").map(codexAgentHome::resolve),
                config = listOf("config.toml", "AGENTS.md").map(codexAgentHome::resolve),
                unixSockets = listOf(dnsSocket),
            )

        val profile = Profiles.agentHome(sandbox, DenyList(), needs, loopHome, signInTemp, host).getOrThrow()

        assertEquals(listOf(dnsSocket.toString()), profile.unixSockets, "the sign in resolves the login's host, and reaches no broker")
        listOf("auth.json", "auth.json.lock", ".auth-Ab12Cd", "auth.lock").forEach {
            assertTrue(writable(profile, codexAgentHome.resolve(it)), "$it writable")
        }
        listOf("config.toml", "AGENTS.md", "sessions/x").forEach {
            assertFalse(writable(profile, codexAgentHome.resolve(it)), "$it unwritable")
        }
        assertFalse(readable(profile, codexHome.resolve("auth.json")), "the owner's own Codex login")
    }

    @Test
    fun `the agent home setup writes only the agent home, never the owner's preferences`() {
        val profile = setup().getOrThrow()

        listOf(agentHome.resolve("Library/Keychains/agent.keychain-db"), agentHome.resolve("Library/Preferences/com.apple.security.plist"))
            .forEach { assertTrue(writable(profile, it), "$it writable") }
        listOf(
            home.resolve("Library/Preferences/com.apple.security.plist"),
            home.resolve("x"),
            loopHome.resolve("x"),
            userTemp.resolve("x"),
        ).forEach { assertFalse(writable(profile, it), "the setup writes $it") }
        assertFalse(readable(profile, home.resolve("Library/Keychains/login.keychain-db")), "the login keychain")
    }

    /**
     * The agent's, the reviewer's, the keychain's (`security` unlocking it) and the sign in's profiles of Claude Code's
     * agent home, every one of which writes its keychain folder.
     */
    private fun keychainWriters(): Map<String, Result<SandboxProfile>> =
        mapOf(
            "agent" to Profiles.agent(sandbox, DenyList(), claudeNeeds, claudeAttempt, host),
            "reviewer" to reviewer(claudeNeeds),
            "keychain" to
                Profiles.agentHome(
                    sandbox,
                    DenyList(),
                    SandboxNeeds(home = agentHome, stateFolders = claudeNeeds.stateFolders),
                    loopHome,
                    null,
                    host,
                ),
            "sign in" to signIn(),
        )

    @Test
    fun `m5-22b the agent home's keychain folder is pinned in every profile that writes it, so no process swaps it for a link`() {
        val keychains = agentHome.resolve("Library/Keychains").createDirectories()

        keychainWriters().forEach { (name, built) ->
            val profile = built.getOrThrow()
            assertTrue(literal(keychains) in profile.pinned, "the $name profile pins ${profile.pinned}")
            assertTrue(writable(profile, keychains.resolve("agent.keychain-db")), "the $name profile writes the keychain")
        }
    }

    @Test
    fun `m5-22b a keychain folder swapped for a link before the build opens nothing of its target, named by the home's real path`() {
        val documents = home.resolve("Documents").createDirectories()
        val keychains = agentHome.resolve("Library/Keychains")
        keychains.parent.createDirectories()
        Files.createSymbolicLink(keychains, documents)

        // The agent and the reviewer, built by the core's builder, refuse a state folder that is a link and name it
        // (review round 5 of #220). The keychain and sign in profiles name the linked folder itself.
        val writers = keychainWriters()
        listOf("agent", "reviewer").forEach { name ->
            val message = assertNotNull(writers.getValue(name).exceptionOrNull(), "the $name profile is built through the link").message
            assertContains(assertNotNull(message), "the symbolic link $keychains", message = "the $name refusal names the link")
        }
        writers.filterKeys { it !in setOf("agent", "reviewer") }.forEach { (name, built) ->
            val profile = built.getOrThrow()
            assertFalse(writable(profile, documents.resolve("x")), "the $name profile writes the link's target")
            assertFalse(readable(profile, documents.resolve("x")), "the $name profile reads the link's target")
            assertTrue(subpath(keychains) in profile.writable, "the $name profile names the folder as written: ${profile.writable}")
            assertTrue(literal(keychains) in profile.pinned, "the $name profile pins ${profile.pinned}")
        }
    }

    @Test
    fun `an agent home profile without an agent home, or with one that holds a denied folder, is refused`() {
        assertTrue(Profiles.agentHome(sandbox, DenyList(), SandboxNeeds.NONE, loopHome, null, host).isFailure, "no agent home")
        listOf(loopHome, home).forEach { folder ->
            val built = Profiles.agentHome(sandbox, DenyList(), SandboxNeeds(home = folder), loopHome, null, host)
            assertTrue(built.isFailure, "$folder as the agent home")
        }
    }

    @Test
    fun `an agent home that is or holds a denied folder is refused`() {
        listOf(loopHome, home).forEach { folder ->
            val built = Profiles.agent(sandbox, DenyList(), SandboxNeeds(home = folder), attempt, host)
            assertTrue(built.isFailure, "$folder as the agent home")
        }
    }

    @Test
    fun `Loop's keychain file inside a folder the profile makes readable is refused, and its real path is denied`() {
        val inside = sandbox.copy(readHome = listOf(home.resolve("Library")))

        val refused = Profiles.agent(inside, DenyList(), SandboxNeeds.NONE, attempt, host).exceptionOrNull()

        assertIs<WorkflowError.InvalidConfig>(refused)
        assertContains(refused.message.orEmpty(), "sandbox.read_home")
        assertContains(refused.message.orEmpty(), "Loop's keychain file ${host.keychainFile}")

        val real = root.resolve("vault/loop.keychain-db").also { it.parent.createDirectories() }.also { it.writeText("") }
        val link = home.resolve("loop-link.keychain-db").also { Files.createSymbolicLink(it, real) }
        val secrets = profile(hostPaths = host.copy(keychainFile = link)).secrets
        assertContains(secrets, literal(link))
        assertContains(secrets, literal(real))
        assertNull(Profiles.keychainRefusal(host.keychainFile, sandbox))
    }

    @Test
    fun `every Gradle daemon folder is denied, the mach lookups are the runner's, and a pseudo terminal only when declared`() {
        val plain = profile()
        assertContains(plain.denied, subpath(home.resolve(".gradle/daemon")))
        assertEquals(emptyList(), plain.machServices)
        assertFalse(plain.pseudoTerminal)

        val declared = profile(needs = SandboxNeeds(machServices = listOf("com.apple.trustd"), pseudoTerminal = true))
        assertEquals(listOf("com.apple.trustd"), declared.machServices)
        assertTrue(declared.pseudoTerminal)
    }

    @Test
    fun `the objects a shared clone borrows stay readable`() {
        val objects = home.resolve("PROJECTS/app/.git/objects").createDirectories()

        val profile =
            Profiles
                .agent(
                    sandbox,
                    DenyList(),
                    SandboxNeeds.NONE,
                    attempt.copy(sharedObjects = listOf(objects)),
                    host,
                ).getOrThrow()

        assertContains(profile.readable, subpath(objects))
        assertFalse(covers(profile.writable, objects))
    }

    @Test
    fun `a workspace path with a space stays one Gradle option, as gradlew splits GRADLE_OPTS with xargs`() {
        val spaced = root.resolve("my projects/it's/Loop-131")

        val opts =
            Profiles
                .environment(
                    sandbox,
                    mapOf("GRADLE_OPTS" to "-Xmx2g \"-Dname=a b\""),
                    spaced,
                    attemptTemp,
                ).getValue("GRADLE_OPTS")

        // gradlew and the gradle launcher both split DEFAULT_JVM_OPTS, JAVA_OPTS and GRADLE_OPTS with xargs -n1.
        val split = ProcessBuilder("sh", "-c", "printf '%s\\n' \"\$GRADLE_OPTS\" | xargs -n1").redirectErrorStream(true)
        split.environment()["GRADLE_OPTS"] = opts
        val process = split.start()
        val lines = process.inputStream.bufferedReader().readLines()
        assertEquals(0, process.waitFor(), lines.joinToString("\n"))
        assertEquals(listOf("-Xmx2g", "-Dname=a b", "-Dorg.gradle.daemon.registry.base=$spaced/.scratch/gradle-daemon"), lines)
    }

    @Test
    fun `Loop's daemon registry under the workspace's scratch folder is merged into a GRADLE_OPTS the workflow sets`() {
        val registry = "-Dorg.gradle.daemon.registry.base=$workspace/.scratch/gradle-daemon"

        val merged = Profiles.environment(sandbox, mapOf("GRADLE_OPTS" to "-Xmx2g", "PATH" to "/usr/bin"), workspace, attemptTemp)
        assertEquals("-Xmx2g $registry", merged["GRADLE_OPTS"])
        assertEquals(attemptTemp.toString(), merged["TMPDIR"])
        assertEquals("$workspace/.scratch/clang-module-cache", merged["CLANG_MODULE_CACHE_PATH"])
        assertEquals("/usr/bin", merged["PATH"])

        assertEquals(registry, Profiles.environment(sandbox, emptyMap(), workspace, attemptTemp)["GRADLE_OPTS"])
        val none = mapOf("GRADLE_OPTS" to "-Xmx2g")
        assertEquals(none, Profiles.environment(SandboxConfig(SandboxConfig.NONE), none, workspace, attemptTemp))
        assertEquals(none, Profiles.environment(null, none, workspace, attemptTemp))
    }

    @Test
    fun `Gradle's daemon, client and workers talk over the IPv6 loopback address, unless the workflow names another`() {
        val merged = Profiles.environment(sandbox, mapOf("PATH" to "/usr/bin"), workspace, attemptTemp)
        assertEquals("::1", merged["GRADLE_DAEMON_BIND_ADDRESS"])

        val named = Profiles.environment(sandbox, mapOf("GRADLE_DAEMON_BIND_ADDRESS" to "127.0.0.1"), workspace, attemptTemp)
        assertEquals("127.0.0.1", named["GRADLE_DAEMON_BIND_ADDRESS"])
        assertFalse(
            "GRADLE_DAEMON_BIND_ADDRESS" in Profiles.environment(SandboxConfig(SandboxConfig.NONE), emptyMap(), workspace, attemptTemp),
        )
    }

    @Test
    fun `SwiftPM compiles a package manifest with the module cache of clang, unless sandbox env names another`() {
        val merged = Profiles.environment(sandbox, mapOf("PATH" to "/usr/bin"), workspace, attemptTemp)
        assertEquals("$workspace/.scratch/clang-module-cache", merged["SWIFTPM_MODULECACHE_OVERRIDE"])
        assertEquals(merged["CLANG_MODULE_CACHE_PATH"], merged["SWIFTPM_MODULECACHE_OVERRIDE"])

        val inherited = mapOf("SWIFTPM_MODULECACHE_OVERRIDE" to "/opt/inherited/modules")
        assertEquals(
            "$workspace/.scratch/clang-module-cache",
            Profiles.environment(sandbox, inherited, workspace, attemptTemp)["SWIFTPM_MODULECACHE_OVERRIDE"],
            "one that Loop's own process inherits is replaced",
        )
        val named = sandbox.copy(env = mapOf("SWIFTPM_MODULECACHE_OVERRIDE" to "/opt/swiftpm/modules"))
        assertEquals(
            "/opt/swiftpm/modules",
            Profiles.environment(named, inherited, workspace, attemptTemp)["SWIFTPM_MODULECACHE_OVERRIDE"],
        )
        assertEquals(inherited, Profiles.environment(SandboxConfig(SandboxConfig.NONE), inherited, workspace, attemptTemp))
        assertEquals(inherited, Profiles.environment(null, inherited, workspace, attemptTemp))
    }

    @Test
    fun `the tool lookup cache of a sandboxed process is a file in its temporary folder, unless sandbox env names another`() {
        val merged = Profiles.environment(sandbox, mapOf("PATH" to "/usr/bin"), workspace, attemptTemp)
        assertEquals("$attemptTemp/xcrun_db", merged["xcrun_db"])

        val inherited = mapOf("xcrun_db" to "/opt/inherited/lookup")
        assertEquals(
            "$attemptTemp/xcrun_db",
            Profiles.environment(sandbox, inherited, workspace, attemptTemp)["xcrun_db"],
            "one that Loop's own process inherits is replaced",
        )
        val named = sandbox.copy(env = mapOf("xcrun_db" to "/opt/xcrun/lookup"))
        assertEquals("/opt/xcrun/lookup", Profiles.environment(named, inherited, workspace, attemptTemp)["xcrun_db"])
        assertEquals(inherited, Profiles.environment(SandboxConfig(SandboxConfig.NONE), inherited, workspace, attemptTemp))
        assertEquals(inherited, Profiles.environment(null, inherited, workspace, attemptTemp))
    }

    @Test
    fun `zsh writes its heredocs in the attempt's temporary folder, unless sandbox env names another place`() {
        val inherited = mapOf("TMPPREFIX" to "/tmp/zsh-of-the-operator")

        assertEquals("$attemptTemp/zsh", Profiles.environment(sandbox, emptyMap(), workspace, attemptTemp)["TMPPREFIX"])
        assertEquals(
            "$attemptTemp/zsh",
            Profiles.environment(sandbox, inherited, workspace, attemptTemp)["TMPPREFIX"],
            "an inherited one names a folder the profiles close",
        )
        val named = sandbox.copy(env = mapOf("TMPPREFIX" to "/opt/zsh/tmp"))
        assertEquals("/opt/zsh/tmp", Profiles.environment(named, inherited, workspace, attemptTemp)["TMPPREFIX"])
        assertEquals(inherited, Profiles.environment(SandboxConfig(SandboxConfig.NONE), inherited, workspace, attemptTemp))
        assertEquals(inherited, Profiles.environment(null, inherited, workspace, attemptTemp))
    }

    @Test
    fun `sandbox env reaches a sandboxed process over the env it would get, and never under kind none or without a block`() {
        val gradleHome = home.resolve(".gradle-loop").toString()
        val config = sandbox.copy(env = mapOf("GRADLE_USER_HOME" to gradleHome, "npm_config_cache" to "/opt/npm"))
        val inherited = mapOf("PATH" to "/usr/bin", "GRADLE_USER_HOME" to home.resolve(".gradle").toString())

        val merged = Profiles.environment(config, inherited, workspace, attemptTemp)

        assertEquals(gradleHome, merged["GRADLE_USER_HOME"], "the workflow's copy wins over an inherited one")
        assertEquals("/opt/npm", merged["npm_config_cache"])
        assertEquals("/usr/bin", merged["PATH"])
        assertEquals(attemptTemp.toString(), merged["TMPDIR"], "Loop's own variables still apply")
        val none = config.copy(kind = SandboxConfig.NONE)
        assertEquals(inherited, Profiles.environment(none, inherited, workspace, attemptTemp), "kind none changes nothing")
        assertEquals(inherited, Profiles.environment(null, inherited, workspace, attemptTemp), "no block changes nothing")
    }

    @Test
    fun `Loop's GRADLE_OPTS options are appended to a GRADLE_OPTS of sandbox env, whose bind address wins over Loop's`() {
        val registry = "-Dorg.gradle.daemon.registry.base=$workspace/.scratch/gradle-daemon"
        val proxy = NetworkProxyEnv.of("127.0.0.1:41234", "s3cr3t")
        val config = sandbox.copy(env = mapOf("GRADLE_OPTS" to "-Xmx2g", "GRADLE_DAEMON_BIND_ADDRESS" to "127.0.0.1"))

        val plain = Profiles.environment(config, mapOf("PATH" to "/usr/bin"), workspace, attemptTemp)
        val proxied = Profiles.environment(config, proxy, workspace, attemptTemp)

        assertEquals("-Xmx2g $registry", plain["GRADLE_OPTS"])
        assertEquals("127.0.0.1", plain["GRADLE_DAEMON_BIND_ADDRESS"])
        val options = proxied.getValue("GRADLE_OPTS").split(' ')
        assertEquals("-Xmx2g", options.first())
        assertEquals(registry, options.last())
        assertTrue("-Dhttps.proxyHost=::1" in options && "-Dhttps.proxyPort=41234" in options, "$options")
    }

    @Test
    fun `a GRADLE_USER_HOME of sandbox env joins the Gradle user homes, its daemon folder denied in the agent's and the check's profile`() {
        val copy = home.resolve(".gradle-loop")
        val config = sandbox.copy(env = mapOf("GRADLE_USER_HOME" to copy.toString()), writable = listOf(copy))

        val paths = host.withSandbox(config)

        assertEquals(listOf(home.resolve(".gradle"), copy), paths.gradleUserHomes)
        assertEquals(paths, paths.withSandbox(config), "added once")
        assertEquals(host, host.withSandbox(config.copy(kind = SandboxConfig.NONE)), "kind none adds nothing")
        assertEquals(host, host.withSandbox(null), "no block adds nothing")
        assertEquals(host, host.withSandbox(sandbox), "no GRADLE_USER_HOME adds nothing")
        val agent = Profiles.agent(config, DenyList(), SandboxNeeds.NONE, attempt, paths).getOrThrow()
        val check = Profiles.check(config, DenyList(), attempt, paths).getOrThrow()
        listOf("agent" to agent, "check" to check).forEach { (name, profile) ->
            assertContains(profile.denied, subpath(copy.resolve("daemon")), name)
            assertContains(profile.denied, subpath(home.resolve(".gradle/daemon")), name)
            assertTrue(covers(profile.writable, copy.resolve("caches")), "$name: the writable copy stays writable")
        }
    }

    @Test
    fun `with the attempt's network proxy in the env, Gradle gets its address and secret as system properties in GRADLE_OPTS`() {
        val proxy = NetworkProxyEnv.of("127.0.0.1:41234", "s3cr3t")
        val registry = "-Dorg.gradle.daemon.registry.base=$workspace/.scratch/gradle-daemon"
        val options =
            "-Dhttps.proxyHost=::1 -Dhttps.proxyPort=41234 -Dhttps.proxyUser=loop -Dhttps.proxyPassword=s3cr3t " +
                "-Dhttp.proxyHost=::1 -Dhttp.proxyPort=41234 -Dhttp.proxyUser=loop -Dhttp.proxyPassword=s3cr3t " +
                "-Djdk.http.auth.tunneling.disabledSchemes="

        val merged = Profiles.environment(sandbox, proxy + ("GRADLE_OPTS" to "-Xmx2g"), workspace, attemptTemp)

        assertEquals("-Xmx2g $options $registry", merged["GRADLE_OPTS"])
        assertEquals("http://loop:s3cr3t@127.0.0.1:41234", merged["HTTPS_PROXY"])
        assertFalse("JAVA_TOOL_OPTIONS" in merged)
        assertEquals(registry, Profiles.environment(sandbox, emptyMap(), workspace, attemptTemp)["GRADLE_OPTS"], "no proxy, no option")
    }

    /** m5-24: a project under the home folder, its workspaces inside it as in Loop's own workflow, and a hook's paths. */
    private val project: Path = home.resolve("PROJECTS/app").createDirectories()
    private val projectGit: Path = project.resolve(".git").createDirectories()
    private val hookRoot: Path = project.resolve("workspaces").createDirectories()
    private val hookWorkspace: Path = hookRoot.resolve("Loop-137").createDirectories()
    private val hookTemp: Path = userTemp.resolve("loop-hook-1").createDirectories()
    private val hookAttempt = AttemptPaths(workspace = hookWorkspace, workspaceRoot = hookRoot, temp = hookTemp, loopHome = loopHome)

    private fun hookProfile(
        config: SandboxConfig = sandbox,
        paths: AttemptPaths = hookAttempt,
        folder: Path = project,
    ): SandboxProfile = Profiles.hook(config, DenyList(), paths, host, folder).getOrThrow()

    /** Whether a process under [profile] may write [path]: a writable rule covers it and no read only rule does. */
    private fun writes(
        profile: SandboxProfile,
        path: Path,
    ): Boolean = covers(profile.writable, path) && !covers(profile.readOnly, path) && !covers(profile.secrets, path)

    @Test
    fun `m5-24 the hook profile pins its workspace and refuses a workspace that is a link, as m5-23 does for every profile`() {
        assertEquals(listOf(literal(hookWorkspace), literal(gradle)), hookProfile().pinned)

        val elsewhere = home.resolve("Documents").createDirectories()
        val link = Files.createSymbolicLink(hookRoot.resolve("Loop-138"), elsewhere)
        val refused = Profiles.hook(sandbox, DenyList(), hookAttempt.copy(workspace = link), host, project).exceptionOrNull()

        assertIs<IllegalArgumentException>(refused)
        assertContains(refused.message.orEmpty(), "is a link")
    }

    @Test
    fun `m5-24 the hook profile holds the workspace and the project's git folder as writable and no other path of the project`() {
        val profile = hookProfile()
        val writable = profile.writable

        assertContains(writable, subpath(hookWorkspace))
        assertContains(writable, SandboxPath(projectGit.resolve("loop-worktree-hooks.lock").toString(), Match.Prefix))
        listOf("loop-worktree-hooks.lock/pid", "loop-worktree-hooks.lock.takeover/pid", "loop-worktree-hooks.lock.stale.42").forEach {
            assertTrue(writes(profile, projectGit.resolve(it)), "$it, the lock of Loop's hook scripts")
        }
        // Review round 4 of #220: no ref, since Loop's own git writes there between hooks, outside any sandbox.
        listOf(
            "refs/heads/loop/Loop-137",
            "refs/heads/loop/Loop-137.lock",
            "logs/refs/heads/loop/Loop-137",
            "refs/heads/loop",
            "logs/refs/heads/loop",
            "refs/heads/main",
            "refs/heads/feature/x",
            "refs/loop/base/main",
            "refs/tags/v1",
            "refs/remotes/origin/main",
            "logs/HEAD",
            "logs/refs/heads/main",
            "objects/ab/cdef",
            "objects/info/alternates",
            "packed-refs",
            "packed-refs.lock",
        ).forEach { assertFalse(writes(profile, projectGit.resolve(it)), "$it, which no hook script needs, is not writable") }
        val inProject = writable.filter { Path.of(it.path).startsWith(project) }.map { Path.of(it.path) }
        assertEquals(
            setOf(hookWorkspace, projectGit.resolve("loop-worktree-hooks.lock")),
            inProject.toSet(),
            "no other path of the project",
        )
        listOf("README.md", "WORKFLOW.md", "src/Main.kt", "workspaces/Loop-138/file", "scripts/hooks/after.sh").forEach {
            assertFalse(writes(profile, project.resolve(it)), "$it is not writable")
        }
        assertFalse(writes(profile, home.resolve("Documents")), "nothing else of the home folder is writable")
    }

    @Test
    fun `m5-24 the hook profile never writes what git runs or reads its orders from in the project's git folder`() {
        val profile = hookProfile()

        listOf("hooks/pre-commit", "hooks", "config", "config.lock", "config.worktree", "info/exclude", "info", "modules/sub/config")
            .forEach { assertFalse(writes(profile, projectGit.resolve(it)), "$it is not writable") }
        listOf("HEAD", "index", "description", "FETCH_HEAD").forEach {
            assertFalse(writes(profile, projectGit.resolve(it)), "$it, which no hook script writes, is not writable")
        }
        listOf("hooks", "info", "modules", "worktrees").forEach { assertContains(profile.readOnly, subpath(projectGit.resolve(it)), it) }
        listOf("config", "config.worktree").forEach { assertContains(profile.readOnly, literal(projectGit.resolve(it)), it) }
    }

    @Test
    fun `m5-24 no path under the git folder's worktrees is writable to a hook, whatever allows the git folder`() {
        val worktrees = projectGit.resolve("worktrees")
        val operator = home.resolve("PROJECTS/app-feature").createDirectories()
        operator.resolve(".git").writeText("gitdir: ${worktrees.resolve("app-feature")}\n")
        record(worktrees.resolve("app-feature"), operator)
        record(worktrees.resolve("gone"), home.resolve("PROJECTS/removed"))
        hookWorkspace.resolve(".git").writeText("gitdir: ${worktrees.resolve("Loop-137")}\n")
        record(worktrees.resolve("Loop-137"), hookWorkspace)
        val paths =
            listOf("", "evil", "evil/gitdir", "evil/config.worktree", "evil/locked", "gone/gitdir", "gone/config.worktree") +
                listOf("Loop-137/config.worktree", "Loop-137/gitdir", "app-feature/config.worktree", "app-feature/HEAD")

        listOf(hookProfile(), hookProfile(config = sandbox.copy(writable = listOf(projectGit)))).forEach { profile ->
            paths.forEach { assertFalse(writes(profile, worktrees.resolve(it)), "worktrees/$it is not writable") }
            assertContains(profile.readOnly, subpath(worktrees))
        }
    }

    /** A worktree record [entry] of git, whose `gitdir` names the `.git` of the work tree [tree]. */
    private fun record(
        entry: Path,
        tree: Path,
    ) {
        entry.createDirectories().resolve("gitdir").writeText("${tree.resolve(".git")}\n")
        entry.resolve("commondir").writeText("../..\n")
    }

    @Test
    fun `m5-24 the hook profile reads git's global config files, never its stored credentials, nor does any profile`() {
        val profile = hookProfile()

        listOf(".gitconfig", ".config/git/config", ".config/git/ignore", ".config/git/attributes").forEach {
            assertTrue(covers(profile.readable, home.resolve(it)), "$it, which git reads")
        }
        val credentials = home.resolve(".config/git/credentials")
        assertFalse(covers(profile.readable, credentials), "git-credential-store's file is not readable")
        assertContains(profile.secrets, literal(credentials))
        val readsConfig = profile(config = sandbox.copy(readHome = listOf(home.resolve(".config"))))
        assertContains(readsConfig.secrets, literal(credentials), "unreadable to the agent too, whatever read_home allows")
    }

    @Test
    fun `m5-24 the hook profile reads the project and git's own config, never the other workspaces, the secrets or the login profile`() {
        val profile = hookProfile()

        assertContains(profile.readable, subpath(project), "the hook scripts Loop's workflow runs from the project")
        assertContains(profile.readable, literal(home.resolve(".gitconfig")), "git dies on a global config it cannot read")
        assertContains(profile.readable, literal(home.resolve(".config/git/config")))
        assertFalse(covers(profile.readable, home.resolve(".profile")), "it may export what the hook environment strips")
        assertTrue(covers(profile.denied, hookRoot.resolve("Loop-138")), "another workspace inside the project stays denied")
        assertContains(profile.exceptions, subpath(hookWorkspace))
        listOf(".ssh", ".config/gh", ".aws").forEach { assertContains(profile.secrets, subpath(home.resolve(it)), it) }
        assertContains(profile.secrets, literal(home.resolve("Library/Keychains/loop.keychain-db")))
        assertContains(profile.secrets, subpath(loopHome.resolve("holdout")))
        assertTrue(project.toString() in profile.metadata && home.toString() in profile.metadata, "the ancestors give their metadata")
    }

    @Test
    fun `m5-24 the hook profile denies what every profile built from the agent's denies`() {
        val profile = hookProfile()

        assertEquals(listOf("appleevent-send", "lsopen", "job-creation"), profile.deniedOperations)
        assertContains(profile.denied, subpath(home.resolve("Library/Keychains")))
        assertFalse(covers(profile.exceptions + profile.readable, home.resolve("Library/Keychains/login.keychain-db")))
        assertContains(profile.denied, SandboxPath("$userTemp/loop", Match.Prefix))
        assertTrue(covers(profile.denied, userTemp.resolve("loop/a1b2c3d4.sock")), "the broker's folder")
        assertContains(profile.exceptions, subpath(hookTemp), "the hook's own temporary folder")
        assertFalse(covers(profile.exceptions, userTemp.resolve("loop-hook-2")), "another hook's temporary folder")
        assertEquals(profile().deniedExecutables, profile.deniedExecutables)
        assertEquals(emptyList(), profile.machServices)
    }

    @Test
    fun `m5-24 the git folder of a project that is a linked worktree is its common folder, and none without git`() {
        val main = root.resolve("main").createDirectories()
        val common = main.resolve(".git").createDirectories()
        val own = common.resolve("worktrees/linked").createDirectories()
        own.resolve("commondir").writeText("../..\n")
        val linked = home.resolve("PROJECTS/linked").createDirectories()
        linked.resolve(".git").writeText("gitdir: $own\n")

        assertEquals(projectGit, Profiles.gitFolder(project))
        assertEquals(common, Profiles.gitFolder(linked))
        assertEquals(common, Profiles.gitFolder(main))
        val plain = home.resolve("PROJECTS/plain").createDirectories()
        assertNull(Profiles.gitFolder(plain))

        val workspace = plain.resolve("w").createDirectories()
        val writable = hookProfile(paths = hookAttempt.copy(workspace = workspace, workspaceRoot = plain), folder = plain).writable
        assertEquals(
            setOf(workspace),
            writable.map { Path.of(it.path) }.filter { it.startsWith(plain) }.toSet(),
        )
        assertContains(
            hookProfile(folder = linked).writable,
            SandboxPath(common.resolve("loop-worktree-hooks.lock").toString(), Match.Prefix),
        )
        assertFalse(writes(hookProfile(folder = linked), common.resolve("config")))
        assertFalse(writes(hookProfile(folder = linked), own.resolve("config.worktree")), "the project's own worktree record")
        assertFalse(writes(hookProfile(folder = linked), own.resolve("HEAD")))
    }

    @Test
    fun `m5-24 a host command that hangs is given up after its bound, even with a child holding its output open`() {
        val env = mapOf("PATH" to "/usr/bin:/bin")
        val started = System.nanoTime()

        // The trailing true keeps sh from running sleep in its own place, so a child of sh holds the pipe.
        assertNull(HostPaths.output(listOf("sh", "-c", "echo partial; sleep 30; true"), env, seconds = 1))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(tookMs < 5_000, "took $tookMs ms")
        assertEquals("answer", HostPaths.output(listOf("sh", "-c", "echo answer"), env, seconds = 5))
        assertNull(HostPaths.output(listOf("sh", "-c", "echo failed; exit 3"), env, seconds = 5))
    }

    @Test
    fun `m5-24 a link a hook planted at or inside the hook lock refuses the next hook's profile, naming it`() {
        // Review rounds 3 and 4 of #220: a profile built through the link would make its target writable to the next hook,
        // and a link inside the lock folder sends the next writer of the lock's pid file to its target.
        val agents = home.resolve("Library/LaunchAgents").createDirectories()
        val zshrc = home.resolve(".zshrc").also { it.writeText("# the owner's\n") }
        val lock = projectGit.resolve("loop-worktree-hooks.lock")
        listOf(
            lock to zshrc,
            projectGit.resolve("loop-worktree-hooks.lock.takeover") to agents,
            lock.resolve("pid") to zshrc,
            lock.resolve("deeper/pid") to zshrc,
        ).forEach { (entry, target) ->
            entry.parent.createDirectories()
            val link = Files.createSymbolicLink(entry, target)
            try {
                val error = Profiles.hook(sandbox, DenyList(), hookAttempt, host, project).exceptionOrNull()
                assertIs<IllegalArgumentException>(error, "$entry")
                assertContains(error.message.orEmpty(), link.toString(), message = "$entry")
                assertContains(error.message.orEmpty(), "link", message = "$entry")
            } finally {
                Files.delete(link)
            }
        }
        lock.resolve("deeper").toFile().deleteRecursively()
        lock.createDirectories().resolve("pid").writeText("42\n")
        assertTrue(Profiles.hook(sandbox, DenyList(), hookAttempt, host, project).isSuccess, "once the links are gone")
    }

    @Test
    fun `m5-24 a git folder whose hook lock entries cannot be listed refuses the hook's profile`() {
        // Review round 4 of #220: an unlisted folder could hide a planted link, so it is no reason to go on.
        val lock = projectGit.resolve("loop-worktree-hooks.lock").createDirectories()
        val locked = PosixFilePermissions.fromString("-wx------")
        listOf(projectGit, lock).forEach { folder ->
            Files.setPosixFilePermissions(folder, locked)
            try {
                val error = Profiles.hook(sandbox, DenyList(), hookAttempt, host, project).exceptionOrNull()
                assertIs<IllegalArgumentException>(error, "$folder")
                assertContains(error.message.orEmpty(), "cannot list", message = "$folder")
            } finally {
                Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    @Test
    fun `m5-24 the git folder's writable rule is its real path and the lock's fixed name, never a link's target`() {
        // A link the hook cannot plant, the git folder's own refs: the rule still names the git folder, not a target.
        val outside = home.resolve("outside").createDirectories()
        outside.resolve("loop").createDirectories()
        Files.createSymbolicLink(projectGit.resolve("refs").createDirectories().resolve("heads"), outside)
        Files.createSymbolicLink(projectGit.resolve("logs").createDirectories().resolve("refs"), outside)

        val profile = hookProfile()

        assertEquals(
            listOf(SandboxPath(projectGit.resolve("loop-worktree-hooks.lock").toString(), Match.Prefix)),
            profile.writable.filter { Path.of(it.path).startsWith(projectGit) },
        )
        assertFalse(writes(profile, outside.resolve("loop/Loop-137")), "the target of a link is never a rule")
        assertFalse(writes(profile, outside.resolve("heads/loop/Loop-137")))
    }

    @Test
    fun `m5-24 a folder of sandbox writable, a granted folder or a runner's state folder that is a link refuses every profile`() {
        // Review round 5 of #220: a hook moved the folder away and left a link to the owner's LaunchAgents folder. A
        // profile built through it would make the link's target writable to the next process.
        val agents = home.resolve("Library/LaunchAgents").createDirectories()
        val link = Files.createSymbolicLink(home.resolve("extra"), agents)
        val linked = sandbox.copy(writable = listOf(link))
        val built =
            mapOf(
                "agent" to Profiles.agent(linked, DenyList(), SandboxNeeds.NONE, attempt, host),
                "reviewer" to Profiles.reviewer(linked, DenyList(), SandboxNeeds.NONE, attempt, host),
                "check" to Profiles.check(linked, DenyList(), attempt, host),
                "holdout" to Profiles.holdout(linked, DenyList(), attempt, host),
                "hook" to Profiles.hook(linked, DenyList(), hookAttempt, host, project),
                "agent of a linked state folder" to
                    Profiles.agent(sandbox, DenyList(), SandboxNeeds(stateFolders = listOf(link)), attempt, host),
                "check of a linked granted folder" to
                    Profiles.check(sandbox, DenyList(), attempt, host, ResourceSandboxNeeds(writable = listOf(link))),
            )

        built.forEach { (name, profile) ->
            val refused = profile.exceptionOrNull()
            assertIs<IllegalArgumentException>(refused, "the $name profile: $profile")
            assertContains(refused.message.orEmpty(), "the symbolic link $link", message = "the $name profile")
        }
    }

    /** Every profile built from [config], the check's with [granted] as a resource's folders, or why each was refused. */
    private fun fiveProfiles(
        config: SandboxConfig,
        granted: List<Path> = emptyList(),
    ): Map<String, Result<SandboxProfile>> =
        mapOf(
            "agent" to Profiles.agent(config, DenyList(), SandboxNeeds.NONE, attempt, host),
            "reviewer" to Profiles.reviewer(config, DenyList(), SandboxNeeds.NONE, attempt, host),
            "check" to Profiles.check(config, DenyList(), attempt, host, ResourceSandboxNeeds(writable = granted)),
            "holdout" to Profiles.holdout(config, DenyList(), attempt, host),
            "hook" to Profiles.hook(config, DenyList(), hookAttempt, host, project),
        )

    private fun assertRefused(
        built: Map<String, Result<SandboxProfile>>,
        link: Path,
    ) = built.forEach { (name, profile) ->
        val refused = profile.exceptionOrNull()
        assertIs<IllegalArgumentException>(refused, "the $name profile: $profile")
        assertContains(refused.message.orEmpty(), "the symbolic link $link", message = "the $name profile")
    }

    @Test
    fun `m5-24 a folder of sandbox writable reached through a link that leads into a folder some process writes refuses every profile`() {
        // Review round 6 of #220: writable [<R>/oplink/LaunchAgents], <R>/oplink a link to a folder inside one a process
        // writes. That process moves the folder away and leaves a link to the owner's Library, and a profile built
        // through both links makes the owner's LaunchAgents writable. Refused, naming the link, before any process runs.
        val opdir = gradle.resolve("opdir/LaunchAgents").createDirectories().parent
        val link = Files.createSymbolicLink(root.resolve("oplink"), opdir)
        val config = sandbox.copy(writable = listOf(gradle, link.resolve("LaunchAgents")))

        assertRefused(fiveProfiles(config), link)

        // Into the workspace, a folder the reviewer does not write but the agent does.
        val inWorkspace = Files.createSymbolicLink(root.resolve("wslink"), workspace.resolve("dir").createDirectories())
        assertRefused(fiveProfiles(sandbox.copy(writable = listOf(inWorkspace.resolve("x")))), inWorkspace)
    }

    @Test
    fun `m5-24 a folder of sandbox writable under a link that sits in a folder some process writes refuses every profile`() {
        // Review round 6 of #220: the shape after the swap, a link a process left inside a folder it writes. The reviewer
        // writes neither, and still refuses: it would read the owner's folder through the link.
        val library = home.resolve("Library/LaunchAgents").createDirectories().parent
        gradle.createDirectories()
        val inGradle = Files.createSymbolicLink(gradle.resolve("opdir"), library)
        assertRefused(fiveProfiles(sandbox.copy(writable = listOf(gradle, inGradle.resolve("LaunchAgents")))), inGradle)
        // A granted folder by a path inside a written folder gets no rule (m5-26); by a link outside, it is refused, naming
        // the first link on the way, which root does not own either (review round 7 of #220).
        val outside = Files.createSymbolicLink(root.resolve("oplink"), inGradle)
        assertRefused(
            mapOf("check" to fiveProfiles(sandbox, granted = listOf(outside.resolve("LaunchAgents"))).getValue("check")),
            outside,
        )

        val inTemp = Files.createSymbolicLink(userTemp.resolve("cache"), library)
        assertRefused(fiveProfiles(sandbox.copy(writable = listOf(inTemp.resolve("LaunchAgents")))), inTemp)

        val inWorkspace = Files.createSymbolicLink(workspace.resolve("lib"), library)
        assertRefused(fiveProfiles(sandbox.copy(writable = listOf(inWorkspace.resolve("LaunchAgents")))), inWorkspace)
    }

    @Test
    fun `m5-24 on a case blind volume a folder written in another case is the same folder, and a link under it refuses every profile`() {
        // Review round 6 of #220: writable [<R>/Outer2, <R>/outer2/mid/LaunchAgents], mid swapped for a link.
        val outer = root.resolve("outer2/mid").createDirectories().parent
        if (!Files.exists(root.resolve("OUTER2"))) return
        val library = home.resolve("Library/LaunchAgents").createDirectories().parent
        Files.delete(outer.resolve("mid"))
        val mid = Files.createSymbolicLink(outer.resolve("mid"), library)
        val config = sandbox.copy(writable = listOf(root.resolve("Outer2"), mid.resolve("LaunchAgents")))

        assertRefused(fiveProfiles(config), mid)
    }

    /** [path] through a link root owns when the system has one, `/var` for `/private/var` on macOS, else null. */
    private fun throughSystemLink(path: Path): Path? {
        val system = Path.of("/var")
        val private = Path.of("/private/var")
        return if (Files.isSymbolicLink(system) && path.startsWith(private)) system.resolve(private.relativize(path)) else null
    }

    @Test
    fun `m5-24 a folder of sandbox writable reached through a link root owns keeps its rule, by its real path`() {
        // The system's links, /tmp and /var, are of this kind: no process of the run can change them.
        val real = root.resolve("plain/extra").createDirectories()
        val through = throughSystemLink(real) ?: return
        val config = sandbox.copy(writable = listOf(through))

        fiveProfiles(config).filterKeys { it != "reviewer" }.forEach { (name, built) ->
            val profile = built.getOrThrow()
            assertContains(profile.writable, subpath(real), "the $name profile")
            assertContains(profile.pinned, literal(real), "the $name profile")
        }
    }

    @Test
    fun `m5-24 a folder a profile writes reached through a link a user owns refuses every profile, wherever the link leads`() {
        // Review round 7 of #220: the link test knew only the folders of the profile being built, so a link through a folder
        // another process of the run writes was followed: another issue's workspace, a folder a resource grants to checks,
        // a runner's state folder. A link root does not own is refused, whatever folder it leads to.
        val otherWorkspace = hookRoot.resolve("Loop-999/dir").createDirectories()
        val grantedElsewhere = home.resolve("Library/Developer/Granted").createDirectories()
        val stateElsewhere = home.resolve(".codex").createDirectories()
        listOf("workspace" to otherWorkspace, "granted" to grantedElsewhere, "state" to stateElsewhere).forEach { (name, target) ->
            val link = Files.createSymbolicLink(root.resolve("through-$name"), target)

            assertRefused(fiveProfiles(sandbox.copy(writable = listOf(link.resolve("LaunchAgents")))), link)
            assertRefused(mapOf("check" to fiveProfiles(sandbox, granted = listOf(link.resolve("x"))).getValue("check")), link)
            val state = SandboxNeeds(stateFolders = listOf(link.resolve("s")))
            assertRefused(
                mapOf(
                    "agent" to Profiles.agent(sandbox, DenyList(), state, attempt, host),
                    "reviewer" to Profiles.reviewer(sandbox, DenyList(), state, attempt, host),
                ),
                link,
            )
            listOf("LaunchAgents", "x", "s").forEach { assertFalse(Files.exists(target.resolve(it)), "$it made through the $name link") }
        }
    }

    @Test
    fun `m5-24 Loop never makes a missing folder through a link a user owns, wherever the link leads`() {
        // Review round 7 of #220: the process picks the parent, the config picks the name, and Loop made
        // <home>/Library/made-by-loop/sub outside any sandbox for the next profile to write.
        val library = home.resolve("Library").createDirectories()
        val link = Files.createSymbolicLink(root.resolve("picked"), library)

        assertRefused(fiveProfiles(sandbox.copy(writable = listOf(link.resolve("made-by-loop/sub")))), link)
        assertRefused(mapOf("check" to fiveProfiles(sandbox, granted = listOf(link.resolve("made-by-loop/sub"))).getValue("check")), link)
        assertFalse(Files.exists(library.resolve("made-by-loop"), LinkOption.NOFOLLOW_LINKS), "Loop made a folder through the link")
    }

    @Test
    fun `m5-24 a folder of sandbox writable in another issue's workspace gets no rule of its own`() {
        // Review round 7 of #220, the variant with no link: another issue's agent writes that folder, and could move what
        // it holds. The workspace root is denied but for the own workspace, so the folder stays out of reach.
        val other = hookRoot.resolve("Loop-999/out").createDirectories()
        val config = sandbox.copy(writable = listOf(other))
        val built =
            mapOf(
                "agent" to Profiles.agent(config, DenyList(), SandboxNeeds.NONE, hookAttempt.copy(temp = attemptTemp), host),
                "check" to Profiles.check(config, DenyList(), hookAttempt.copy(temp = attemptTemp), host),
                "hook" to Profiles.hook(config, DenyList(), hookAttempt, host, project),
            )

        built.forEach { (name, result) ->
            val profile = result.getOrThrow()
            assertFalse(profile.writable.any { it.path == other.toString() }, "the $name profile writes ${profile.writable}")
            assertFalse(literal(other) in profile.pinned, "the $name profile pins ${profile.pinned}")
        }
    }

    @Test
    fun `m5-24 a read only or deny read path reached through a link a user owns refuses every profile`() {
        // Review round 7 of #220: read_only [<R>/T/ro/secretdir], T/ro swapped for a link to <home>/private, and the next
        // agent and reviewer read <home>/private/secretdir. A deny_read path through the link would deny the target and
        // leave the folder it names readable.
        val private = home.resolve("private/secretdir").createDirectories().parent
        val ro = Files.createSymbolicLink(userTemp.resolve("ro"), private)
        listOf(sandbox.copy(readOnly = listOf(ro.resolve("secretdir"))), sandbox.copy(denyRead = listOf(ro.resolve("secretdir"))))
            .forEach { config ->
                val signIn = Profiles.agentHome(config, DenyList(), signInNeeds, loopHome, signInTemp, host)
                assertRefused(fiveProfiles(config) + ("sign in" to signIn), ro)
            }
    }

    @Test
    fun `m5-24 a folder named in another Unicode form than the one on disk is the same folder, never one that changed`() {
        // Review round 7 of #220: "café" decomposed on disk, composed in the config, was refused as changed.
        val decomposed = java.text.Normalizer.normalize("caf\u00e9", java.text.Normalizer.Form.NFD)
        root.resolve(decomposed).createDirectories()
        val config = sandbox.copy(writable = listOf(root.resolve("caf\u00e9")))

        fiveProfiles(config).forEach { (name, built) -> assertNull(built.exceptionOrNull()?.message, "the $name profile") }
    }

    @Test
    fun `m5-24 profiles built at once on one missing folder all make it or find it made`() {
        // Review round 7 of #220: eight builds at once failed 15 of 160 with "Loop could not make".
        val pool =
            java.util.concurrent.Executors
                .newFixedThreadPool(8)
        try {
            repeat(20) { round ->
                val config = sandbox.copy(writable = listOf(home.resolve("race/$round/a/b")))
                val start = java.util.concurrent.CountDownLatch(1)
                val builds =
                    (1..8).map {
                        pool.submit<Result<SandboxProfile>> {
                            start.await()
                            Profiles.agent(config, DenyList(), SandboxNeeds.NONE, attempt, host)
                        }
                    }
                start.countDown()
                assertEquals(emptyList(), builds.mapNotNull { it.get().exceptionOrNull()?.message }, "round $round")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `m5-24 a missing folder of sandbox writable is made by Loop, owner only, before a process that writes it starts`() {
        // Review round 6 of #220: the pin keeps the process from making it, so Loop makes it, never through a link.
        val missing = home.resolve("cache/a/b")
        val config = sandbox.copy(writable = listOf(missing))

        Profiles.reviewer(config, DenyList(), SandboxNeeds.NONE, attempt, host).getOrThrow()
        assertFalse(Files.exists(home.resolve("cache")), "the reviewer, which does not write it, made it")

        for ((name, built) in fiveProfiles(config).filterKeys { it != "reviewer" }) {
            val profile = built.getOrThrow()
            assertTrue(Files.isDirectory(missing, LinkOption.NOFOLLOW_LINKS), "the $name profile")
            assertContains(profile.pinned, literal(missing), "the $name profile")
            listOf(home.resolve("cache"), home.resolve("cache/a"), missing).forEach {
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(it)), "$it, the $name profile")
            }
        }

        val granted = home.resolve("Library/Developer/Missing/Loop-131")
        Profiles.check(sandbox, DenyList(), attempt, host, ResourceSandboxNeeds(writable = listOf(granted))).getOrThrow()
        assertTrue(Files.isDirectory(granted, LinkOption.NOFOLLOW_LINKS), "the check made its granted folder")

        val dangling = Files.createSymbolicLink(home.resolve("dangling"), home.resolve("nowhere"))
        assertRefused(fiveProfiles(sandbox.copy(writable = listOf(dangling))).filterKeys { it != "reviewer" }, dangling)
        assertFalse(Files.exists(home.resolve("nowhere")), "Loop made a folder through a link")
    }

    @Test
    fun `m5-24 each folder a profile writes by a rule of its own is pinned by its real path, so no process swaps it for a link`() {
        gradle.createDirectories()
        // Through /var on macOS, a link root owns, so the rules must name the real path.
        val through = throughSystemLink(gradle) ?: gradle
        val config = sandbox.copy(writable = listOf(through))

        val agent = Profiles.agent(config, DenyList(), SandboxNeeds(stateFolders = listOf(state)), attempt, host).getOrThrow()
        val hook = Profiles.hook(config, DenyList(), hookAttempt, host, project).getOrThrow()

        assertEquals(listOf(literal(workspace), literal(gradle), literal(state)), agent.pinned)
        assertEquals(listOf(literal(hookWorkspace), literal(gradle)), hook.pinned)
        listOf(agent, hook).forEach {
            assertContains(it.writable, subpath(gradle))
            if (through != gradle) {
                assertFalse(it.writable.any { rule -> rule.path.startsWith(through.toString()) }, "a rule names the path through the link")
            }
        }
    }

    @Test
    fun `m5-24 a folder of sandbox writable inside a folder the profile already writes gets no rule of its own`() {
        // Review round 5 of #220: a process can move such a folder's parent away and leave a link, which the folder's own
        // rule would follow. It is writable already, through the folder that holds it.
        val documents = home.resolve("Documents").createDirectories()
        val config = sandbox.copy(writable = listOf(userTemp.resolve("cache/x"), gradle, gradle.resolve("caches")))
        val built =
            fourProfiles(attempt, config).filterKeys { it != "reviewer" }.mapValues { it.value.getOrThrow() } +
                ("hook" to hookProfile(config))

        built.forEach { (name, profile) ->
            assertFalse(writable(profile, documents.resolve("x/evil")), "the $name profile writes through the moved parent")
            assertFalse(covers(profile.writable + profile.readable + profile.pinned, documents.resolve("x")), "the $name profile")
            assertFalse(profile.writable.any { it.path == gradle.resolve("caches").toString() }, "the $name profile")
            assertTrue(writable(profile, gradle.resolve("caches/x")), "the $name profile writes inside sandbox.writable")
        }
    }

    @Test
    fun `m5-24 a runner's state file that is a link opens nothing of its target, its rule names the file's own path`() {
        val zshrc = home.resolve(".zshrc").also { it.writeText("# the owner's\n") }
        val file = agentHome.resolve(".claude/.claude.json")
        file.parent.createDirectories()
        Files.createSymbolicLink(file, zshrc)

        val profile = Profiles.agentHome(sandbox, DenyList(), signInNeeds, loopHome, signInTemp, host).getOrThrow()

        assertContains(profile.writable, SandboxPath(file.toString(), Match.Prefix))
        assertFalse(writable(profile, zshrc), "the sign in writes the link's target")
    }

    @Test
    fun `m5-24 a hook writes the terminal device as a check does, since it runs in a session of its own with no terminal`() {
        // Review round 5 of #220: every sandboxed hook's sh opened it, a denial the hook did not cause.
        assertContains(hookProfile().writable, SandboxPath("/dev/tty", Match.Literal))
        assertFalse(SandboxPath("/dev/tty", Match.Literal) in profile().writable, "the agent's profile")
    }

    @Test
    fun `m5-24 a hook lock holding more entries or deeper folders than Loop's hook scripts make refuses the hook's profile`() {
        // Review round 5 of #220: the walk before each hook is bounded.
        val lock = projectGit.resolve("loop-worktree-hooks.lock").createDirectories()
        repeat(300) { lock.resolve("pid.$it").writeText("") }
        val many = Profiles.hook(sandbox, DenyList(), hookAttempt, host, project).exceptionOrNull()
        lock.toFile().deleteRecursively()
        lock.resolve("a/b/c/d/e/f").createDirectories()
        val deep = Profiles.hook(sandbox, DenyList(), hookAttempt, host, project).exceptionOrNull()
        lock.toFile().deleteRecursively()
        lock
            .resolve("a")
            .createDirectories()
            .resolve("pid")
            .writeText("42\n")

        assertIs<IllegalArgumentException>(many)
        assertContains(many.message.orEmpty(), "more than")
        assertIs<IllegalArgumentException>(deep)
        assertContains(deep.message.orEmpty(), "deeper than")
        assertTrue(Profiles.hook(sandbox, DenyList(), hookAttempt, host, project).isSuccess, "a lock as the scripts make it")
    }

    @Test
    fun `m5-24 Loop's keychain file inside the project is refused, since the hook profile reads the project`() {
        val refused =
            Profiles.hook(
                sandbox,
                DenyList(),
                hookAttempt,
                host.copy(keychainFile = project.resolve("loop.keychain-db")),
                project,
            )

        val error = refused.exceptionOrNull()
        assertIs<WorkflowError.InvalidConfig>(error)
        assertContains(error.message.orEmpty(), "the project folder")
    }

    /** What an iOS resource could grant a check (m5-26): a DerivedData folder of its own, outside the workspace. */
    private val granted: Path = home.resolve("Library/Developer/Xcode/DerivedData/Loop-131").createDirectories()

    private fun check() = Profiles.check(sandbox, DenyList(), attempt, host, ResourceSandboxNeeds(writable = listOf(granted))).getOrThrow()

    private fun holdout() =
        Profiles.holdout(sandbox, DenyList(), attempt, host, ResourceSandboxNeeds(writable = listOf(granted))).getOrThrow()

    private val holdoutFile: Path = loopHome.resolve("holdout/Loop-131/acceptance.sh")

    @Test
    fun `the check profile writes the agent's writable paths and a resource's granted paths, and never reads the holdout folder`() {
        val profile = check()

        listOf(
            workspace.resolve("src/Main.kt"),
            workspace.resolve(".scratch/x"),
            attemptTemp.resolve("x"),
            home.resolve(".gradle/caches/x"),
            userTemp.resolve("x"),
            userCache.resolve("x"),
            granted.resolve("Build/x"),
        ).forEach { assertTrue(writable(profile, it), "the check writes $it") }
        listOf(state.resolve("x"), home.resolve("Documents/x"), home.resolve(".gradle/init.d/x"), workspaceRoot.resolve("Loop-132/x"))
            .forEach { assertFalse(writable(profile, it), "the check writes $it") }
        assertFalse(readable(profile, holdoutFile), "the check reads the holdout folder")
        assertContains(profile.secrets, subpath(loopHome.resolve("holdout")))
        listOf(
            home.resolve(".ssh/id_ed25519"),
            home.resolve("Library/Keychains/login.keychain-db"),
            home.resolve("Library/Keychains/loop.keychain-db"),
            loopHome.resolve("attempts/x/tool-config.json"),
            userTemp.resolve("loop/a1b2c3d4.sock"),
            settings,
            login,
        ).forEach { assertFalse(readable(profile, it), "the check reads $it") }
    }

    @Test
    fun `the check profile denies gh, the credential helpers and the three operations, reaches no broker and keeps the network rule`() {
        bin.resolve("gh").writeText("#!/bin/sh\n")
        val profile = check()

        assertContains(profile.deniedExecutables, literal(bin.resolve("gh")))
        assertContains(profile.deniedExecutables, SandboxPath("$gitCore/git-credential-", Match.Prefix))
        assertEquals(Profiles.DENIED_OPERATIONS, profile.deniedOperations)
        assertEquals(emptyList(), profile.unixSockets)
        assertEquals(SandboxNetwork.CLOSED, profile.network)
        assertEquals(Profiles.CHECK_MACH_SERVICES, profile.machServices)
        assertFalse("com.apple.SecurityServer" in profile.machServices, "a check never asks the keychain server")
        assertFalse(profile.pseudoTerminal)
        assertContains(profile.denied, subpath(home.resolve(".gradle/daemon")))
    }

    @Test
    fun `a check and a holdout check open the terminal device, which reaches no terminal in their own session, the agent never`() {
        val tty = Path.of("/dev/tty")

        assertTrue(writable(check(), tty), "the check opens /dev/tty")
        assertTrue(writable(holdout(), tty), "the holdout opens /dev/tty")
        assertFalse(writable(profile(), tty), "the agent opens /dev/tty")
    }

    @Test
    fun `the holdout profile alone reads the holdout folder, and never writes it`() {
        val profile = holdout()

        assertTrue(readable(profile, holdoutFile), "the holdout reads its folder")
        assertFalse(writable(profile, holdoutFile), "the holdout writes its folder")
        assertTrue(writable(profile, workspace.resolve("src/Main.kt")), "the holdout writes the workspace like a check")
        assertTrue(writable(profile, granted.resolve("Build/x")), "the holdout writes a resource's granted path like a check")
        listOf(loopHome.resolve("attempts/x/tool-config.json"), home.resolve(".ssh/id_ed25519"), home.resolve("Library/Keychains/x"))
            .forEach { assertFalse(readable(profile, it), "the holdout reads $it") }
        val others =
            mapOf(
                "agent" to profile(),
                "reviewer" to reviewer(claudeNeeds).getOrThrow(),
                "check" to check(),
            )
        others.forEach { (name, other) -> assertFalse(readable(other, holdoutFile), "the $name profile reads the holdout folder") }
    }

    @Test
    fun `a resource's granted path that holds Loop's keychain file is refused`() {
        val refused =
            Profiles
                .check(sandbox, DenyList(), attempt, host, ResourceSandboxNeeds(writable = listOf(home.resolve("Library"))))
                .exceptionOrNull()

        assertIs<WorkflowError.InvalidConfig>(refused)
        assertContains(refused.message.orEmpty(), "the paths a resource grants")
    }

    /** SwiftPM's cache, which an iOS simulator grants its checks since no flag moves Xcode's manifest cache (m5-05). */
    private val swiftpmCache: Path = home.resolve("Library/Caches/org.swift.swiftpm").createDirectories()

    /** What the iOS simulator provider declares for a check that holds one (m5-26), in short. */
    private val simulator =
        ResourceSandboxNeeds(
            machServices =
                listOf(
                    "com.apple.CoreSimulator.CoreSimulatorService",
                    "com.apple.CoreSimulator.SimLaunchHost-arm64",
                    "com.apple.dt.instruments.dtarbiter.xpc",
                    "com.apple.FSEvents",
                ),
            writable = listOf(granted, swiftpmCache),
            unixSockets = listOf(Path.of("/private/var/tmp/com.apple.launchd.a1b2/com.apple.testmanagerd.unix-domain.socket")),
            pseudoTerminal = true,
            otherProcesses = true,
        )

    @Test
    fun `m5-26 a check holding an iOS simulator gets CoreSimulator, its DerivedData path and caches, a check holding none gets none`() {
        val ios =
            mapOf(
                "check" to Profiles.check(sandbox, DenyList(), attempt, host, simulator).getOrThrow(),
                "holdout" to Profiles.holdout(sandbox, DenyList(), attempt, host, simulator).getOrThrow(),
            )
        val plain =
            mapOf(
                "check" to Profiles.check(sandbox, DenyList(), attempt, host).getOrThrow(),
                "holdout" to Profiles.holdout(sandbox, DenyList(), attempt, host).getOrThrow(),
                "agent" to profile(),
            )
        val written = listOf(granted.resolve("Build/Products/x"), swiftpmCache.resolve("manifests/x"))

        for ((name, profile) in ios) {
            assertEquals(
                Profiles.CHECK_MACH_SERVICES + simulator.machServices.minus(Profiles.CHECK_MACH_SERVICES.toSet()),
                profile.machServices,
            )
            written.forEach { assertTrue(writable(profile, it), "the iOS $name writes $it") }
            assertFalse(writable(profile, granted.resolveSibling("Other/x")), "the iOS $name writes another DerivedData folder")
            assertFalse(readable(profile, home.resolve(".ssh/id_ed25519")), "the iOS $name reads a secret")
            assertEquals(
                listOf(literal(workspace), literal(gradle), literal(granted), literal(swiftpmCache), literal(attemptTemp)),
                profile.pinned,
                "the pins of the iOS $name",
            )
            assertEquals(simulator.unixSockets.map { it.toString() }, profile.unixSockets, "the test runner's socket of the iOS $name")
            assertTrue(profile.pseudoTerminal, "the iOS $name opens a pseudo terminal for xcodebuild test")
            assertTrue(profile.otherProcesses, "the iOS $name watches the test host")
        }
        for ((name, profile) in plain) {
            assertFalse(profile.machServices.any { it.startsWith("com.apple.CoreSimulator.") }, "the $name looks up CoreSimulator")
            assertFalse("com.apple.dt.instruments.dtarbiter.xpc" in profile.machServices, "the $name looks up Xcode's instruments")
            written.forEach {
                assertFalse(writable(profile, it), "the $name writes $it")
                assertFalse(readable(profile, it), "the $name reads $it")
            }
            // The agent's state folder is pinned too (Loop-252), and sandbox.writable's folder (review round 5 of #220).
            val runner = if (name == "agent") listOf(literal(state)) else emptyList()
            assertEquals(listOf(literal(workspace), literal(gradle)) + runner + checkTempPin(name), profile.pinned, "the pins of the $name")
            assertFalse(profile.unixSockets.any { "testmanagerd" in it }, "the $name reaches the test runner's socket")
            assertFalse(profile.otherProcesses, "the $name watches processes outside its sandbox")
        }
        assertFalse(plain.getValue("check").pseudoTerminal, "a check holding no simulator opens a pseudo terminal")
    }

    @Test
    fun `m5-26 a resource that grants a relative socket or folder makes the check one that cannot run`() {
        for (needs in listOf(
            ResourceSandboxNeeds(unixSockets = listOf(Path.of("testmanagerd.socket"))),
            ResourceSandboxNeeds(writable = listOf(Path.of("DerivedData"))),
        )) {
            val failure = Profiles.check(sandbox, DenyList(), attempt, host, needs).exceptionOrNull()
            assertContains(failure?.message.orEmpty(), "a resource grants the relative path")
        }
    }

    @Test
    fun `m5-26 a granted path inside a folder the check already writes gets no rule of its own, so a link there opens nothing`() {
        val documents = home.resolve("Documents").createDirectories()
        // The agent made each a link to a folder of the home: in its workspace, in the user temporary folder, in a cache.
        val links =
            listOf(
                workspace.resolve(".scratch").createDirectories().resolve("DerivedData"),
                userTemp.resolve("DerivedData"),
                home.resolve(".gradle").createDirectories().resolve("DerivedData"),
            ).onEach { Files.createSymbolicLink(it, documents) }
        val needs = ResourceSandboxNeeds(writable = links + listOf(granted))

        val profile = Profiles.check(sandbox, DenyList(), attempt, host, needs).getOrThrow()

        assertEquals(listOf(granted), Profiles.grantedFolders(sandbox, attempt, host, needs.writable))
        assertFalse(writable(profile, documents.resolve("x")), "the check writes through a link")
        assertFalse(readable(profile, documents.resolve("x")), "the check reads through a link")
        assertTrue(writable(profile, granted.resolve("x")), "the check writes its granted folder")
        assertEquals(listOf(literal(workspace), literal(gradle), literal(granted), literal(attemptTemp)), profile.pinned)
    }

    @Test
    fun `m5-40 the check and holdout profiles pin the check's own temporary folder and connect to no Unix socket`() {
        listOf("check" to check(), "holdout" to holdout()).forEach { (name, profile) ->
            assertContains(profile.pinned, literal(attemptTemp), "the $name profile")
            assertEquals(emptyList(), profile.unixSockets, "the $name profile")
        }
        val others =
            mapOf(
                "agent" to profile(),
                "reviewer" to reviewer(claudeNeeds).getOrThrow(),
                "hook" to hookProfile(),
                "sign in" to signIn().getOrThrow(),
            )
        others.forEach { (name, other) -> assertFalse(literal(attemptTemp) in other.pinned, "the $name profile pins ${other.pinned}") }
    }

    @Test
    fun `m5-40 a check's temporary folder in TEMP_ROOT is denied to the agent, the reviewer and a hook, and its own in the check`() {
        val tmp = Profiles.real(Path.of("/tmp"))
        assertEquals(tmp, CheckSandbox.TEMP_ROOT)
        if (System.getProperty("os.name").startsWith("Mac")) assertEquals(Path.of("/private/tmp"), CheckSandbox.TEMP_ROOT)
        // Never made: inside Loop's own check profile, /private/tmp is writable only in the check's own folder.
        val checkTemp = CheckSandbox.TEMP_ROOT.resolve(CheckSandbox.TEMP_PREFIX + "1234567890123456789")
        val file = checkTemp.resolve("junit-1/loop/a1b2c3d4.sock")

        val others =
            mapOf(
                "agent" to profile(),
                "reviewer" to reviewer(claudeNeeds).getOrThrow(),
                "hook" to hookProfile(),
                "another check" to check(),
            )
        others.forEach { (name, other) ->
            assertFalse(readable(other, file), "the $name profile reads a check's temporary folder")
            assertFalse(writable(other, file), "the $name profile writes a check's temporary folder")
        }
        val own = Profiles.check(sandbox, DenyList(), attempt.copy(temp = checkTemp), host).getOrThrow()
        assertTrue(readable(own, file), "the check reads its own temporary folder")
        assertTrue(writable(own, file), "the check writes its own temporary folder")
        assertContains(own.pinned, literal(checkTemp), "the check pins its own temporary folder")
    }
}
