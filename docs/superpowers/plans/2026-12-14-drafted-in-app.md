# Draft Remembers Its App (`drafted_in_app`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A draft records the app and chat it was made in, reports it as `drafted_in_app`, and generic send and redraft go back to that app and chat even when Whiz is in front.

**Architecture:** The phone keeps a `DraftRecord` (package, label, chat title) next to the draft text. Pure functions in a new `DraftTarget.kt` decide which app a generic draft or send targets and whether the chat on screen is still the drafted one; `ScreenAgentTools` does the app switching and screen reading around them. The server only forwards an optional app name and updates tool descriptions.

**Tech Stack:** Kotlin (Android accessibility service, JUnit4 unit tests), Python (FastAPI server, pytest).

**Spec:** `whizvoiceapp/docs/superpowers/specs/2026-12-14-drafted-in-app-design.md`

Paths are relative to `/Users/ruthgracewong/whiz`. `SAT` below means
`whizvoiceapp/app/src/main/java/com/example/whiz/tools/ScreenAgentTools.kt`. That file has
uncommitted edits and its line numbers move, so this plan names functions, not lines.

## Global Constraints

- WhatsApp and SMS draft and send flows are not changed. Their only difference afterwards is that
  draft results carry `drafted_in_app`.
- "Whiz" means `context.packageName` (debug and production packages differ); never hard-code it.
- All code edits go through the Edit tool. No git operations; commit groupings are listed at the
  end for the user.
- Waits poll a condition (`waitForCondition` / `waitForScreen`) with a ceiling; no fixed `delay`
  loops for the new app-switch and title waits.
- Do not edit `raw_training_data.jsonl`, `train_tool_router.py` or `extract_training_data.py`.
- Result field names, exactly: `drafted_in_app` (`{"package", "label"}`), `chat_title`,
  `chat_verified`.

## Platform constraints vs our choices

- **Platform constraint:** Android has no accessibility field for "the conversation this screen
  shows". Any chat check has to be inferred from on-screen text.
- **Our choice:** infer it from the first text in the top sixth of the app's window. Rejected:
  per-app resource ids (needs code per app, the opposite of the generic path).
- **Platform constraint:** an app can only be brought forward through its launch intent, which
  resumes the app's existing task where it was; apps are free to reset to their home screen.
- **Our choice:** therefore check the chat after bringing an app forward, and refuse on mismatch
  rather than send.
- **Our choice:** `previous_text` marks a redraft. Rejected: a time limit on the record (an
  arbitrary cutoff that still guesses).

## Review Focus

- A WhatsApp draft made after a Signal draft, then `agent_send_message` with no `app`: the Signal
  record must not survive and receive the WhatsApp text. (Task 2: every draft replaces the record.)
- `app` names Whiz itself ("whiz", "whiz voice"): must fail like "Whiz in front", not draft into
  Whiz's input. (Task 2.)
- Drafted chat title known, but after returning to the app no title can be read (app reset to a
  list or splash): treat as mismatch, do not send. (Task 1 test.)
- Titles that differ only in case or spacing ("Alice  Smith" vs "alice smith"): same chat.
  (Task 1 test.)
- `app` sent as "WhatsApp" or " SMS " by the model: still routed to the WhatsApp / SMS flows.
  (Task 4 test.)

---

### Task 1: Target and chat-check decisions

**Files:**
- Create: `whizvoiceapp/app/src/main/java/com/example/whiz/tools/DraftTarget.kt`
- Test: `whizvoiceapp/app/src/test/java/com/example/whiz/tools/DraftTargetTest.kt`

**Interfaces:**
- Produces (all in `object DraftTarget` unless noted):

```kotlin
data class DraftRecord(val packageName: String, val appLabel: String, val chatTitle: String?)

sealed interface DraftTargetDecision {
    data class NamedApp(val appName: String) : DraftTargetDecision      // open it, then draft
    data class DraftedApp(val record: DraftRecord) : DraftTargetDecision // bring forward, check chat
    data class ForegroundApp(val packageName: String) : DraftTargetDecision
    data class Fail(val error: String) : DraftTargetDecision
}

enum class ChatCheck { MATCH, MISMATCH, UNVERIFIED }

data class TopBarText(val text: String, val top: Int, val left: Int, val bottom: Int)

const val ERROR_WHIZ_IN_FRONT =
    "Whiz is in front, so there is no app to draft in. Open the app and go to the chat first, " +
    "or pass app with the app's name so it can be opened."
const val ERROR_NOTHING_TO_SEND_IN =
    "Whiz is in front and there is no draft to send. Draft the message first."

fun chooseDraftTarget(namedApp: String?, previousText: String?, record: DraftRecord?,
                      foregroundPackage: String?, selfPackage: String): DraftTargetDecision
fun chooseSendPackage(record: DraftRecord?, foregroundPackage: String?, selfPackage: String): String?
fun checkSameChat(draftedTitle: String?, onScreenTitle: String?): ChatCheck
fun pickTopBarTitle(candidates: List<TopBarText>, windowTop: Int, windowHeight: Int): String?
fun chatMismatchError(appLabel: String, draftedTitle: String, onScreenTitle: String?): String
```

- [ ] **Step 1: Write `DraftTargetTest`** with these cases (`SELF = "com.example.whiz.debug"`,
  `SIGNAL = DraftRecord("org.thoughtcrime.securesms", "Signal", "Alice")`):

```kotlin
// chooseDraftTarget, order of precedence
assertEquals(NamedApp("signal"), chooseDraftTarget("signal", "old", SIGNAL, "com.whatsapp", SELF))
assertEquals(NamedApp("signal"), chooseDraftTarget(" signal ", null, null, SELF, SELF))
assertEquals(DraftedApp(SIGNAL), chooseDraftTarget(null, "old text", SIGNAL, SELF, SELF))
assertEquals(DraftedApp(SIGNAL), chooseDraftTarget(null, "old text", SIGNAL, "com.other", SELF))
assertEquals(ForegroundApp("com.other"), chooseDraftTarget(null, null, SIGNAL, "com.other", SELF))
assertEquals(ForegroundApp("com.other"), chooseDraftTarget(null, "old text", null, "com.other", SELF))
assertEquals(Fail(ERROR_WHIZ_IN_FRONT), chooseDraftTarget(null, null, SIGNAL, SELF, SELF))
assertEquals(Fail(ERROR_WHIZ_IN_FRONT), chooseDraftTarget(null, "old text", null, SELF, SELF))
assertEquals(Fail(ERROR_WHIZ_IN_FRONT), chooseDraftTarget("  ", null, null, SELF, SELF))
assertTrue(chooseDraftTarget(null, null, null, null, SELF) is Fail)

// chooseSendPackage
assertEquals(SIGNAL.packageName, chooseSendPackage(SIGNAL, SELF, SELF))
assertEquals(SIGNAL.packageName, chooseSendPackage(SIGNAL, "com.other", SELF))
assertEquals("com.other", chooseSendPackage(null, "com.other", SELF))
assertNull(chooseSendPackage(null, SELF, SELF))
assertNull(chooseSendPackage(null, null, SELF))

// checkSameChat
assertEquals(MATCH, checkSameChat("Alice Smith", "alice  smith "))
assertEquals(MISMATCH, checkSameChat("Alice", "Bob"))
assertEquals(MISMATCH, checkSameChat("Alice", null))
assertEquals(UNVERIFIED, checkSameChat(null, "Bob"))
assertEquals(UNVERIFIED, checkSameChat("  ", "Bob"))

// pickTopBarTitle: window top 0, height 2400 -> band is bottom <= 400
val bar = listOf(TopBarText("online", 180, 200, 220), TopBarText("Alice", 120, 200, 170),
                 TopBarText("Hello there", 900, 40, 960))
assertEquals("Alice", pickTopBarTitle(bar, 0, 2400))
assertNull(pickTopBarTitle(listOf(TopBarText("Hello there", 900, 40, 960)), 0, 2400))
assertNull(pickTopBarTitle(listOf(TopBarText("   ", 120, 200, 170)), 0, 2400))
assertNull(pickTopBarTitle(listOf(TopBarText("x".repeat(81), 120, 200, 170)), 0, 2400))
// same top: leftmost wins
assertEquals("Alice", pickTopBarTitle(listOf(TopBarText("12", 120, 900, 170), TopBarText("Alice", 120, 200, 170)), 0, 2400))

// chatMismatchError
assertEquals("The draft was made in the chat \"Alice\" in Signal, but Signal is now showing \"Bob\". " +
    "Nothing was typed or sent. Go back to \"Alice\" and try again.", chatMismatchError("Signal", "Alice", "Bob"))
assertTrue(chatMismatchError("Signal", "Alice", null).contains("is not showing that chat"))
```

- [ ] **Step 2: Implement `DraftTarget.kt`** to those signatures. Rules the tests pin:
  `namedApp` is trimmed and blank counts as absent; `checkSameChat` compares after trim,
  whitespace collapse and lowercase; `pickTopBarTitle` keeps candidates that are non-blank,
  at most 80 characters, and with `bottom <= windowTop + windowHeight / 6`, then takes the
  smallest `top`, then smallest `left`, and returns the trimmed text.

### Task 2: Record the draft's app; target it on generic draft and send

**Files:**
- Modify: `whizvoiceapp/app/src/main/java/com/example/whiz/services/MessageDraftOverlayService.kt`
- Modify: `SAT`

**Interfaces:**
- Consumes: everything Task 1 produces.
- Produces:
  - `MessageDraftOverlayService.currentDraftRecord: DraftRecord?` (companion `var`, next to
    `currentDraftMessage`; not cleared in `onDestroy`, same as the message).
  - `DraftResult` gains `draftedInPackage: String? = null`, `draftedInLabel: String? = null`,
    `chatTitle: String? = null`.
  - `SendResult` gains `chatVerified: Boolean? = null`.
  - `suspend fun draftGenericMessage(message: String, previousText: String? = null, app: String? = null): DraftResult`
  - `sendGenericMessage()` keeps its signature.

- [ ] **Step 1: `currentDraftRecord`** in `MessageDraftOverlayService`'s companion.

- [ ] **Step 2: Helpers in `SAT`.**
  - `private fun appLabelFor(packageName: String): String`: the launcher label from
    `PackageManager`, falling back to the package name.
  - `private fun readTopBarTitle(root: AccessibilityNodeInfo): String?`: walk the tree collecting
    a `TopBarText` for every node with non-blank `text` (not `contentDescription`, so icon
    buttons are skipped), then `DraftTarget.pickTopBarTitle` with the root's screen bounds.
  - `private suspend fun bringPackageToFront(packageName: String): Boolean`: returns true at once
    if it is already the foreground package; otherwise start the package's launch intent the way
    `restoreToPackage` does, start the bubble overlay the way `launchApp(enableOverlay = true)`
    does so listening continues once Whiz leaves the front, and poll
    `WhizAccessibilityService.getCurrentPackageName() == packageName` with
    `waitForCondition(maxWaitMs = currentToolDeadline()?.remainingMs() ?: 3000)`.

- [ ] **Step 3: Every draft writes the record.** In `draftMessageCore`, once `overlayVisible` is
  true, set `currentDraftRecord = DraftRecord(args.targetPackage, appLabelFor(args.targetPackage), chatTitle)`
  and return `draftedInPackage` / `draftedInLabel` / `chatTitle` on the `DraftResult`.
  `chatTitle` comes from a new optional `DraftCoreInput.readChatTitle: ((AccessibilityNodeInfo) -> String?)? = null`,
  called on `updatedRoot`. Only the generic caller supplies it (`::readTopBarTitle`); WhatsApp
  and SMS leave it null, so their record has no chat title. A failed draft leaves the previous
  record untouched.

- [ ] **Step 4: `draftGenericMessage` chooses its target** with `DraftTarget.chooseDraftTarget(app,
  previousText, MessageDraftOverlayService.currentDraftRecord, <foreground package>, context.packageName)`:
  - `NamedApp`: `launchApp(appName, enableOverlay = true)`. On failure return its error (it
    already lists close matches). If the resolved package is `context.packageName`, fail with
    `ERROR_WHIZ_IN_FRONT`. Otherwise wait for it to be in front (same wait as
    `bringPackageToFront`) and draft into that package.
  - `DraftedApp`: `bringPackageToFront(record.packageName)`; if it never comes forward, fail with
    "Could not bring <label> back to the front". Then
    `checkSameChat(record.chatTitle, readTopBarTitle(root))`; on `MISMATCH` fail with
    `chatMismatchError(...)` and do not show the overlay.
  - `ForegroundApp`: today's behaviour.
  - `Fail`: return its error.

  The title can lag the app coming forward: for `DraftedApp`, poll with `waitForScreen` until the
  title matches, with a 1500 ms ceiling, before declaring a mismatch.

- [ ] **Step 5: `sendGenericMessage` targets the record.** Replace the foreground read with
  `DraftTarget.chooseSendPackage(record, <foreground package>, context.packageName)`; null fails
  with `ERROR_NOTHING_TO_SEND_IN`. When a record exists: `bringPackageToFront`, then the same
  polled `checkSameChat` as Step 4. `MISMATCH` returns `SendResult(success = false, sent = false,
  error = chatMismatchError(...))` before `sendDraftedMessageCore` runs, so nothing is typed and
  the overlay stays. `MATCH` sets `chatVerified = true`, `UNVERIFIED` sets `chatVerified = false`;
  both go on to `sendDraftedMessageCore`. With no record, behave as today and leave
  `chatVerified` null.

- [ ] **Step 6: Clear the record** when `sendDraftedMessageCore` returns `sent = true` (any
  caller, so a sent WhatsApp draft does not leave a record behind).

### Task 3: Tool parameters and results on the phone

**Files:**
- Modify: `whizvoiceapp/app/src/main/java/com/example/whiz/tools/ToolExecutor.kt`

**Interfaces:**
- Consumes: Task 2's `draftGenericMessage(message, previousText, app)`, the new `DraftResult` /
  `SendResult` fields, `MessageDraftOverlayService.currentDraftRecord`.

- [ ] **Step 1: `executeDraftMessage`** reads optional `app` from `params` and passes it on.
- [ ] **Step 2: Draft results.** In `executeDraftMessage`, `executeWhatsAppDraftMessage` and
  `executeSMSDraftMessage`, when `draftedInPackage` is set add
  `"drafted_in_app": {"package": ..., "label": ...}`; when `chatTitle` is set add `"chat_title"`.
  No other change to the WhatsApp and SMS results.
- [ ] **Step 3: `executeSendMessage`** adds `"chat_verified"` when `chatVerified` is non-null.
- [ ] **Step 4: `executeDismissDraft`** sets `currentDraftRecord = null`.
- [ ] **Step 5: Device-side tool descriptions** (the `agent_draft_message` / `agent_send_message`
  strings in the generic branch of the tool list): draft says to navigate to the chat first and
  that `app` may name the app to open; send says it goes to the app the draft was made in.

### Task 4: Server routing and tool descriptions

**Files:**
- Modify: `whizvoice/app.py` (`_route_agent_draft_message`, `_route_agent_send_message`)
- Modify: `whizvoice/messaging_tools.py` (`agent_draft_message`, `agent_send_message` schemas)
- Test: `whizvoice/tests/test_draft_routing.py`

- [ ] **Step 1: Write `test_draft_routing.py`**, patching `app._send_tool_and_wait`,
  `app.agent_whatsapp_draft_message` and `app.agent_sms_draft_message` with `AsyncMock`s:

```python
# generic app name is forwarded to the device
await _route_agent_draft_message({"app": "Signal", "message": "hi"}, "u", {})
assert send.call_args.args[:2] == ("agent_draft_message", {"message": "hi", "app": "Signal"})

# no app: params carry no app key
await _route_agent_draft_message({"message": "hi", "previous_text": "hey"}, "u", {})
assert send.call_args.args[1] == {"message": "hi", "previous_text": "hey"}

# case and spacing do not break the dedicated flows
await _route_agent_draft_message({"app": "WhatsApp", "message": "hi", "contact_name": "Al"}, "u", {})
whatsapp.assert_awaited_once(); send.assert_not_called()
await _route_agent_draft_message({"app": " SMS ", "message": "hi", "contact_name": "Al"}, "u", {})
sms.assert_awaited_once()
```

  Follow `tests/test_device_send_callsites.py` for how the suite imports `app`.

- [ ] **Step 2: Routing.** Both routers compare `(args.get('app') or '').strip().lower()` against
  `'whatsapp'` / `'sms'`. The generic draft branch adds `params['app'] = <app as given, stripped>`
  when non-empty. The generic send branch is unchanged (the phone's record decides). Raise the
  generic draft and send timeout from `10.0` to the value the WhatsApp draft path waits, since
  both can now open an app first.

- [ ] **Step 3: Schemas.** `agent_draft_message.app`: remove the `enum`; description:
  "Optional. 'whatsapp' or 'sms' opens that app and navigates to contact_name's chat. Any other
  app name (e.g. 'signal', 'telegram', 'slack') opens that app and drafts in the chat it is
  showing. Omit to draft in the app currently in front."
  In the tool description replace mode (3) with: "(3) Any other app: Whiz does not find the chat
  for you. First open the app and navigate to the right chat yourself (agent_launch_app,
  agent_get_ui, agent_click), then call this, passing the app's name in app. If app is omitted the
  draft goes to the app currently in front; if that is Whiz the call fails and tells you to open
  or name the app. The result's drafted_in_app says where the draft is. When you redraft with
  previous_text, the draft stays in that same app and chat automatically."
  `agent_send_message` description, replace the app-omitted sentence with: "When app is omitted,
  sends in the app and chat the draft was made in (drafted_in_app), bringing it back to the front
  if needed. If that app is now showing a different chat, nothing is sent and the error says
  which chat is showing." Keep the `enum` on `agent_send_message.app`.

---

## Commit groupings (for the user)

1. Task 1: `DraftTarget.kt`, `DraftTargetTest.kt`
2. Tasks 2 and 3: `MessageDraftOverlayService.kt`, `ScreenAgentTools.kt`, `ToolExecutor.kt`
   (`ScreenAgentTools.kt` already has unrelated uncommitted edits)
3. Task 4 (the `whizvoice` repo): `app.py`, `messaging_tools.py`, `tests/test_draft_routing.py`
