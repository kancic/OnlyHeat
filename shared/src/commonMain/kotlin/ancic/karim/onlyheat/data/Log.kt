package ancic.karim.onlyheat.data

import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.sentry.kotlin.multiplatform.Sentry


/**
 * Timber-style app log. Every level prints (logcat tag System.out, the Xcode console, the desktop terminal);
 * [i], [w] and [e] also go to Sentry Logs, and [e] reports its exception as a Sentry issue.
 * Use [w] for failures the app expects and recovers from (offline, a device not answering), [e] for real errors.
 */
object Log {
    /** Console only: noisy or sensitive lines, such as HTTP traffic. */
    fun d(msg: String) = print(msg, null)

    fun i(msg: String) {
        print(msg, null)
        Sentry.logger.info(template(msg, null))
    }

    fun w(msg: String, e: Throwable? = null) {
        print(msg, e)
        Sentry.logger.warn(template(msg, e))
    }

    fun e(msg: String, e: Throwable? = null) {
        print(msg, e)
        Sentry.logger.error(template(msg, e))
        e?.let(Sentry::captureException)
    }

    private fun print(msg: String, e: Throwable?) =
        println("OnlyHeat: $msg" + (e?.let { "\n" + it.stackTraceToString() } ?: ""))

    // Only the exception's class: its text can carry URLs, LAN hosts or reply bodies, which stay on the console.
    // Sentry treats the message as a template (%s), so a literal % must be doubled.
    private fun template(msg: String, e: Throwable?) = (e?.let { "$msg: ${it::class.simpleName}" } ?: msg).replace("%", "%%")
}

/**
 * Full HTTP logging (headers and bodies, so the auth key, PIN and cookies too). Debug builds only:
 * the Android app turns it on when debuggable; set it before the first screen is shown.
 */
var verboseHttpLogs = false

/** Method, URL and status always; headers and bodies only with [verboseHttpLogs]. Console only, never Sentry. */
internal fun HttpClientConfig<*>.logHttp() = install(Logging) {
    level = if (verboseHttpLogs) LogLevel.ALL else LogLevel.INFO
    logger = object : Logger {
        override fun log(message: String) = Log.d("HTTP $message")
    }
}

/** [runCatching] that lets coroutine cancellation through instead of swallowing it. */
// Not inline: the app module targets an older JVM than :shared and can't inline from it.
suspend fun <T> attempt(block: suspend () -> T): Result<T> =
    runCatching { block() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
