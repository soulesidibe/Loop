package loop.cli.starter

import loop.core.workflow.IosSandboxMode
import loop.core.workflow.IosTestIdentifiers
import loop.core.workspace.SwiftPackageCopies
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText

/** An Xcode project or workspace: analyzes the project on macOS and wires `ios_ui_test` or a closed build check. */
internal object XcodeProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        val files = XcodeFiles(folder)
        if (!files.isXcodeProject) return null
        if (!folder.sandboxed) {
            return placeholderCheck(
                comment =
                    listOf(
                        "Set the check command, such as",
                        "xcodebuild test -scheme <scheme> -destination 'platform=iOS Simulator,name=<device>'",
                    ),
            )
        }
        return when (val plan = analyze(files, folder.iosRuntimes())) {
            is XcodePlan.Placeholder ->
                placeholderCheck(
                    comment =
                        listOf(
                            plan.message,
                            "Set the check command, such as",
                            "xcodebuild test -scheme <scheme> -destination 'platform=iOS Simulator,name=<device>'",
                        ),
                )
            is XcodePlan.Ready -> {
                val defaultMode = if (plan.hasUiTests) IosUiTestMode.SANDBOXED else IosUiTestMode.NONE
                starterCheckFor(plan, scheme = plan.defaultScheme, uiTestMode = defaultMode, folder = folder)
            }
        }
    }

    /**
     * Re-evaluates test target inclusion for a user-chosen [scheme] against shared `.xcscheme` files in [files]. For a
     * [plan] with no default scheme only: the test targets of another plan are already those of its default scheme.
     */
    fun forScheme(
        files: XcodeFiles,
        plan: XcodePlan.Ready,
        scheme: String,
    ): XcodePlan.Ready {
        val hasShared = files.hasSharedScheme(scheme)
        val unitTargets =
            if (hasShared) {
                plan.unitTestTargets.filter { files.schemeRunsAny(scheme, listOf(it)) }
            } else {
                plan.unitTestTargets
            }
        val uiTargets =
            if (hasShared) {
                plan.uiTestTargets.filter { files.schemeRunsAny(scheme, listOf(it)) }
            } else {
                plan.uiTestTargets
            }
        val hadAny = plan.unitTestTargets.isNotEmpty() || plan.uiTestTargets.isNotEmpty()
        val hasUnit = unitTargets.isNotEmpty()
        val hasUi = uiTargets.isNotEmpty()
        return plan.copy(
            defaultScheme = scheme,
            hasUnitTests = hasUnit,
            hasUiTests = hasUi,
            unitTestTargets = unitTargets,
            uiTestTargets = uiTargets,
            schemeExcludesTests = hadAny && hasShared && !hasUnit && !hasUi,
            buildOnly = !hasUnit && !hasUi,
        )
    }

    /** Tradeoff summary printed by interactive `loop init` before asking which UI test mode to use. */
    val UI_TEST_MODE_TEXT: List<String> =
        listOf(
            "Loop found an iOS UI test target. Choose how to run UI tests:",
            "  - sandboxed (default): builds in the closed sandbox and confines the app and UI test runner in an ephemeral " +
                "simulator. Auto merge stays available. Uses an undocumented macOS syscall and fails closed if an OS update breaks it.",
            "  - unconfined: builds in the closed sandbox, then runs tests on a normal simulator without app confinement. " +
                "Agent code in the app or UI tests can read your home folder and reach the network. Auto merge is forced off.",
            "  - none: skips local UI tests (run UI tests in CI instead).",
        )

    /** Builds the [StarterCheck] for a ready iOS [plan], chosen [scheme], and chosen [uiTestMode]. */
    fun starterCheckFor(
        plan: XcodePlan.Ready,
        scheme: String?,
        uiTestMode: IosUiTestMode,
        folder: ProjectFolder,
    ): StarterCheck {
        val xcodegenFolders = if (plan.usesXcodeGen) folder.toolFolders("xcodegen") else emptyList()
        val xcodegen =
            if (xcodegenFolders.isNotEmpty()) {
                SandboxSetup(readHome = xcodegenFolders, readHomeNames = listOf("xcodegen"))
            } else {
                SandboxSetup.NONE
            }
        val sandbox = if (plan.gitHubPackages.isEmpty()) xcodegen else xcodegen + PACKAGE_COPIES
        val afterCreate = if (plan.usesXcodeGen) "xcodegen generate" else null
        val extraSteps =
            buildList {
                if (folder.inClone(folder.path.resolve(".build/DerivedData"))) {
                    add("Add .build/ to .gitignore so DerivedData stays out of the diff.")
                }
                if (plan.gitHubPackages.isNotEmpty()) {
                    add(
                        "Loop copies the pinned GitHub Swift packages on the host into $PACKAGES_FOLDER, " +
                            "so github.com stays closed to the agent.",
                    )
                }
            }

        if (scheme == null) {
            return StarterCheck(
                command = null,
                comment =
                    listOf(
                        "Loop cannot tell which scheme to build: the project has several, or none for one app. " +
                            "Set the scheme in an ios_ui_test check, such as",
                        "type: ios_ui_test with scheme: <scheme>.",
                    ),
                sandbox = sandbox,
                nextSteps = extraSteps,
                protectedPaths = emptyList(),
                noAutoMerge = "Auto merge is off until you choose a scheme for this Xcode project.",
                iosPlan = plan,
                afterCreateHook = afterCreate,
            )
        }

        val groupNote =
            when {
                // Git ignores the project.pbxproj that XcodeGen makes, so the agent makes it again and never edits it.
                plan.usesXcodeGen ->
                    "XcodeGen makes the Xcode project from project.yml. After you add, rename or delete a Swift file, " +
                        "run `xcodegen generate`, and never edit project.pbxproj."
                !plan.usesSynchronizedFolders ->
                    "This Xcode project uses classic groups in project.pbxproj. If you add or rename a Swift file, " +
                        "update project.pbxproj; changes to project.pbxproj wait for human approval."
                else -> null
            }

        // `only_testing` takes a name of letters, digits and a few signs: with another one, such as "My AppTests", the
        // workflow would not load, so the unit tests cannot be the only ones to run.
        val unnamed = plan.unitTestTargets.filterNot(IosTestIdentifiers::isValid)
        val unitTestsOnly = uiTestMode == IosUiTestMode.NONE && plan.hasUiTests && plan.hasUnitTests
        // Build-only: either the project has no test targets, its shared scheme enables none, or the user opted out of
        // the UI tests with `none` and no unit test is left to run alone.
        val runBuildOnly =
            plan.buildOnly || (uiTestMode == IosUiTestMode.NONE && !plan.hasUnitTests) || (unitTestsOnly && unnamed.isNotEmpty())
        if (runBuildOnly) {
            val containerFlag = if (plan.isWorkspace) "-workspace" else "-project"
            // The check profile closes the owner's user caches, and `xcodebuild` must write there to read a Swift package. An
            // `ios_ui_test` gets this folder from Loop, a `command` has to name it. As there, a folder that `sandbox.env` names
            // wins; with no TMPDIR the value is empty, which macOS reads as none.
            val cmd =
                "$OWN_USER_HOME xcodebuild build-for-testing " +
                    "$containerFlag ${shellWord(plan.containerPath)} -scheme ${shellWord(scheme)} " +
                    "-destination 'generic/platform=iOS Simulator' -derivedDataPath .build/DerivedData -scmProvider system " +
                    "-IDEPackageSupportDisableManifestSandbox=YES -IDEPackageSupportDisablePluginExecutionSandbox=YES " +
                    "-skipMacroValidation -skipPackagePluginValidation CODE_SIGNING_ALLOWED=NO " +
                    "OTHER_SWIFT_FLAGS='\$(inherited) -Xfrontend -disable-sandbox'"
            val comment =
                buildList {
                    if (plan.schemeExcludesTests) {
                        add("Shared scheme $scheme enables no test targets; this check builds only until you add tests to the scheme.")
                    } else if (unitTestsOnly && unnamed.isNotEmpty()) {
                        add("Local UI tests are skipped, and only_testing cannot name the unit test target ${unnamed.first()}.")
                        add("This check builds the app in the closed sandbox. To run the unit tests, rename the target.")
                    } else if (uiTestMode == IosUiTestMode.NONE && plan.hasUiTests) {
                        add("Local UI tests are skipped; this check builds the app in the closed sandbox (run UI tests in CI).")
                    } else {
                        add("No iOS test targets were found; this check builds the app in the closed sandbox.")
                    }
                }
            return StarterCheck(
                command = cmd,
                comment = comment,
                sandbox = sandbox,
                nextSteps = extraSteps,
                runsTool = StarterCheck.uses("xcodebuild"),
                protectedPaths = PROTECTED,
                noAutoMerge = "Auto merge is off: this check builds the app but runs no tests.",
                iosPlan = plan,
                afterCreateHook = afterCreate,
                promptNotes = listOfNotNull(groupNote),
            )
        }

        val sandboxMode = if (uiTestMode == IosUiTestMode.UNCONFINED) IosSandboxMode.Unconfined else IosSandboxMode.Sandboxed
        val onlyTesting = if (unitTestsOnly) plan.unitTestTargets else emptyList()
        val comment =
            buildList {
                when {
                    sandboxMode == IosSandboxMode.Unconfined -> {
                        add("Unconfined iOS simulator tests: app and UI test code run without app confinement.")
                        add("Auto merge stays off while sandbox_mode is unconfined.")
                    }
                    onlyTesting.isNotEmpty() -> {
                        add("Sandboxed iOS unit tests only (local UI tests skipped; run UI tests in CI).")
                    }
                    else -> {
                        add("Builds in the closed sandbox, then runs tests on a confined ephemeral iOS simulator.")
                    }
                }
            }
        val promptNotes =
            listOfNotNull(
                "Run the iOS tests with Loop's run_ui_tests tool (`mcp__loop__run_ui_tests`, or " +
                    "`loop tool run-ui-tests --only-testing <Target/Class/testMethod>`) before you hand off: " +
                    "Loop runs them on a simulator too, and delivers only a result that passes.",
                groupNote,
            )
        return StarterCheck(
            command = null,
            comment = comment,
            sandbox = sandbox,
            nextSteps = extraSteps,
            protectedPaths = if (sandboxMode == IosSandboxMode.Sandboxed) PROTECTED else emptyList(),
            noAutoMerge =
                if (sandboxMode == IosSandboxMode.Unconfined) {
                    "Auto merge is off: unconfined iOS simulator tests run outside the app sandbox."
                } else {
                    null
                },
            iosUiTest =
                IosUiTestStarter(
                    containerPath = plan.containerPath,
                    isWorkspace = plan.isWorkspace,
                    scheme = scheme,
                    sandboxMode = sandboxMode,
                    onlyTesting = onlyTesting,
                ),
            iosPlan = plan,
            afterCreateHook = afterCreate,
            promptNotes = promptNotes,
        )
    }

    /** Where Loop copies the pinned GitHub packages on the host, see `SwiftPackageCopies`. */
    private const val PACKAGES_FOLDER = "~/${SwiftPackageCopies.TOOLS_DIR}/${SwiftPackageCopies.PACKAGES_DIR}"

    /** Gives the `xcodebuild` after it user caches in the temporary folder of its shell. */
    internal const val OWN_USER_HOME: String = "CFFIXED_USER_HOME=\"\${CFFIXED_USER_HOME:-\${TMPDIR:+\${TMPDIR%/}/user-home}}\""

    /**
     * What turns the copies on: Loop makes them only when `sandbox.read_home` covers their folder, and a build reads
     * them only through the git config that Loop writes there. The agent gets that config too, which has no name and no
     * email, so init also writes those of the user.
     */
    private val PACKAGE_COPIES =
        SandboxSetup(
            env =
                listOf(
                    SandboxVariable(
                        "GIT_CONFIG_GLOBAL",
                        "$PACKAGES_FOLDER/${SwiftPackageCopies.GITCONFIG_FILE}",
                        comment = "Sends git to Loop's copies of the pinned GitHub Swift packages, in place of github.com.",
                    ),
                ),
            readHome = listOf(PACKAGES_FOLDER),
            readHomeNames = listOf("Loop's copies of your Swift packages"),
            gitIdentity = true,
        )

    private fun placeholderCheck(comment: List<String>): StarterCheck =
        StarterCheck(
            null,
            comment = comment,
            // Without auto merge, nothing reads them.
            protectedPaths = emptyList(),
            noAutoMerge =
                "Auto merge is off for an Xcode project: a check that uses a simulator does not run fully in the sandbox.",
        )

    /**
     * The project files of Xcode beside those of another type, such as `ios/App.xcodeproj` in a Node project: the check of
     * that type never builds them, so it says nothing of a change to one.
     */
    val FILES = listOf("**/*.xcodeproj/", "**/*.xcworkspace/")

    /**
     * The protected paths of an iOS project whose check builds it: those of a check that can have auto merge, see
     * [starterCheckFor].
     */
    val PROTECTED: List<String> =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/*.xcodeproj/",
                "**/*.xcworkspace/",
                "**/*.xctestplan",
                "**/*.xcconfig",
                "**/*.entitlements",
                // Xcode names that of an extension `<target>-Info.plist`.
                "**/*Info.plist",
                "**/PrivacyInfo.xcprivacy",
                "**/Package.swift",
                "**/Package@swift-*.swift",
                "**/Package.resolved",
                "**/.swiftpm/configuration/",
                "**/.swift-version",
                "**/project.yml",
                "**/Project.swift",
                "**/Workspace.swift",
                "**/Tuist.swift",
                "**/Tuist/",
                "**/Podfile",
                "**/Podfile.lock",
                // The build runs the scripts of a committed Pods/.
                "**/Pods/",
                "**/Cartfile",
                "**/Cartfile.resolved",
                "**/Carthage/",
                "**/fastlane/",
                "**/Fastfile",
            )

    /** Why an Xcode project gets a placeholder check instead of an automatic iOS check. */
    enum class PlaceholderReason {
        /** Tuist generates the project and may download plugins that the sandbox blocks. */
        TUIST,

        /** `project.yml` is present, but XcodeGen has not made the project here, so its targets are not known. */
        PROJECT_NOT_GENERATED,

        /** `.gitignore` names the project, and no `project.yml` says how to make it again. */
        PROJECT_NOT_IN_GIT,

        /** `Podfile` is present, but `Pods/` or the workspace that uses it is not committed in git. */
        PODS_NOT_COMMITTED,

        /** Remote Swift packages exist, but no committed `Package.resolved` was found. */
        MISSING_PACKAGE_RESOLVED,

        /** A remote Swift package, a pinned one included, uses SSH, credentials, a registry, or a host other than `github.com`. */
        UNSUPPORTED_REMOTE_PACKAGE,

        /** No target supports iOS (macOS, tvOS, watchOS, or visionOS only). */
        NON_IOS_PLATFORM,

        /** No installed iOS simulator runtime is new enough for the project's deployment target. */
        NO_MATCHING_RUNTIME,

        /** An `.xcodeproj` could not be found or parsed. */
        UNREADABLE_PROJECT,
    }

    /** Result of analyzing an Xcode folder for `loop init` without running `xcodebuild`. */
    sealed class XcodePlan {
        /**
         * The project is ready for an automatic iOS check.
         *
         * When [appTargets] has more than one entry, interactive `loop init` asks the user to choose a scheme;
         * `--yes` selects [defaultScheme] if non-null, else falls back to a placeholder.
         */
        data class Ready(
            /** Relative path to the `.xcworkspace` or `.xcodeproj` passed to `-workspace` or `-project`. */
            val containerPath: String,
            /** True when [containerPath] is an `.xcworkspace`, false for `.xcodeproj`. */
            val isWorkspace: Boolean,
            /** True when `project.yml` is present and the `.xcodeproj` is ignored by git (`xcodegen generate`). */
            val usesXcodeGen: Boolean,
            /** True when the project has at least one iOS unit test target. */
            val hasUnitTests: Boolean,
            /** True when the project has at least one iOS UI test target. */
            val hasUiTests: Boolean,
            /** iOS unit test target names. */
            val unitTestTargets: List<String> = emptyList(),
            /** iOS UI test target names. */
            val uiTestTargets: List<String> = emptyList(),
            /** True when a shared `.xcscheme` exists for [defaultScheme] but enables none of the project's test targets. */
            val schemeExcludesTests: Boolean = false,
            /** True when neither unit nor UI tests will run (build-only; auto merge held). */
            val buildOnly: Boolean,
            /** iOS app target names. The scheme of one is [XcodeFiles.schemeOf] it, often not the same name. */
            val appTargets: List<String>,
            /** Shared scheme names found on disk. */
            val sharedSchemes: List<String>,
            /** The scheme of the only app, or of the app named as the project; null when that leaves a choice. */
            val defaultScheme: String?,
            /** True when the project uses Xcode 16+ file-system synchronized root groups. */
            val usesSynchronizedFolders: Boolean,
            /** Highest iOS deployment target required across iOS targets, or null. */
            val requiredIosVersion: XcodeFiles.IosVersion?,
            /** The Swift packages on github.com, those that other packages need included. */
            val gitHubPackages: List<String>,
        ) : XcodePlan()

        /** The project requires a placeholder check with [reason] and a clear [message] for the user. */
        data class Placeholder(
            val reason: PlaceholderReason,
            val message: String,
        ) : XcodePlan()
    }

    /**
     * Analyzes [files] into an [XcodePlan] without starting `xcodebuild`.
     *
     * Pass [installedIosRuntimes] to check deployment-target compatibility (null skips the runtime check; an empty
     * list means no iOS runtime is installed).
     */
    fun analyze(
        files: XcodeFiles,
        installedIosRuntimes: List<XcodeFiles.IosVersion>? = null,
    ): XcodePlan {
        if (files.hasTuist && files.projectIgnored) {
            return XcodePlan.Placeholder(
                PlaceholderReason.TUIST,
                "Tuist generates this Xcode project and may download plugins, which the sandbox blocks. Set the check command yourself.",
            )
        }
        if (files.primaryProject == null && files.hasXcodeGen) {
            return XcodePlan.Placeholder(
                PlaceholderReason.PROJECT_NOT_GENERATED,
                "XcodeGen has not made the Xcode project yet. Run xcodegen generate, then run loop init --force.",
            )
        }
        val main = files.primaryProject
        if (main != null && files.projectIgnored && !files.hasXcodeGen) {
            return XcodePlan.Placeholder(
                PlaceholderReason.PROJECT_NOT_IN_GIT,
                "The Xcode project is not in git, so a clone does not hold it. Commit it, or set your own command.",
            )
        }
        if (files.hasPodfile && (!files.podsInClone || files.primaryWorkspace == null)) {
            return XcodePlan.Placeholder(
                PlaceholderReason.PODS_NOT_COMMITTED,
                "Pods/ or its workspace is not in git, and the sandbox closes the hosts of CocoaPods. Commit both, or set your own command.",
            )
        }
        val projects = files.parsedProjects
        if (main == null || projects == null) {
            return XcodePlan.Placeholder(
                PlaceholderReason.UNREADABLE_PROJECT,
                "Loop could not read project.pbxproj for this Xcode project. Set the check command yourself.",
            )
        }

        val name = main.name.removeSuffix(XcodeFiles.XCODEPROJ)
        val iosTargets = projects.flatMap { it.iosTargets }
        if (iosTargets.isEmpty()) {
            return XcodePlan.Placeholder(
                PlaceholderReason.NON_IOS_PLATFORM,
                "$name has no iOS target (macOS, tvOS, watchOS, or visionOS only). Set the check command yourself.",
            )
        }

        val pinned = files.pinnedPackages
        val remote = (projects.flatMap { it.remotePackages } + pinned.orEmpty()).distinctBy { it.url }
        remote.firstOrNull { !it.isPublicGitHub }?.let { unsupported ->
            return XcodePlan.Placeholder(
                PlaceholderReason.UNSUPPORTED_REMOTE_PACKAGE,
                "Loop mirrors only public https://github.com/ Swift packages, not ${withoutSecrets(
                    unsupported.url,
                )}. Set the check command yourself.",
            )
        }
        if (remote.isNotEmpty() && pinned == null) {
            return XcodePlan.Placeholder(
                PlaceholderReason.MISSING_PACKAGE_RESOLVED,
                "Remote Swift packages are listed without a committed Package.resolved. Commit Package.resolved, then run loop init --force.",
            )
        }

        val requiredIos = iosTargets.mapNotNull { it.iosDeploymentTarget }.maxOrNull()
        if (installedIosRuntimes != null && installedIosRuntimes.none { requiredIos == null || it >= requiredIos }) {
            val needed = requiredIos?.let { " (needs iOS $it)" }.orEmpty()
            return XcodePlan.Placeholder(
                PlaceholderReason.NO_MATCHING_RUNTIME,
                "This Mac has no iOS runtime that $name supports$needed. Install one in Xcode, Settings, Components.",
            )
        }

        val workspace = files.primaryWorkspace
        val apps = iosTargets.named(XcodeFiles.TargetKind.APP)
        val unitTargets = iosTargets.named(XcodeFiles.TargetKind.UNIT_TEST)
        val uiTargets = iosTargets.named(XcodeFiles.TargetKind.UI_TEST)
        val defaultTarget =
            if (apps.isEmpty()) {
                iosTargets.named(XcodeFiles.TargetKind.FRAMEWORK).let { all -> all.firstOrNull { it == name } ?: all.singleOrNull() }
            } else {
                apps.singleOrNull() ?: apps.firstOrNull { it == name }
            }
        val defaultScheme = defaultTarget?.let(files::schemeOf)
        val hasSharedDefault = files.hasSharedScheme(defaultScheme)
        val effectiveUnitTargets =
            if (hasSharedDefault) {
                unitTargets.filter { files.schemeRunsAny(defaultScheme, listOf(it)) }
            } else {
                unitTargets
            }
        val effectiveUiTargets =
            if (hasSharedDefault) {
                uiTargets.filter { files.schemeRunsAny(defaultScheme, listOf(it)) }
            } else {
                uiTargets
            }
        val anyTargetTests = unitTargets.isNotEmpty() || uiTargets.isNotEmpty()
        val hasUnitTests = effectiveUnitTargets.isNotEmpty()
        val hasUiTests = effectiveUiTargets.isNotEmpty()
        val schemeExcludesTests = anyTargetTests && hasSharedDefault && !hasUnitTests && !hasUiTests

        return XcodePlan.Ready(
            containerPath =
                files.folder.path
                    .relativize(workspace ?: main)
                    .invariantSeparatorsPathString,
            isWorkspace = workspace != null,
            usesXcodeGen = files.hasXcodeGen && files.projectIgnored,
            hasUnitTests = hasUnitTests,
            hasUiTests = hasUiTests,
            unitTestTargets = effectiveUnitTargets,
            uiTestTargets = effectiveUiTargets,
            schemeExcludesTests = schemeExcludesTests,
            buildOnly = !hasUnitTests && !hasUiTests,
            appTargets = apps,
            sharedSchemes = files.sharedSchemes,
            defaultScheme = defaultScheme,
            usesSynchronizedFolders = projects.any { it.hasSynchronizedFolders },
            requiredIosVersion = requiredIos,
            gitHubPackages = remote.map { it.url },
        )
    }

    private fun List<XcodeFiles.Target>.named(kind: XcodeFiles.TargetKind): List<String> =
        filter { it.kind == kind }.map { it.name }.distinct().sorted()

    /** The [url] of a package without the user, password and query that can hold a token, for a message. */
    private fun withoutSecrets(url: String): String = url.replace(Regex("//[^/]*@"), "//").substringBefore('?')

    /**
     * [check] with the iOS code that it does not build protected: the whole folder that holds an `.xcodeproj` or an
     * `.xcworkspace`, such as `ios/` or `iosApp/`, or the [TOP_FILES] when one is at the top of the repository, and the
     * [FILES] anywhere. With no [topFiles], one at the top adds nothing: the check builds files of these kinds, and each
     * change to them would wait. Every type goes through here, see [starterCheck].
     */
    fun protectMixed(
        check: StarterCheck,
        folder: ProjectFolder,
        topFiles: Boolean,
    ): StarterCheck {
        val parents = xcodeParents(folder.path)
        val subfolders = minimalFolders(parents.filter { it.isNotEmpty() }).map { "$it/" }
        val top = topFiles && TOP in parents
        return check.withUnbuilt(
            folders = subfolders + if (top) listOf(TOP) else emptyList(),
            paths = FILES + subfolders + if (top) TOP_FILES else emptyList(),
        )
    }

    /**
     * The last lines of `loop init` on the [StarterCheck.unbuilt] of [check]. With [autoMerge], a change there waits for
     * the user while others merge. Without it each result waits, so the line says only that nothing tests the change.
     */
    fun nextSteps(
        check: StarterCheck,
        autoMerge: Boolean,
    ): List<String> {
        // Nobody knows what a typed command of another tool builds.
        val start = if (check.custom) "Your check may not build" else "The check does not build"
        val subfolders = check.unbuilt - TOP
        if (!autoMerge) {
            val places = subfolders + listOf("the Xcode project at the top").filter { TOP in check.unbuilt }
            return listOfNotNull(
                "$start ${places.joinedWith("and")}, so test a change there yourself before you approve it.".takeIf { places.isNotEmpty() },
            )
        }
        return listOfNotNull(
            "$start ${subfolders.joinedWith("and")}, so a change there waits for you.".takeIf { subfolders.isNotEmpty() },
            "$start the Xcode project at the top, so a change to a Swift, Objective-C, interface or settings file waits for you."
                .takeIf { TOP in check.unbuilt },
        )
    }

    /** Relative parent folders of every `.xcodeproj` or `.xcworkspace` under [root], `""` for the root itself. */
    private fun xcodeParents(root: Path): Set<String> {
        val found = mutableSetOf<String>()
        var entries = 0
        val visitor =
            object : SimpleFileVisitor<Path>() {
                private fun next(): FileVisitResult = if (++entries > MAX_ENTRIES) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE

                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir == root) return next()
                    if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE
                    val name = dir.name
                    if (name.endsWith(".xcodeproj") || name.endsWith(".xcworkspace")) {
                        val parent = dir.parent
                        found += if (parent == root) "" else root.relativize(parent).invariantSeparatorsPathString
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return if (name.startsWith(".") || name.lowercase() in SKIPPED_DIRS) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        next()
                    }
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = next()
            }
        runCatching { Files.walkFileTree(root, emptySet(), MAX_DEPTH, visitor) }
        return found
    }

    /** Sorted folders with no entry already covered by an ancestor in the list. */
    private fun minimalFolders(folders: List<String>): List<String> {
        val kept = mutableListOf<String>()
        for (folder in folders.sorted()) {
            if (kept.none { folder.startsWith("$it/") }) kept += folder
        }
        return kept
    }

    /** Why the typed [command] gets no auto merge, when it or a script that it runs names `xcodebuild`, or null. */
    fun noAutoMerge(
        command: String,
        folder: ProjectFolder,
    ): String? {
        val scripts = folder.scripts(command).asSequence().map { runCatching { it.readText() }.getOrDefault("") }
        if ((sequenceOf(command) + scripts).none(XCODEBUILD::containsMatchIn)) return null
        return "Auto merge is off: your check uses xcodebuild, and a check that uses a simulator does not run fully in the sandbox."
    }

    /** `xcodebuild` as a program, at any path, and not as a part of another name. */
    private val XCODEBUILD = Regex("""(?<![\w.-])xcodebuild(?![\w/-]|\.\w)""")

    /** The top of the repository, in [StarterCheck.unbuilt]. */
    private const val TOP = ""

    /** The files of an Xcode project at the top, whose folder also holds the code that the check builds. */
    private val TOP_FILES =
        listOf(
            "**/*.swift",
            "**/*.h",
            "**/*.m",
            "**/*.mm",
            "**/*.storyboard",
            "**/*.xib",
            "**/*.plist",
            "**/*.entitlements",
            "**/*.xcconfig",
        )

    /** A bundle is found above this level only: the walk does not enter a folder at its last level. */
    private const val MAX_DEPTH = 6
    private const val MAX_ENTRIES = 20_000

    /** Not `packages`, which holds the apps of a Node or a Dart monorepo. */
    private val SKIPPED_DIRS =
        setOf(
            "bin",
            "build",
            "carthage",
            "deps",
            "deriveddata",
            "dist",
            "extern",
            "external",
            "node_modules",
            "obj",
            "out",
            "pods",
            "target",
            "third_party",
            "vendor",
        )
}
