package campuslife.android.github

import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Sends nothing more while GitHub wants no more: after an answer that says so, every request of that kind is refused here until
 * the time it named has passed by [elapsed], in ms, which no change of the phone's clock moves. GitHub counts its API and its
 * sign-in, and requests with and without a token, apart.
 */
class Unhurried(private val http: GitHubHttp, private val elapsed: () -> Long) : GitHubHttp {
    private val until = ConcurrentHashMap<Pair<String, Boolean>, Long>()

    override fun send(ask: Ask): Answer {
        val kind = ask.url.host to (ask.token != null)
        val left = (until[kind] ?: Long.MIN_VALUE).let { if (it > elapsed()) it - elapsed() else 0 }
        if (left > 0) throw GitHubTrouble.Limited((left + 999) / 1000)
        val answer = http.send(ask)
        val seconds = limitOf(answer) ?: return answer
        until[kind] = elapsed() + seconds * 1000
        throw GitHubTrouble.Limited(seconds)
    }

    /** How long GitHub wants no request, by its own clock; null when [answer] is no limit. */
    private fun limitOf(answer: Answer): Long? {
        if (answer.status != 403 && answer.status != 429) return null
        val told = answer.header("retry-after")?.toLongOrNull()
            ?: if (answer.header("x-ratelimit-remaining") == "0") untilReset(answer) ?: A_MINUTE else null
        val seconds = told ?: A_MINUTE.takeIf { answer.status == 429 || "rate limit" in answer.body.decodeToString().lowercase() }
        return seconds?.coerceIn(1, A_DAY)
    }

    private fun untilReset(answer: Answer): Long? {
        val reset = answer.header("x-ratelimit-reset")?.toLongOrNull() ?: return null
        val date = answer.header("date") ?: return null
        return try {
            reset - ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
        } catch (_: DateTimeException) {
            null
        }
    }

    private companion object {
        /** What GitHub's documentation asks for where an answer names no time. */
        const val A_MINUTE = 60L
        const val A_DAY = 24 * 60 * 60L
    }
}

/** This answer when GitHub did what was asked, and otherwise the [GitHubTrouble] it is. */
fun Answer.done(): Answer = when (status) {
    in 200..299 -> this
    401 -> throw GitHubTrouble.Ended()
    404 -> throw GitHubTrouble.Missing()
    422 -> throw invalid()
    in 400..499 -> throw GitHubTrouble.Forbidden(status)
    in 500..599 -> throw GitHubTrouble.Down(status)
    else -> throw GitHubTrouble.Strange("GitHub answered $status")
}

private fun Answer.invalid(): GitHubTrouble {
    val errors = try {
        (json().members()["errors"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    } catch (_: GitHubTrouble) {
        emptyList()
    }
    val first = errors.firstOrNull()
    val exists = errors.any { it.textOrNull("code") == "already_exists" || it.textOrNull("message").orEmpty().contains("already exists") }
    return GitHubTrouble.Invalid(first?.textOrNull("field"), exists)
}

/** The answer's JSON. What does not parse is told of without its text. */
fun Answer.json(): JsonElement = try {
    Json.parseToJsonElement(body.decodeToString())
} catch (_: SerializationException) {
    throw GitHubTrouble.Strange("an answer that is no JSON")
}

fun JsonElement.members(): JsonObject = this as? JsonObject ?: throw GitHubTrouble.Strange("no object where there should be one")

fun JsonObject.list(name: String): List<JsonObject> = (this[name] as? JsonArray ?: throw missing(name)).map { it.members() }

fun JsonObject.text(name: String): String = textOrNull(name) ?: throw missing(name)

fun JsonObject.textOrNull(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonObject.number(name: String): Long = numberOrNull(name) ?: throw missing(name)

fun JsonObject.numberOrNull(name: String): Long? = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()

fun JsonObject.flag(name: String): Boolean = flagOrNull(name) ?: throw missing(name)

fun JsonObject.flagOrNull(name: String): Boolean? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content?.toBooleanStrictOrNull()

private fun missing(name: String) = GitHubTrouble.Strange("an answer with no \"$name\" as documented")
