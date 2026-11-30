package com.manjugroups.m_connect.telecaller.core

/**
 * Every way a telecaller-core request can fail, typed so screens can react
 * without parsing strings:
 *
 * - [SessionInvalid]: the MMS session itself was rejected (exchange or
 *   bootstrap 401). The app-wide session invalidation has already been told;
 *   screens only need to stop.
 * - [NoTelecallerAccess]: the staff member is signed in but may not use
 *   Telecaller (403: no access, or an impersonated session). NOT a sign-out.
 * - [NotConfigured]: the server has telecaller-core switched off (503).
 * - [Unauthorized]: core rejected a freshly exchanged token as well.
 * - [Core]: core answered with an error envelope; [Core.message] is already
 *   the plain-language text to show.
 * - [Transient]: network trouble, a non-200 reply or a body we could not read.
 *   Retrying later may work.
 */
sealed class TelecallerCoreException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    class SessionInvalid :
        TelecallerCoreException("Your session has expired. Please sign in again.")

    class NoTelecallerAccess(val reason: String?) :
        TelecallerCoreException(reason?.takeIf { it.isNotBlank() } ?: "You do not have Telecaller access.")

    class NotConfigured :
        TelecallerCoreException("Telecaller is not available right now.")

    class Unauthorized :
        TelecallerCoreException("Telecaller could not verify your sign-in. Please try again.")

    class Core(val coreMessage: String) :
        TelecallerCoreException(friendlyCoreMessage(coreMessage))

    class Transient(
        detail: String,
        val httpStatus: Int? = null,
        cause: Throwable? = null,
    ) : TelecallerCoreException(detail, cause)
}

private val WORK_ITEM_CLOSED = Regex("^Work item is no longer active\\b")

/**
 * Plain-language versions of core's error messages (port of the web's
 * lib/telecaller-core/messages.ts). Messages without a mapping pass through
 * unchanged.
 */
fun friendlyCoreMessage(message: String): String = when {
    WORK_ITEM_CLOSED.containsMatchIn(message) ->
        "This customer's task was already closed by an outcome saved earlier, so this save was not applied. Refresh My Work to see what was saved."
    else -> message
}
