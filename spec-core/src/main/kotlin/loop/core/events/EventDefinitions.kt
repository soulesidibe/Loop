package loop.core.events

/** Every event kind Loop records, each defined once (bl-80). */
object EventDefinitions {
    val all: List<EventDefinition> =
        listOf(
            // The attempt and its turns.
            AttemptStarted,
            AttemptFinished,
            Phase,
            TurnStarted,
            TurnCompleted,
            TurnFailed,
            TurnInputRequired,
            AttemptStalled,
            InterruptGraceExpired,
            StopGraceExpired,
            SessionStopFailed,
            SessionRotated,
            RunnerOutput,
            ContextSourceMissing,
            PromptRecordFailed,
            // Loop-551: the Gradle distribution fetched on the host for the sandbox.
            GradleDistributionFetch,
            // Pinned GitHub Swift packages mirrored on the host for the sandbox.
            SwiftPackageCopy,
            RunnerOutputRecordFailed,
            HookFinished,
            // m4-30: a human told that a run needs them, and a hook that failed without stopping the run.
            HumanNotified,
            HookFailed,
            // Context occupancy and rate limits, apart from spend.
            ContextUsage,
            ContextWindowUnknown,
            RateLimit,
            // m5-08: a call the runner's generated policy denied, with its deny list id.
            PolicyDenied,
            // m5-18: an operation the sandbox denied a process, with the process kind.
            SandboxDenied,
            // m5-18: the sandbox's denials of a process are not all known.
            SandboxDenialsIncomplete,
            // m5-33: the network proxy of an attempt refused a host.
            NetworkRefused,
            // m5-27: the audit after an attempt, and each violation it found.
            AuditFinished,
            AuditViolation,
            // Spend.
            Usage,
            TokenCapReached,
            TokenThreshold,
            BudgetWarning,
            BudgetReached,
            // The tracker.
            IssueMoved,
            IssueCommented,
            IssueLabeled,
            IssueMoveRequested,
            IssueCommentRequested,
            ToolRequestFailed,
            ToolRequestDropped,
            HumanTouched,
            QuestionAsked,
            FollowupRequested,
            FollowupFiled,
            QuestionAnswered,
            CommentIgnored,
            CommentAnchorFailed,
            // m5-16: every call to the broker of loop run, accepted, refused or replayed.
            BrokerCall,
            // Results and their verification.
            ResultSubmitted,
            ResultInvalid,
            ResultDiscarded,
            ResultRequested,
            EvidenceRecordFailed,
            CheckStarted,
            CheckFinished,
            Verdict,
            JudgmentCalls,
            AcceptanceCommandsFrozen,
            AcceptanceCommandsChanged,
            AcceptanceCommandsEmpty,
            AcceptanceCommandsAccepted,
            DiffBaseUnpinned,
            // m4-41: a verification replayed by `loop replay --verify`.
            ReplayVerdict,
            // Delivery.
            ApprovalRequested,
            ApprovalGiven,
            SentBack,
            BranchPushed,
            BranchPushFailed,
            PullRequestOpened,
            PullRequestUpdated,
            PullRequestFound,
            DeliveryFailed,
            BaseFetched,
            BaseFetchFailed,
            MergeCheckStarted,
            MergeCheckFinished,
            MergeRequeued,
            MergeRoundSkipped,
            MergeConflictEarly,
            EarlyCheckFailed,
            CiWaiting,
            CiFinished,
            DeliveryQueuePaused,
            DeliveryQueueResumed,
            PullRequestMerged,
            MergeRiskAssessed,
            AutoMergeFallback,
            // m4-34: the reactions to a waiting pull request.
            ReactionTriggered,
            ReactionSkipped,
            // Retries and parks.
            RetryScheduled,
            RetryDropped,
            IssueParked,
            IssueUnparked,
            CandidateSkipped,
            CandidateSkipEnded,
            // m5-30: approvals in the middle of a run.
            ApprovalRequestedMidRun,
            ApprovalRequestAnswered,
            // op-04: a request posted on its GitHub issue, which an approver's reply answers.
            ApprovalRequestAnchored,
            ApprovedCommandRan,
            ApprovedCommandRefused,
            // m5-36: the guard model.
            GuardDecided,
            // Resources.
            ResourceRequested,
            ResourceQueued,
            ResourceGranted,
            ResourceReleased,
            ResourceCheckFailed,
            // The run.
            Preflight,
            ConfigReloaded,
            ConfigReloadFailed,
            RunStopped,
            RunDraining,
            RunDrained,
            RunnerHoldStarted,
            RunnerHoldLifted,
            TrackerUnavailable,
            TrackerAvailable,
            ClaimReleased,
        )

    private val byName: Map<String, EventDefinition> = all.associateBy { it.name }

    /** The definition of [kind], or null for a kind Loop does not know. */
    fun of(kind: String): EventDefinition? = byName[kind]
}
