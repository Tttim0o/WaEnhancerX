// Test-build stand-in for the private licensing module's issue reporting and Telegram login.
// Nothing is sent anywhere: login never completes and reports go out through the Telegram
// fallback text the screen already offers. Never merge into main.
package com.waenhancer.licensing.report

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File

enum class IssueKind(private val prefix: String) {
    BUG("[Bug]"), ERROR("[Error]"), MALFUNCTION("[Malfunction]"), FEATURE("[Feature]");

    fun prefixedTitle(title: String): String = "$prefix $title"
}

data class ReportHook(
    val name: String,
    val className: String,
    val category: String,
    val status: String,
    val error: String?,
)

data class ReportTarget(
    val packageName: String,
    val appName: String,
    val versionName: String,
    val runtimeStatus: String,
    val bridgeStatus: String,
    val injectionEvidence: String,
    val scopeState: String,
    val initializationError: String?,
    val hooks: List<ReportHook>,
)

object ReportLogin {
    data class Login(val label: String)

    data class Issue(
        val id: Long,
        val title: String,
        val status: String,
        val createdAt: String,
        val closedAt: String?,
        val issueUrl: String?,
    )

    sealed interface IssuesResult {
        data class Loaded(val issues: List<Issue>) : IssuesResult
        object Failed : IssuesResult
        object SessionExpired : IssuesResult
    }

    fun login(context: Context): Login? = null
    fun isLoggedIn(context: Context): Boolean = false
    fun currentUser(context: Context): String? = null
    fun newToken(): String = java.util.UUID.randomUUID().toString()
    fun loginIntent(token: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/"))
    fun addDeviceSlotIntent(): Intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/"))
    fun loadMyIssues(context: Context): IssuesResult = IssuesResult.Failed
    fun logout(context: Context) {}
    fun clear(context: Context) {}
}

object TelegramLoginFlow {
    sealed interface Outcome {
        data class LoggedIn(val label: String) : Outcome
        data class LicenseConflict(val licenseUsername: String) : Outcome
        object TimedOut : Outcome
    }

    suspend fun await(context: Context, token: String): Outcome = Outcome.TimedOut
}

object ReportSubmission {
    class Request(
        val kind: IssueKind,
        val title: String,
        val description: String,
        val details: List<Pair<String, String>>,
        val targets: List<ReportTarget>,
        val settingsSections: List<Pair<String, String>>,
        val journalFile: () -> File?,
    )

    sealed interface Progress {
        data class Preparing(val appName: String, val index: Int, val count: Int, val fraction: Float) : Progress
        data class Submitting(val fraction: Float?) : Progress
    }

    sealed interface Outcome {
        object Sent : Outcome
        data class RateLimited(val retryAfterSeconds: Long = 0) : Outcome
        data class Rejected(val message: String) : Outcome
        object Unconfirmed : Outcome
        data class LogsUnavailable(val appName: String) : Outcome
        data class NoSession(val fallbackMessage: String) : Outcome
        data class SessionExpired(val fallbackMessage: String) : Outcome
    }

    /** No reporting service in test builds: the screen falls back to its Telegram hand-off. */
    suspend fun submit(context: Context, request: Request, onProgress: (Progress) -> Unit): Outcome =
        Outcome.NoSession(buildString {
            append("[").append(request.kind.name).append("] ").append(request.title).append("\n\n")
            append(request.description)
            for ((k, v) in request.details) append("\n").append(k).append(": ").append(v)
        })
}
