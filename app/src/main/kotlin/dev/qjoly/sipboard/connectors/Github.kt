package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [reviews] and [pulls] are GitHub search queries. [repos] (`owner/name`) get their default branch's CI;
 * empty means your most recently pushed repositories. [notificationsToken] is a classic token with the
 * `notifications` scope: fine-grained tokens cannot read notifications. [notificationsIgnore] drops the
 * notifications of these repositories: `owner/name`, a bare name, or `owner/` for all of an owner's.
 */
@Serializable
data class GithubConfig(
    val token: String,
    val notificationsToken: String? = null,
    val notificationsIgnore: List<String> = emptyList(),
    val url: String = "https://api.github.com/graphql",
    val repos: List<String> = emptyList(),
    val max: Int = 5,
    val refresh: Int = 120,
    val reviews: String = "is:open is:pr user-review-requested:@me archived:false sort:updated-desc",
    val pulls: String = "is:open is:pr author:@me archived:false draft:false sort:updated-desc",
)

private const val TAG = "Github"

// PRs read per search: more than shown, so that unreadable ones still leave enough to count and list.
private const val SEARCH = 30

/**
 * Publishes `reviews`, `pulls` and `ci`, read in one GraphQL query, and from the REST API `notifications` (unread)
 * and `mentions` (those that mention or assign you).
 */
class Github(private val config: GithubConfig, http: OkHttpClient) : Connector {
    private val http = http.newBuilder().readTimeout(30, TimeUnit.SECONDS).build()
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val max = config.max.coerceIn(1, 20)
    @Volatile private var healthy = false
    private var inbox: Pair<String, String>? = null // Last-Modified and body of the last notifications read

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "GitHub", "github"))
        exec.scheduleWithFixedDelay(::refresh, 0, config.refresh.coerceAtLeast(60).toLong(), TimeUnit.SECONDS)
    }

    override fun stop() {
        exec.shutdownNow()
        PanelState.unlink(SOURCE_ID)
    }

    private fun query(): String {
        fun q(s: String) = JsonPrimitive(s).toString()
        val repos = if (config.repos.isEmpty()) {
            "viewer { repositories(first: $max, orderBy: {field: PUSHED_AT, direction: DESC}, ownerAffiliations: [OWNER], " +
                "isFork: false, isArchived: false) { nodes { ...Repo } } }"
        } else {
            config.repos.mapIndexedNotNull { i, r ->
                val (owner, name) = r.split('/', limit = 2).takeIf { it.size == 2 } ?: return@mapIndexedNotNull null
                "r$i: repository(owner: ${q(owner)}, name: ${q(name)}) { ...Repo }"
            }.joinToString("\n")
        }
        return """
            query {
              $repos
              reviews: search(query: ${q(config.reviews)}, type: ISSUE, first: $SEARCH) { issueCount nodes { ...PR } }
              pulls: search(query: ${q(config.pulls)}, type: ISSUE, first: $SEARCH) { issueCount nodes { ...PR } }
            }
            fragment PR on PullRequest {
              number title isDraft reviewDecision updatedAt
              repository { name }
              author { login }
              commits(last: 1) { nodes { commit { statusCheckRollup { state } } } }
            }
            fragment Repo on Repository {
              name
              defaultBranchRef { name target { ... on Commit { messageHeadline committedDate statusCheckRollup { state } } } }
            }
        """.trimIndent()
    }

    private fun refresh() {
        try {
            val body = buildJsonObject { put("query", query()) }.toString().toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(config.url).header("Authorization", "Bearer ${config.token}").post(body).build()
            val text = http.newCall(request).execute().use { res ->
                if (res.code == 401) {
                    setHealthy(false)
                    status("GitHub refused the token")
                    return
                }
                if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
                res.body.string()
            }
            val reply = PanelJson.parseToJsonElement(text) as JsonObject
            // A missing repository comes back as an error next to the rest of the data.
            (reply["errors"] as? JsonArray)?.let { Log.w(TAG, "GraphQL errors: $it") }
            val data = reply.obj("data") ?: throw IOException("No data in the reply")
            setHealthy(true)
            data.obj("reviews")?.let { PanelState.setState(SOURCE_ID, "reviews", reviewsJson(it)) }
            data.obj("pulls")?.let { PanelState.setState(SOURCE_ID, "pulls", pullsJson(it)) }
            val repos = data.obj("viewer")?.obj("repositories")?.arr("nodes")
                ?: data.entries.filter { it.key.matches(Regex("r\\d+")) }.sortedBy { it.key.drop(1).toInt() }.map { it.value }
            PanelState.setState(SOURCE_ID, "ci", ciJson(repos.mapNotNull { it as? JsonObject }))
        } catch (e: Exception) {
            Log.w(TAG, "Refresh failed", e)
            setHealthy(false)
            status("Cannot read GitHub: ${e.message ?: e.javaClass.simpleName}")
        }
        notifications()
    }

    private fun notifications() {
        val token = config.notificationsToken ?: return
        try {
            val request = Request.Builder()
                .url("${config.url.removeSuffix("/graphql")}/notifications?per_page=50")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                // GitHub answers 304 when nothing changed, and that does not count against the rate limit.
                .apply { inbox?.let { header("If-Modified-Since", it.first) } }
                .build()
            val text = http.newCall(request).execute().use { res ->
                when {
                    res.code == 304 -> inbox?.second
                    res.code == 401 || res.code == 403 -> {
                        PanelState.setState(SOURCE_ID, "notifications", JsonPrimitive("notificationsToken must be a classic token with the notifications scope"))
                        return
                    }
                    !res.isSuccessful -> throw IOException("HTTP ${res.code}")
                    else -> res.body.string().also { body -> res.header("Last-Modified")?.let { inbox = it to body } }
                }
            } ?: return
            val threads = PanelJson.parseToJsonElement(text) as JsonArray
            val kept = threads.mapNotNull { it as? JsonObject }.filterNot { ignored(it.obj("repository")?.str("full_name")) }
            PanelState.setState(SOURCE_ID, "notifications", notificationsJson(kept, full = threads.size >= 50))
            val direct = kept.filter { it.str("reason") in DIRECT }
            PanelState.setState(SOURCE_ID, "mentions", buildJsonObject {
                put("value", direct.size)
                put("label", if (direct.isEmpty()) "Nothing for you" else "Mentioning you")
                put("items", JsonArray(direct.take(max).map(::notificationItem)))
            })
        } catch (e: Exception) {
            Log.w(TAG, "Notifications refresh failed", e)
        }
    }

    private fun ignored(repo: String?): Boolean {
        repo ?: return false
        return config.notificationsIgnore.any { p ->
            when {
                p.endsWith("/") || p.endsWith("/*") -> repo.startsWith(p.trimEnd('*'), ignoreCase = true)
                '/' in p -> repo.equals(p, ignoreCase = true)
                else -> repo.substringAfter('/').equals(p, ignoreCase = true)
            }
        }
    }

    /** [full]: the page of 50 read was full, so the count is a floor. */
    private fun notificationsJson(kept: List<JsonObject>, full: Boolean) = buildJsonObject {
        if (full) put("value", "${kept.size}+") else put("value", kept.size)
        put("label", if (kept.isEmpty()) "Inbox zero" else "Unread notifications")
        put("items", JsonArray(kept.take(max).map(::notificationItem)))
    }

    private fun notificationItem(n: JsonObject) = buildJsonObject {
        val reason = n.str("reason")
        val subject = n.obj("subject")
        val kind = when (subject?.str("type")) {
            "PullRequest" -> "PR"
            "CheckSuite" -> "CI"
            null -> null
            else -> subject.str("type")
        }
        put("id", n.str("id"))
        put("title", subject?.str("title") ?: "Notification")
        put("subtitle", listOfNotNull(n.obj("repository")?.str("full_name"), kind).joinToString(" · "))
        n.str("updated_at")?.let(::ago)?.let { put("detail", it) }
        put("status", REASONS[reason] ?: reason ?: "")
        if (reason in ASKS_YOU) put("needsYou", true)
    }

    private fun reviewsJson(search: JsonObject) = buildJsonObject {
        val (count, prs) = visible(search)
        put("value", count)
        put("label", if (count == 0) "Nothing to review" else "Waiting for your review")
        put("items", JsonArray(prs.take(max).map { pr -> pullItem(pr, listOfNotNull(pr.obj("author")?.str("login"))) }))
    }

    /**
     * The search counts PRs the token cannot read (another owner, an enterprise policy) and returns them as null:
     * then only the readable ones are counted.
     */
    private fun visible(search: JsonObject): Pair<Int, List<JsonObject>> {
        val nodes = search.arr("nodes")
        val prs = nodes.mapNotNull { it as? JsonObject }
        val total = search["issueCount"]?.let { (it as? JsonPrimitive)?.intOrNull } ?: prs.size
        return (if (prs.size < nodes.size) prs.size else total) to prs
    }

    /** Your PRs: the ones failing CI or sent back go first, flagged. */
    private fun pullsJson(search: JsonObject) = buildJsonObject {
        val (count, prs) = visible(search)
        val items = prs.take(max).map { pr ->
            val review = when (pr.str("reviewDecision")) {
                "APPROVED" -> "approved"
                "CHANGES_REQUESTED" -> "changes requested"
                else -> null
            }
            val stuck = ci(rollup(pr)) == "Failing" || review == "changes requested"
            pullItem(pr, listOfNotNull(review), stuck)
        }
        put("value", count)
        put("label", "Open pull requests")
        put("items", JsonArray(items))
    }

    private fun pullItem(pr: JsonObject, extra: List<String>, needsYou: Boolean = false) = buildJsonObject {
        val repo = pr.obj("repository")?.str("name").orEmpty()
        put("id", "$repo#${pr.str("number")}")
        put("title", pr.str("title") ?: "Pull request")
        put("subtitle", (listOf("$repo #${pr.str("number")}") + extra).joinToString(" · "))
        pr.str("updatedAt")?.let(::ago)?.let { put("detail", it) }
        put("status", if (pr.str("isDraft") == "true") "Draft" else ci(rollup(pr)))
        if (needsYou) put("needsYou", true)
    }

    private fun ciJson(repos: List<JsonObject>) = buildJsonObject {
        val items = repos.map { r ->
            val branch = r.obj("defaultBranchRef")
            val commit = branch?.obj("target")
            val state = ci(commit?.obj("statusCheckRollup")?.str("state"))
            buildJsonObject {
                put("id", r.str("name"))
                put("title", r.str("name") ?: "Repository")
                put("subtitle", listOfNotNull(branch?.str("name"), commit?.str("messageHeadline")).joinToString(" · "))
                commit?.str("committedDate")?.let(::ago)?.let { put("detail", it) }
                put("status", state)
                if (state == "Failing") put("needsYou", true)
            }
        }
        // No count and no label, so the card keeps its title; a failing branch is flagged and pinned on top.
        put("items", JsonArray(items))
    }

    private fun rollup(pr: JsonObject) =
        (pr.obj("commits")?.arr("nodes")?.firstOrNull() as? JsonObject)?.obj("commit")?.obj("statusCheckRollup")?.str("state")

    private fun ci(state: String?) = when (state) {
        "SUCCESS" -> "Passing"
        "FAILURE", "ERROR" -> "Failing"
        "PENDING", "EXPECTED" -> "Pending"
        else -> "No checks"
    }

    private fun ago(iso: String): String? {
        val t = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return null
        val m = ((System.currentTimeMillis() - t) / 60_000).coerceAtLeast(0)
        return when {
            m < 60 -> "$m min ago"
            m < 1440 -> "${m / 60} h ago"
            else -> "${m / 1440} d ago"
        }
    }

    private fun setHealthy(ok: Boolean) {
        if (ok == healthy) return
        healthy = ok
        if (ok) {
            PanelState.link(SourceInfo(SOURCE_ID, "GitHub", "github"))
            PanelState.setState(SOURCE_ID, "status", null)
        } else {
            PanelState.unlink(SOURCE_ID)
        }
    }

    private fun status(text: String) = PanelState.setState(SOURCE_ID, "status", JsonPrimitive(text))

    companion object {
        const val SOURCE_ID = "github"
        private val REASONS = mapOf(
            "review_requested" to "Review", "mention" to "Mention", "team_mention" to "Team mention", "assign" to "Assigned",
            "author" to "Yours", "comment" to "Comment", "ci_activity" to "CI", "state_change" to "State", "subscribed" to "Watching",
            "manual" to "Subscribed", "security_alert" to "Security", "invitation" to "Invite", "approval_requested" to "Approval",
        )
        // Review requests are left unflagged: they are most of a busy inbox, and `reviews` already lists them.
        private val ASKS_YOU = setOf("mention", "assign", "approval_requested", "security_alert")
        private val DIRECT = setOf("mention", "assign")
    }
}

private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.arr(k: String): List<JsonElement> = (this[k] as? JsonArray).orEmpty()
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
