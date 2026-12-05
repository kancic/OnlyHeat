package ancic.karim.onlyheat

import io.sentry.kotlin.multiplatform.Sentry

/**
 * Sends crashes, errors, traces and logs to Sentry. Call once, first thing at app start.
 * [release] is only needed on desktop; the Android and iOS SDKs read it from the app's package or bundle.
 */
fun initSentry(debug: Boolean, release: String? = null) {
    if (Sentry.isEnabled()) return // iOS recreates its view controller
    Sentry.init { options ->
        // A DSN only lets apps send events, so it's safe in a public repo.
        options.dsn = "https://55e1451e339a16510c4d69c63ed954e9@o4512549915197440.ingest.de.sentry.io/4512549929484368"
        options.environment = if (debug) "debug" else "production"
        release?.let { options.release = it }
        options.tracesSampleRate = if (debug) 1.0 else 0.1
        options.logs.enabled = true
    }
}
