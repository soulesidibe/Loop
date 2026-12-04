package loop.core.sandbox

import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.SandboxNeeds
import loop.api.SandboxNetwork
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.core.workflow.WorkflowError
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-18, story 151: the agent's profile, built in the core from the workflow's `sandbox:` block, the deny list, the
 * runner's declared needs and the attempt's paths. Every rule names a real path, so the test's folders are real paths
 * too, and it runs on Linux as on macOS.
 */
class ProfilesTest {
    private val root: Path = createTempDirectory("loop-profiles").toRealPath()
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

    private fun subpath(path: Path) = SandboxPath(path.toString(), Match.Subpath)

    private fun literal(path: Path) = SandboxPath(path.toString(), Match.Literal)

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

    @Test
    fun `the workspace, its scratch folder, the attempt's temporary folder, the runner's state folder and sandbox writable are writable`() {
        val writable = profile().writable

        listOf(workspace, workspace.resolve(".scratch"), attemptTemp, state, home.resolve(".gradle"), userTemp, userCache).forEach {
            assertContains(writable, subpath(it), "$it writable")
        }
        listOf("/dev/null", "/dev/zero", "/dev/dtracehelper").forEach { assertContains(writable, SandboxPath(it, Match.Literal)) }
        assertContains(writable, SandboxPath("/dev/fd", Match.Subpath))
        assertFalse(covers(writable, home.resolve("Documents")), "nothing else of the home folder is writable")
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
    fun `before the proxy, outbound connections are open, loopback allowed and the network not audited`() {
        val network = profile().network

        assertEquals(SandboxNetwork(SandboxNetwork.Outbound.Open, loopback = true), network)
        assertFalse(network.audited)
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

    @Test
    fun `appleevent-send, lsopen and job-creation are denied`() {
        assertEquals(listOf("appleevent-send", "lsopen", "job-creation"), profile().deniedOperations)
    }

    @Test
    fun `the login keychain is readable only for a runner that declares it, and never writable`() {
        val keychains = home.resolve("Library/Keychains")
        val loginKeychain = keychains.resolve("login.keychain-db")

        val without = profile(needs = SandboxNeeds.NONE)
        assertContains(without.denied, subpath(keychains))
        assertFalse(covers(without.exceptions + without.readable, loginKeychain))

        val with = profile(needs = SandboxNeeds(loginKeychain = true))
        assertContains(with.denied, subpath(keychains))
        assertContains(with.exceptions, literal(loginKeychain))
        assertContains(with.readOnly, literal(loginKeychain))
        assertFalse(covers(with.writable, loginKeychain))
        assertFalse(covers(with.exceptions, keychains.resolve("other.keychain-db")), "the rest of the folder stays denied")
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
    fun `m5-24 the hook profile holds the workspace and the project's git folder as writable and no other path of the project`() {
        val profile = hookProfile()
        val writable = profile.writable

        assertContains(writable, subpath(hookWorkspace))
        listOf("refs", "logs", "objects", "worktrees").forEach { assertContains(writable, subpath(projectGit.resolve(it)), it) }
        listOf("refs/heads/loop/Loop-137", "logs/refs/heads/loop/Loop-137", "packed-refs", "packed-refs.lock").forEach {
            assertTrue(writes(profile, projectGit.resolve(it)), "$it, which Loop's hook scripts write")
        }
        listOf("loop-worktree-hooks.lock/pid", "loop-worktree-hooks.lock.takeover/pid", "loop-worktree-hooks.lock.stale.42").forEach {
            assertTrue(writes(profile, projectGit.resolve(it)), "$it, the lock of Loop's hook scripts")
        }
        val inProject = writable.filter { Path.of(it.path).startsWith(project) }.map { Path.of(it.path) }
        assertTrue(
            inProject.all { it == hookWorkspace || it == hookWorkspace.resolve(".scratch") || it.startsWith(projectGit) },
            "no other path of the project: $inProject",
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
        listOf("hooks", "info", "modules").forEach { assertContains(profile.readOnly, subpath(projectGit.resolve(it)), it) }
        listOf("config", "config.worktree").forEach { assertContains(profile.readOnly, literal(projectGit.resolve(it)), it) }
    }

    @Test
    fun `m5-24 the hook profile never writes the records of another live worktree, only stale ones and its own`() {
        val worktrees = projectGit.resolve("worktrees")
        val operator = home.resolve("PROJECTS/app-feature").createDirectories()
        operator.resolve(".git").writeText("gitdir: ${worktrees.resolve("app-feature")}\n")
        record(worktrees.resolve("app-feature"), operator)
        record(worktrees.resolve("gone"), home.resolve("PROJECTS/removed"))
        hookWorkspace.resolve(".git").writeText("gitdir: ${worktrees.resolve("Loop-137")}\n")
        record(worktrees.resolve("Loop-137"), hookWorkspace)
        val profile = hookProfile()

        listOf("config.worktree", "HEAD", "index", "locked", "info/sparse-checkout").forEach {
            assertFalse(writes(profile, worktrees.resolve("app-feature/$it")), "the live worktree's $it is not writable")
        }
        assertFalse(writes(profile, worktrees.resolve("app-feature")), "nor can its record be moved aside")
        assertFalse(writes(profile, worktrees), "nor the folder of the records")
        assertTrue(writes(profile, worktrees.resolve("gone/gitdir")), "a stale record, which worktree prune removes")
        assertTrue(writes(profile, worktrees.resolve("Loop-137/config.worktree")), "the hook's own workspace's record")
        assertTrue(writes(profile, worktrees.resolve("Loop-138/HEAD")), "a record worktree add makes")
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
            setOf(workspace, workspace.resolve(".scratch")),
            writable.map { Path.of(it.path) }.filter { it.startsWith(plain) }.toSet(),
        )
        assertContains(hookProfile(folder = linked).writable, subpath(common.resolve("refs")))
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
}
