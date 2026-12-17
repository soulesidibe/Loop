package loop.tracker.github

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import loop.api.ActionsJob
import loop.api.ActionsJobs
import loop.api.ActionsRun
import loop.api.ActionsRuns
import loop.api.ActionsStep
import loop.api.LoopMarker
import loop.api.Mergeability
import loop.api.PullRequest
import loop.api.PullRequestReview
import loop.api.PullRequestReviews
import loop.api.PullRequestState
import loop.api.ReviewComment
import loop.api.ThreadComment
import loop.api.TrackerError
import java.net.URI
import java.net.URLEncoder
import kotlin.time.Instant

/**
 * The pull requests of [owner]/[repo] through [client] (m2-25), opened against [base] from a branch of the same
 * repository: looked up in every state, opened, updated, and since m2-26 merged behind a sha guard, with the tip of
 * [base] read right before. Each request is sent once, with the rate limit hold of the shared [GitHubClient].
 */
class GitHubPullRequests(
    private val client: GitHubClient,
    private val owner: String,
    private val repo: String,
    private val base: String,
) {
    private val pullsPath = "${client.apiUrl}/repos/$owner/$repo/pulls"
    private val commitsPath = "${client.apiUrl}/repos/$owner/$repo/commits"
    private val runsPath = "${client.apiUrl}/repos/$owner/$repo/actions/runs"

    /**
     * The pull request whose head is [owner]:[branch] and whose base is [base], whatever its state: the open one when
     * there is one, else the merged one with the highest number, else the closed one with the highest number; null
     * when there is none. GitHub filters by head and base, and the answer is filtered again by `head.ref` and
     * `base.ref`. An answer that cannot be read fails with [TrackerError.Malformed]; other failures are those of
     * [GitHubClient.send].
     */
    suspend fun find(branch: String): PullRequest? {
        val head = encode("$owner:$branch")
        val url = URI("$pullsPath?head=$head&base=${encode(base)}&state=all&per_page=$PER_PAGE")
        val response = client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a pull request lookup")
        val items = GitHubClient.parse(response.body, url) as? JsonArray ?: throw TrackerError.Malformed(url.toString())
        val found =
            items.mapIndexed { index, item ->
                val pull = item as? JsonObject ?: throw TrackerError.Malformed("$url, item $index")
                pull to (read(pull, created = false) ?: throw TrackerError.Malformed("$url, item $index"))
            }
        val matching =
            found
                .filter { (pull, _) -> pull.ref("head") == branch && pull.ref("base") == base }
                .map { it.second }
        return PullRequestState.entries
            .firstNotNullOfOrNull { state -> matching.filter { it.state == state }.maxByOrNull { it.number } }
    }

    /**
     * Creates a pull request from [branch] against [base]. A create answered 422 because the pull request already
     * exists, a race with another delivery, looks it up exactly once more and patches the open one; no open one then,
     * or any other 422, fails with [TrackerError.Status]. A [body] over [MAX_BODY_CHARS] characters, counted as code
     * points like GitHub, fails with [TrackerError.Rejected] before any request. A success that cannot be read as a
     * pull request fails with [TrackerError.Malformed]. Other failures are those of [GitHubClient.send].
     */
    suspend fun open(
        branch: String,
        title: String,
        body: String,
    ): PullRequest {
        checkBody(body)
        val url = URI(pullsPath)
        val request =
            JsonObject(
                mapOf(
                    "title" to JsonPrimitive(title),
                    "head" to JsonPrimitive(branch),
                    "base" to JsonPrimitive(base),
                    "body" to JsonPrimitive(body),
                ),
            ).toString()
        val response = client.exchange("POST", url, expected = setOf(UNPROCESSABLE), body = request)
        if (response.status != UNPROCESSABLE) return readResponse(response, url, created = true)
        val reasons = GitHubClient.detail(response.body)
        if (!reasons.contains(ALREADY_EXISTS, ignoreCase = true)) throw TrackerError.Status(UNPROCESSABLE, reasons)
        val number =
            find(branch)?.takeIf { it.state == PullRequestState.Open }?.number
                ?: throw TrackerError.Status(
                    UNPROCESSABLE,
                    "$reasons, but no open pull request has the head $owner:$branch",
                )
        return update(number, title, body)
    }

    /** Patches the [title] and [body] of the pull request [number]; the body limit and the failures are those of [open]. */
    suspend fun update(
        number: Long,
        title: String,
        body: String,
    ): PullRequest {
        checkBody(body)
        val url = URI("$pullsPath/$number")
        val request = JsonObject(mapOf("title" to JsonPrimitive(title), "body" to JsonPrimitive(body))).toString()
        val response = client.send("PATCH", url, absent = emptySet(), body = request) ?: error("no status is absent for a patch")
        return readResponse(response, url, created = false)
    }

    /**
     * The commit [base] is at on GitHub now (m2-26), `object.sha` of `GET /repos/<owner>/<repo>/git/ref/heads/<base>`.
     * A base that is not a safe branch name ([GitPush.isBaseName]) fails with [TrackerError.Rejected] before any
     * request; an answer that is not that ref with a full commit id fails with [TrackerError.Malformed]; other failures
     * are those of [GitHubClient.send], a missing base a 404 [TrackerError.Status].
     */
    suspend fun baseTip(): String {
        val url = baseRefUrl()
        val response = client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a ref read")
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        val ref = item.string("ref")
        if (ref != null && ref != "refs/heads/$base") throw TrackerError.Malformed(url.toString())
        return (item["object"] as? JsonObject)?.string("sha")?.takeIf { COMMIT_ID.matches(it) }
            ?: throw TrackerError.Malformed(url.toString())
    }

    /**
     * Loop-221: whether [base] exists on GitHub, false when its ref is answered 404; a read of [baseTip] otherwise, whose
     * failures it shares.
     */
    suspend fun baseExists(): Boolean {
        val url = baseRefUrl()
        client.send("GET", url, absent = setOf(NOT_FOUND)) ?: return false
        return true
    }

    /**
     * Whether the commit [sha] is reachable from [branch] on GitHub now (m5-29), the `status` of
     * `GET /repos/<owner>/<repo>/compare/<branch>...<sha>`: `behind` or `identical` when the branch holds the commit,
     * `ahead` or `diverged` when it does not. A 404 is a commit GitHub does not know, not reachable: the other reads of
     * the same audit prove the token reads the repository. A [sha] that is not a full commit id or a [branch] that is
     * not a safe branch name fails with [TrackerError.Rejected] before any request; an answer with another status fails
     * with [TrackerError.Malformed]; other failures are those of [GitHubClient.send].
     */
    suspend fun reachable(
        sha: String,
        branch: String,
    ): Boolean {
        if (!COMMIT_ID.matches(sha)) throw TrackerError.Rejected("\"$sha\" is not a full commit id. Nothing was sent")
        if (!GitPush.isBaseName(branch)) throw TrackerError.Rejected("\"$branch\" is not a branch name Loop reads. Nothing was sent")
        val url = URI("${client.apiUrl}/repos/$owner/$repo/compare/${path(branch)}...$sha")
        val response = client.send("GET", url, absent = setOf(NOT_FOUND)) ?: return false
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        return when (item.string("status")) {
            "behind", "identical" -> true
            "ahead", "diverged" -> false
            else -> throw TrackerError.Malformed(url.toString())
        }
    }

    /**
     * The branches under `release/` on GitHub now (m5-29), from `GET /repos/<owner>/<repo>/git/matching-refs/heads/release/`,
     * every page up to [MAX_REVIEW_PAGES], in GitHub's order. An answer that is not a list of refs fails with
     * [TrackerError.Malformed], a link that repeats or too many pages with [TrackerError.Pagination]; other failures are
     * those of [GitHubClient.send].
     */
    suspend fun releaseBranches(): List<String> {
        val branches = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var url: URI? = URI("${client.apiUrl}/repos/$owner/$repo/git/matching-refs/heads/$RELEASE_PREFIX?per_page=$PER_PAGE")
        while (url != null) {
            if (seen.size == MAX_REVIEW_PAGES) throw TrackerError.Pagination("more than $MAX_REVIEW_PAGES pages of release branches")
            if (!seen.add(url.toString())) throw TrackerError.Pagination("the next page link repeats $url")
            val response = client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a refs read")
            val items = GitHubClient.parse(response.body, url) as? JsonArray ?: throw TrackerError.Malformed(url.toString())
            items.forEachIndexed { index, item ->
                val ref = (item as? JsonObject)?.string("ref") ?: throw TrackerError.Malformed("$url, item $index")
                val name = ref.removePrefix("refs/heads/")
                if (name == ref || !name.startsWith(RELEASE_PREFIX)) throw TrackerError.Malformed("$url, item $index")
                branches += name
            }
            url = GitHubClient.nextPage(response, url, client.apiUrl)
        }
        return branches
    }

    /**
     * The pull request [number] (m5-29), `GET /repos/<owner>/<repo>/pulls/<number>`, with its state and head. An answer
     * that is not a pull request, or whose `state` is neither `open` nor `closed`, fails with [TrackerError.Malformed],
     * never read as open; other failures are those of [GitHubClient.send].
     */
    suspend fun pull(number: Long): PullRequest {
        val url = URI("$pullsPath/$number")
        val response = client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a pull request read")
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        if (item.string("state") !in KNOWN_STATES) throw TrackerError.Malformed(url.toString())
        return read(item, created = false) ?: throw TrackerError.Malformed(url.toString())
    }

    /**
     * The number of the pull request at the web [url] (op-03), `https://<host>/<owner>/<repo>/pull/<number>`, null when
     * [url] is not a pull request of [owner]/[repo]. The host is not compared: GitHub Enterprise serves pull requests on
     * another host than its API.
     */
    fun numberOf(url: String): Long? {
        val path = runCatching { URI(url.trim()).path }.getOrNull() ?: return null
        val parts = path.trim('/').split('/')
        if (parts.size != PULL_PATH_PARTS || parts[2] != "pull") return null
        if (!parts[0].equals(owner, ignoreCase = true) || !parts[1].equals(repo, ignoreCase = true)) return null
        return parts[3].toLongOrNull()?.takeIf { it > 0 && parts[3].all(Char::isDigit) }
    }

    /**
     * The conversation of pull request [number] (op-03), the comments of the issue of the same number, oldest first,
     * never its review comments or reviews; see [GitHubComments.read]. Loop posts nothing there, so only [LoopMarker]
     * and the bot login of a GitHub App (op-07) mark a comment as Loop's. Only those updated at or after [since] when
     * given, each page asked with its `ETag` (op-16).
     */
    suspend fun conversation(
        number: Long,
        since: Instant? = null,
    ): List<ThreadComment> =
        GitHubComments.read(
            client,
            URI("${client.apiUrl}/repos/$owner/$repo/issues/$number/comments?per_page=${GitHubComments.PAGE_SIZE}"),
            client.apiUrl,
            since,
            conversations,
        ) { false }

    /** op-16: the pages of the conversations read last, with their `ETag`. Loop posts on none, so none is forgotten. */
    private val conversations = CommentCache()

    /** op-16: the host the ids of this repository's comments belong to, see [GitHubComments.origin]. */
    val origin: String get() = GitHubComments.origin(client.apiUrl)

    /**
     * Asks [logins] to review pull request [number] (op-07), `POST .../pulls/{number}/requested_reviewers`, sent once,
     * only when the client posts as a GitHub App: its pull requests are the App's bot's, so none of [logins] is their
     * author, whom GitHub refuses as a reviewer. False with no request for a token, or when [logins] hold none. A login
     * GitHub refuses, such as one with no access to the repository, fails with [TrackerError.Status].
     */
    suspend fun requestReviewers(
        number: Long,
        logins: List<String>,
    ): Boolean {
        val reviewers = logins.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        if (reviewers.isEmpty() || client.botLogin() == null) return false
        val url = URI("$pullsPath/$number/requested_reviewers")
        val body = JsonObject(mapOf("reviewers" to JsonArray(reviewers.map(::JsonPrimitive)))).toString()
        client.send("POST", url, absent = emptySet(), body = body)
        return true
    }

    /** The login of the token's account (op-03), the default approver, asked once and kept. */
    suspend fun tokenOwner(): String {
        tokenLogin?.let { return it }
        return GitHubComments.owner(client, client.apiUrl).also { tokenLogin = it }
    }

    @Volatile
    private var tokenLogin: String? = null

    /** The ref of [base] on the API, refused before any request when [base] is no branch name Loop reads. */
    private fun baseRefUrl(): URI {
        if (!GitPush.isBaseName(base)) throw TrackerError.Rejected("\"$base\" is not a branch name Loop reads. Nothing was sent")
        return URI("${client.apiUrl}/repos/$owner/$repo/git/ref/heads/${path(base)}")
    }

    /**
     * Merges the pull request [number] with [method] (`merge` or `squash`) only when its head is still [sha], GitHub's
     * sha guard (m2-26), and returns the `sha` of the commit the merge made. A [sha] that is not a full commit id fails
     * with [TrackerError.Rejected] before any request. A refusal is a [TrackerError.Status] whose message says why: a
     * 403 names the permissions the token needs, a 405 says the pull request is not mergeable, a 409 that its head
     * moved. A success without a full commit id fails with [TrackerError.Malformed]; other failures, a rate limit
     * included, are those of [GitHubClient.send].
     */
    suspend fun merge(
        number: Long,
        sha: String,
        method: String,
    ): String {
        if (!COMMIT_ID.matches(sha)) throw TrackerError.Rejected("\"$sha\" is not a full commit id. Pull request #$number was not merged")
        val url = URI("$pullsPath/$number/merge")
        val request = JsonObject(mapOf("sha" to JsonPrimitive(sha), "merge_method" to JsonPrimitive(method))).toString()
        val response =
            try {
                client.exchange("PUT", url, expected = setOf(NOT_ALLOWED, CONFLICT), body = request)
            } catch (e: TrackerError.Status) {
                if (e.status != FORBIDDEN) throw e
                throw TrackerError.Status(
                    FORBIDDEN,
                    "the token may not merge pull request #$number on $owner/$repo, it needs the contents write and the " +
                        "pull requests write permissions. GitHub said: ${e.message.orEmpty().substringAfter(": ")}",
                )
            }
        when (response.status) {
            NOT_ALLOWED ->
                throw TrackerError.Status(
                    NOT_ALLOWED,
                    "pull request #$number is not mergeable. GitHub said: ${GitHubClient.detail(response.body)}",
                )
            CONFLICT ->
                throw TrackerError.Status(
                    CONFLICT,
                    "pull request #$number was not merged, the head moved: it is no longer at $sha, so the sha guard refused the merge. " +
                        "GitHub said: ${GitHubClient.detail(response.body)}",
                )
        }
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        return item.string("sha")?.takeIf { COMMIT_ID.matches(it) } ?: throw TrackerError.Malformed(url.toString())
    }

    /**
     * Whether GitHub would merge the pull request [number] now (m2-28), `mergeable` and `mergeable_state` of
     * `GET /repos/<owner>/<repo>/pulls/<number>`: `mergeable` is null while GitHub computes it. An answer that is not a
     * pull request object fails with [TrackerError.Malformed]; other failures are those of [GitHubClient.send].
     */
    suspend fun mergeability(number: Long): Mergeability {
        val url = URI("$pullsPath/$number")
        val response = client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a pull request read")
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        val mergeable = (item["mergeable"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
        return Mergeability(mergeable, item.string("mergeable_state"))
    }

    /**
     * The Actions runs of the commit [sha] (m3-15), `GET /repos/<owner>/<repo>/actions/runs?head_sha=<sha>&per_page=100`:
     * one page with GitHub's `total_count`, so the verdict never judges a part of a longer listing. Runs are matched by
     * their head commit only, since the `pull_requests` of a run can be empty. A 403 or a 404 says the token cannot read
     * the runs and names the "Actions: read" permission. An answer that is not a runs listing, or a run without its id,
     * name, workflow, event, run number, status or web URL, fails with [TrackerError.Malformed]; other failures, a rate
     * limit included, are those of [GitHubClient.send].
     */
    suspend fun actionsRuns(sha: String): ActionsRuns {
        val url = URI("$runsPath?head_sha=${encode(sha)}&per_page=$PER_PAGE")
        val response = actionsRead(url, "list the Actions runs of $owner/$repo")
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        val runs = item["workflow_runs"] as? JsonArray ?: throw TrackerError.Malformed(url.toString())
        val total =
            (item["total_count"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw TrackerError.Malformed(url.toString())
        return ActionsRuns(
            total,
            runs.mapIndexed { index, run ->
                val obj = run as? JsonObject ?: throw TrackerError.Malformed("$url, item $index")
                readRun(obj) ?: throw TrackerError.Malformed("$url, item $index")
            },
        )
    }

    /**
     * The jobs of the Actions run [runId] (m4-07), `GET /repos/<owner>/<repo>/actions/runs/<id>/jobs?per_page=100`: one
     * page with GitHub's `total_count`, each job with the number of its steps, which the runs listing does not show. A
     * 403 or a 404 names the "Actions: read" permission, like the runs listing. An answer that is not a jobs listing, or
     * a job without its id, name, status or steps, fails with [TrackerError.Malformed]; other failures, a rate limit
     * included, are those of [GitHubClient.send].
     */
    suspend fun actionsJobs(runId: Long): ActionsJobs {
        val url = URI("$runsPath/$runId/jobs?per_page=$PER_PAGE")
        val response = actionsRead(url, "read the jobs of the Actions run $runId of $owner/$repo")
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        val jobs = item["jobs"] as? JsonArray ?: throw TrackerError.Malformed(url.toString())
        val total =
            (item["total_count"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw TrackerError.Malformed(url.toString())
        return ActionsJobs(
            total,
            jobs.mapIndexed { index, job ->
                val obj = job as? JsonObject ?: throw TrackerError.Malformed("$url, item $index")
                readJob(obj) ?: throw TrackerError.Malformed("$url, item $index")
            },
        )
    }

    /**
     * The reviews of the pull request [number] (m4-36): its current head, `head.sha` of `GET /repos/<owner>/<repo>/pulls/<n>`,
     * and its reviews, `GET .../pulls/<n>/reviews?per_page=100`, every page, following the `Link` header up to
     * [MAX_REVIEW_PAGES] pages, in GitHub's order, oldest first, so the newest reviews of a long thread are read. A 403 or
     * a 404 on any of them names the "Pull requests: read" permission. An answer that cannot be read, a pull request
     * without its head or a review without its id or state fails with [TrackerError.Malformed], too many pages or a
     * link that repeats or leaves the API with [TrackerError.Pagination]; other failures, a rate limit included, are
     * those of [GitHubClient.send].
     */
    suspend fun reviews(number: Long): PullRequestReviews {
        val pullUrl = URI("$pullsPath/$number")
        val pull =
            GitHubClient.parse(permissionRead(pullUrl, PULL_REQUESTS_READ, "read pull request #$number of $owner/$repo").body, pullUrl)
                as? JsonObject ?: throw TrackerError.Malformed(pullUrl.toString())
        val head =
            (pull["head"] as? JsonObject)?.string("sha")?.takeIf { it.isNotBlank() } ?: throw TrackerError.Malformed(pullUrl.toString())
        val reviews = mutableListOf<PullRequestReview>()
        val seen = mutableSetOf<String>()
        var url: URI? = URI("$pullsPath/$number/reviews?per_page=$PER_PAGE")
        while (url != null) {
            if (seen.size == MAX_REVIEW_PAGES) throw TrackerError.Pagination("more than $MAX_REVIEW_PAGES pages of reviews")
            if (!seen.add(url.toString())) throw TrackerError.Pagination("the next page link repeats $url")
            val response = permissionRead(url, PULL_REQUESTS_READ, "read the reviews of pull request #$number of $owner/$repo")
            val items = GitHubClient.parse(response.body, url) as? JsonArray ?: throw TrackerError.Malformed(url.toString())
            items.forEachIndexed { index, item ->
                reviews += readReview(item as? JsonObject) ?: throw TrackerError.Malformed("$url, item $index")
            }
            url = GitHubClient.nextPage(response, url, client.apiUrl)
        }
        return PullRequestReviews(head, pull.string("html_url"), reviews)
    }

    /**
     * The review comments of the pull request [number] (m4-36), `GET .../pulls/<n>/comments?sort=created&direction=desc&per_page=100`,
     * one page, newest first, so the comments of the latest reviews are read. A comment GitHub marks outdated has a
     * null `line` and keeps its `original_line`. A comment without its id, path or body is left out, so one bad item
     * does not hide the others. A 403 or a 404 names the "Pull requests: read" permission; an answer that is not a JSON
     * array fails with [TrackerError.Malformed]; other failures are those of [GitHubClient.send].
     */
    suspend fun reviewComments(number: Long): List<ReviewComment> {
        val url = URI("$pullsPath/$number/comments?sort=created&direction=desc&per_page=$PER_PAGE")
        val response = permissionRead(url, PULL_REQUESTS_READ, "read the review comments of pull request #$number of $owner/$repo")
        val items = GitHubClient.parse(response.body, url) as? JsonArray ?: throw TrackerError.Malformed(url.toString())
        return items.mapNotNull { readComment(it as? JsonObject) }
    }

    /** [item] as a review, null when its id or state is missing; a review whose author is gone is `ghost`, as GitHub shows it. */
    private fun readReview(item: JsonObject?): PullRequestReview? {
        if (item == null) return null
        return PullRequestReview(
            id = item.long("id") ?: return null,
            reviewer = (item["user"] as? JsonObject)?.string("login") ?: GHOST,
            state = item.string("state") ?: return null,
            commitId = item.string("commit_id"),
            body = item.string("body").orEmpty(),
            submittedAt = item.string("submitted_at")?.let { runCatching { Instant.parse(it) }.getOrNull() },
            association = item.string("author_association"),
        )
    }

    /** [item] as a review comment, null when its id, path or body is missing; its line is `line`, else `original_line`. */
    private fun readComment(item: JsonObject?): ReviewComment? {
        if (item == null) return null
        return ReviewComment(
            id = item.long("id") ?: return null,
            reviewId = item.long("pull_request_review_id"),
            path = item.string("path") ?: return null,
            line = item.long("line") ?: item.long("original_line"),
            body = item.string("body") ?: return null,
            association = item.string("author_association"),
        )
    }

    /** A GET of the Actions API at [url], a 403 or a 404 turned into a refusal naming "Actions: read" to [what]. */
    private suspend fun actionsRead(
        url: URI,
        what: String,
    ): GitHubResponse = permissionRead(url, ACTIONS_READ, what)

    /** A GET at [url], a 403 or a 404 turned into a refusal saying the token needs [permission] to [what]. */
    private suspend fun permissionRead(
        url: URI,
        permission: String,
        what: String,
    ): GitHubResponse =
        try {
            client.send("GET", url, absent = emptySet()) ?: error("no status is absent for a read")
        } catch (e: TrackerError.Status) {
            if (e.status != FORBIDDEN && e.status != NOT_FOUND) throw e
            throw TrackerError.Status(
                e.status,
                "the token needs the $permission permission to $what. GitHub said: ${e.message.orEmpty().substringAfter(": ")}",
            )
        }

    /**
     * [job] as an Actions job, null when a field the verdict needs is missing, its steps first. Since m4-35 each step
     * with a name keeps its name and conclusion; a step without a name is counted and not named.
     */
    private fun readJob(job: JsonObject): ActionsJob? {
        val steps = job["steps"] as? JsonArray ?: return null
        return ActionsJob(
            id = job.long("id") ?: return null,
            name = job.string("name") ?: return null,
            status = job.string("status") ?: return null,
            conclusion = job.string("conclusion"),
            steps = steps.size,
            stepList =
                steps.mapNotNull { step ->
                    val obj = step as? JsonObject ?: return@mapNotNull null
                    ActionsStep(obj.string("name") ?: return@mapNotNull null, obj.string("conclusion"))
                },
        )
    }

    /** [run] as an Actions run, null when a field the verdict or the comment needs is missing; a missing attempt is 1. */
    private fun readRun(run: JsonObject): ActionsRun? =
        ActionsRun(
            id = run.long("id") ?: return null,
            name = run.string("name") ?: return null,
            workflowId = run.long("workflow_id") ?: return null,
            event = run.string("event") ?: return null,
            runNumber = run.long("run_number") ?: return null,
            runAttempt = run.long("run_attempt") ?: 1,
            status = run.string("status") ?: return null,
            conclusion = run.string("conclusion"),
            url = run.string("html_url") ?: return null,
        )

    private fun checkBody(body: String) {
        val chars = body.codePointCount(0, body.length)
        if (chars > MAX_BODY_CHARS) {
            throw TrackerError.Rejected(
                "The pull request body has $chars characters, over GitHub's limit of $MAX_BODY_CHARS. Nothing was sent, shorten it",
            )
        }
    }

    private fun readResponse(
        response: GitHubResponse,
        url: URI,
        created: Boolean,
    ): PullRequest {
        val item = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed(url.toString())
        return read(item, created) ?: throw TrackerError.Malformed(url.toString())
    }

    /** [item] as a pull request, null when it has no positive number or no web URL. */
    private fun read(
        item: JsonObject,
        created: Boolean,
    ): PullRequest? {
        val number = item.number() ?: return null
        val htmlUrl = item.string("html_url")?.takeIf { it.isNotBlank() } ?: return null
        val state =
            when {
                item.string("merged_at") != null -> PullRequestState.Merged
                item.string("state") == "closed" -> PullRequestState.Closed
                else -> PullRequestState.Open
            }
        val headSha = (item["head"] as? JsonObject)?.string("sha")
        return PullRequest(number, htmlUrl, created, state, headSha)
    }

    override fun toString(): String = "GitHubPullRequests(repo=$owner/$repo, base=$base)"

    companion object {
        /** GitHub refuses a pull request body longer than this many characters. */
        const val MAX_BODY_CHARS: Int = 65_536

        private const val UNPROCESSABLE = 422

        private const val FORBIDDEN = 403

        private const val NOT_FOUND = 404

        private const val NOT_ALLOWED = 405

        /** The permission the Actions reads need, named by a 403 or a 404 on them. */
        private const val ACTIONS_READ = "Actions: read"

        /** The permission the reviews read needs (m4-36), named by a 403 or a 404 on it. */
        const val PULL_REQUESTS_READ: String = "Pull requests: read"

        /** The most pages of reviews one read follows (m4-36), 1000 reviews at 100 a page. */
        const val MAX_REVIEW_PAGES: Int = 10

        /** The login GitHub shows for an author whose account is gone. */
        private const val GHOST = "ghost"

        private const val CONFLICT = 409

        private val COMMIT_ID = Regex("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")

        /** The most GitHub answers in one page: a branch has far fewer pull requests, a commit far fewer runs. */
        private const val PER_PAGE = 100

        private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

        /** A branch name in a URL path, each of its parts encoded. */
        private fun path(branch: String): String = branch.split('/').joinToString("/") { encode(it) }

        /** The prefix of the release branches the remote part of the audit reads (m5-29). */
        private const val RELEASE_PREFIX = "release/"

        /** The `state` values of a pull request on GitHub, a merged one is `closed` with `merged_at`. */
        private val KNOWN_STATES = setOf("open", "closed")

        /** The parts of a pull request path: owner, repository, `pull`, number. */
        private const val PULL_PATH_PARTS = 4

        /** The `ref` of the [side] (`head` or `base`) of a pull request. */
        private fun JsonObject.ref(side: String): String? = (this[side] as? JsonObject)?.string("ref")

        /** What GitHub's 422 says, in `message` or an `errors[].message`, when the head already has a pull request. */
        private const val ALREADY_EXISTS = "pull request already exists"

        private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

        private fun JsonObject.number(): Long? = (this["number"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it > 0 }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
