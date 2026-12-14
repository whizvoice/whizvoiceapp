# Draft remembers its app (`drafted_in_app`)

## Why

Between a draft and its send, the user often taps into Whiz to read the conversation. Send and
redraft must still act on the app and chat the draft was made in, and the model needs to know
which app that is.

Today the generic path (`draftGenericMessage` / `sendGenericMessage` in `ScreenAgentTools.kt`)
re-reads the foreground app on every call, so with Whiz in front it targets Whiz's own chat input.
WhatsApp and SMS reopen their own app on send but do not check that the chat on screen is still
the one drafted in (`sendWhatsAppMessage` only logs a warning when not inside a chat).

## Goals

- Every successful draft result names the app it landed in: `drafted_in_app` (package and label).
- A generic send or redraft goes to the draft's app and chat regardless of what is in front.
- A message is never typed into Whiz itself, and a generic send never lands in a chat other than
  the drafted one.

## Non-goals

- Whiz does not find the chat in generic apps. The model navigates there first with the existing
  launch and click tools, then drafts, naming the app in `app`.
- No model-supplied target on send. The phone holds the record; the model cannot get it wrong.

## Design

**Draft record.** When the overlay is confirmed visible, the phone stores the draft's target next
to `MessageDraftOverlayService.currentDraftMessage`, with the same lifetime (survives the overlay's
25 s auto-dismiss; replaced by the next draft; both are cleared on a successful send and on
`agent_dismiss_draft`, which the message was not before):

- package and user-visible app label
- for generic drafts, a chat fingerprint: the text in the app's top bar. May be absent.

**Draft result.** Adds `drafted_in_app` (`{package, label}`) and, when known, the chat title, on
all three draft tools.

**`app` on `agent_draft_message` accepts any app name.** `whatsapp` and `sms` keep their
purpose-built flow (open the app, navigate to `contact_name`). Any other name ("signal",
"telegram", "slack") is the generic flow aimed at that app: the name is resolved to a package the
way `launchApp` resolves names, and no chat navigation is done. An unknown name fails with a
clear error rather than falling through to another app.

**Choosing the target for a generic draft**, first match wins:

1. A redraft of the same message (`previous_text` is given and a draft record exists, and `app`
   is absent or names the app the draft is in): the record's app, brought to the front if needed.
   The same-chat check from send applies; on a mismatch the redraft fails naming both chats.
   `previous_text` is what separates updating the current draft from starting a new message, so
   an old abandoned draft never captures a new one.
2. The app the model named in `app`. The phone opens it (or brings it to the front) and waits for
   it before drafting.
3. No `app`: the app in front, if it is not Whiz. Naming the app is optional.
4. No `app` and Whiz is in front: fail. The error says the app must be opened first, or named in
   `app` so the tool can open it.

If no message input is showing in the target app, the draft fails as it does today and the model
navigates to the chat and tries again. A draft made in a different app or chat than the record
simply replaces the record.

**Generic send.** Uses the record, not the foreground. If the app is not in front, bring it forward and
wait. Then compare the chat fingerprint with what is on screen:

- match: send as today
- mismatch: do not type or send; return an error naming the chat now showing and the chat drafted
  in, so the model can navigate back or tell the user
- no fingerprint was captured: send on the package check alone, and say so in the result
  (`chat_verified: false`)

**WhatsApp and SMS are left alone**: same draft and send flows as today. The only change is that
their draft results also carry `drafted_in_app`.

**Tool descriptions** (`whizvoice/messaging_tools.py`). `agent_draft_message`: for any app other
than WhatsApp or SMS, open the app and navigate to the chat yourself before calling this, and pass
the app's name in `app`. `app` loses its two-value enum. Both draft and send: the draft stays tied
to the app it was made in, reported as `drafted_in_app`. `agent_send_message` keeps `app` as is;
the phone's record decides where a generic send goes.

## Approaches considered

- **Phone remembers the target (chosen).** One source of truth, works when the model is wrong.
- **Model passes the app back on send.** Rejected: the model can misreport it, and it adds a
  parameter with no benefit over the phone's own record.
- **Have the tool find the chat in any named app.** Rejected: that needs per-app navigation code.
  The model navigates first and names the app, and the tool only makes sure that app is in front.

- **Guess the app for a new message when Whiz is in front** (last app before Whiz, or the old
  draft's app). Rejected: a wrong guess drafts in the wrong place. Failing with a clear error lets
  the model name the app. Redrafts are not a guess and do reuse the draft's app.

## Left to the builder

- How to read a generic app's top-bar text robustly, and how strict the comparison is (my call:
  normalised exact match on the title, absent rather than guessed when unclear).
- Whether bringing an app forward reuses `launchApp` or the restore path used by `peekApp`.
- Waits poll for the foreground package and a ready input; no fixed delays.
