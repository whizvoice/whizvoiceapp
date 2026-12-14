package com.example.whiz.tools

/**
 * Where the current draft lives: the app it was made in and, when it could be read, the title of
 * the chat that was on screen. Kept on the phone so a later send or redraft goes back there even
 * if the user has tapped into Whiz in between.
 */
data class DraftRecord(val packageName: String, val appLabel: String, val chatTitle: String?)

/** Which app a generic draft should go to. See [DraftTarget.chooseDraftTarget]. */
sealed interface DraftTargetDecision {
    /** The model named an app: open it, then draft in the chat it shows. */
    data class NamedApp(val appName: String) : DraftTargetDecision

    /** A redraft of the current draft: bring its app back and check it shows the same chat. */
    data class DraftedApp(val record: DraftRecord) : DraftTargetDecision

    /** Draft in the app that is already in front. */
    data class ForegroundApp(val packageName: String) : DraftTargetDecision

    data class Fail(val error: String) : DraftTargetDecision
}

/**
 * Pure decisions for the generic draft and send tools. No Android types, so they are unit tested
 * directly; [ScreenAgentTools] does the app switching and screen reading around them.
 */
object DraftTarget {

    const val ERROR_WHIZ_IN_FRONT =
        "Whiz is in front, so there is no app to draft in. Open the app and go to the chat first, " +
            "or pass app with the app's name so it can be opened."

    const val ERROR_NOTHING_TO_SEND_IN =
        "Whiz is in front and there is no draft to send. Draft the message first."

    const val ERROR_NO_FOREGROUND_APP =
        "Could not tell which app is in front. Pass app with the app's name so it can be opened."

    /** Longest on-screen text still treated as a chat title; anything longer is body text. */
    private const val MAX_TITLE_LENGTH = 80

    enum class ChatCheck { MATCH, MISMATCH, UNVERIFIED }

    /** A piece of on-screen text and where it sits, in screen pixels. */
    data class TopBarText(val text: String, val top: Int, val left: Int, val bottom: Int)

    /**
     * First match wins:
     * 1. a redraft ([previousText] given and a [record] exists) goes to the record's app, whatever
     *    is in front, unless the model named a different app. [previousText] is what separates
     *    updating the current draft from starting a new message, so an old abandoned draft never
     *    captures a new one. Naming the app the draft is already in is still a redraft, so it
     *    still gets the same-chat check;
     * 2. an app the model named;
     * 3. the app in front, unless it is Whiz;
     * 4. otherwise fail: nothing to draft in.
     */
    fun chooseDraftTarget(
        namedApp: String?,
        previousText: String?,
        record: DraftRecord?,
        foregroundPackage: String?,
        selfPackage: String,
    ): DraftTargetDecision {
        val named = namedApp?.trim().orEmpty()
        val isRedraft = !previousText.isNullOrEmpty() && record != null
        if (isRedraft && record != null && (named.isEmpty() || namesApp(named, record))) {
            return DraftTargetDecision.DraftedApp(record)
        }
        if (named.isNotEmpty()) return DraftTargetDecision.NamedApp(named)
        if (foregroundPackage.isNullOrEmpty()) return DraftTargetDecision.Fail(ERROR_NO_FOREGROUND_APP)
        if (foregroundPackage != selfPackage) return DraftTargetDecision.ForegroundApp(foregroundPackage)
        return DraftTargetDecision.Fail(ERROR_WHIZ_IN_FRONT)
    }

    /** Does [named] (as the model wrote it) mean the app [record] is in? */
    private fun namesApp(named: String, record: DraftRecord): Boolean =
        named.equals(record.appLabel, ignoreCase = true) || named.equals(record.packageName, ignoreCase = true)

    /**
     * The package a generic send goes to: the draft's own app when there is a record, else the app
     * in front. Null when that would be Whiz or nothing.
     */
    fun chooseSendPackage(record: DraftRecord?, foregroundPackage: String?, selfPackage: String): String? {
        if (record != null) return record.packageName
        return foregroundPackage?.takeIf { it.isNotEmpty() && it != selfPackage }
    }

    /**
     * Is the chat on screen the one the draft was made in? Without a drafted title there is nothing
     * to compare ([ChatCheck.UNVERIFIED]). A drafted title with no title readable now is a
     * mismatch: the app came back on some other screen.
     */
    fun checkSameChat(draftedTitle: String?, onScreenTitle: String?): ChatCheck {
        val drafted = normalizeTitle(draftedTitle) ?: return ChatCheck.UNVERIFIED
        val onScreen = normalizeTitle(onScreenTitle) ?: return ChatCheck.MISMATCH
        return if (drafted == onScreen) ChatCheck.MATCH else ChatCheck.MISMATCH
    }

    private fun normalizeTitle(title: String?): String? =
        title?.trim()?.replace(Regex("\\s+"), " ")?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * Best guess at the chat title: the topmost (then leftmost) text lying wholly in the top sixth
     * of the app's window. Android exposes no "conversation title" field, so this is inferred.
     */
    fun pickTopBarTitle(candidates: List<TopBarText>, windowTop: Int, windowHeight: Int): String? {
        val bandBottom = windowTop + windowHeight / 6
        return candidates
            .filter { it.text.isNotBlank() && it.text.trim().length <= MAX_TITLE_LENGTH }
            .filter { it.top >= windowTop && it.bottom <= bandBottom }
            .minWithOrNull(compareBy({ it.top }, { it.left }))
            ?.text?.trim()
    }

    fun chatMismatchError(appLabel: String, draftedTitle: String, onScreenTitle: String?): String {
        val showing = if (onScreenTitle.isNullOrBlank()) {
            "but $appLabel is not showing that chat"
        } else {
            "but $appLabel is now showing \"$onScreenTitle\""
        }
        return "The draft was made in the chat \"$draftedTitle\" in $appLabel, $showing. " +
            "Nothing was typed or sent. Go back to \"$draftedTitle\" and try again."
    }
}
