# Manual UI test plan: branch `fix/media-video-quality-and-antirevoke-toasts`

None of the fixes below were exercised against real WhatsApp or the WAEX app UI during
development (this branch was built and checked with Gradle compiles and offline JVM test
harnesses only). Run through this plan on a device/emulator with WAEX installed and active
(LSPosed scope enabled for the target WhatsApp build) before merging.

## Setup

1. Install this branch's build of WAEX and enable it for your WhatsApp (or WhatsApp Business)
   package in LSPosed/the root module manager.
2. Force-stop and relaunch WhatsApp after every toggle change below, unless the section says
   the setting is read live.
3. Keep a second device/account (or a contact who can send/receive test messages) available —
   several tests need an incoming message, call, or delete from another person.

---

## 1. Media Quality: video-quality calc now follows the video toggle, not the image toggle

**What changed:** WhatsApp's own video-quality calculation override (prop 14447) used to be
tied to the *image*-quality switch. It now follows the *video* switch (`video_maxfps`,
WAEX's "Max FPS / full video quality" option) instead.

1. In WAEX settings, go to Media Quality (or the Media Hub quick toggle).
2. Turn **ON only** "High Res / Max Image Quality" (`imagequality`). Leave the video/FPS
   toggle **OFF**.
3. Restart WhatsApp. Record a short video and send it.
   - **Expected:** no behavior change is directly observable from this step alone (this is
     an internal prop), but it confirms the app doesn't crash with this combination.
4. Now turn **ON** the video/Max FPS toggle (keep image quality on or off, either way).
5. Restart WhatsApp. Record and send a video that would normally get compressed (e.g. a
   longer, high-motion clip).
   - **Expected:** the sent video keeps noticeably higher quality/bitrate/resolution than with
     the toggle off — confirming WhatsApp's own quality calculation is now actually being
     overridden only when the video toggle is on.
6. Turn the video toggle back OFF, keep image quality ON, and repeat step 5.
   - **Expected:** video quality should return to WhatsApp's normal (non-overridden) behavior,
     confirming the image toggle alone no longer affects video encoding.

---

## 2. AntiRevoke: per-chat-type delete toasts

**What changed:** the single "show toast on delete" switch is now three switches — private
chats, groups, status — each falling back to the old combined switch if never set explicitly.

1. Fresh install / fresh prefs (or manually clear `toastdeleted_private`, `toastdeleted_group`,
   `toastdeleted_status` if testing on an existing install): enable the legacy "Show toast when
   a message is deleted" switch if your version still shows that control, OR enable each of the
   three new per-type switches from the settings screen (whichever the UI currently exposes —
   note the backend exists even if a settings screen for the 3 new keys hasn't been added yet).
2. From a 1:1 chat contact, have them send and then delete ("delete for everyone") a message.
   - **Expected:** a toast appears naming the contact and "deleted a message" if
     `toastdeleted_private` (or the legacy switch) is on; no toast if off.
3. From a group, have another member send and delete a message.
   - **Expected:** toast appears only if `toastdeleted_group` (or the legacy switch) is on,
     independently of the private-chat switch.
4. Have a status/story contact post and then delete a status update before it expires.
   - **Expected:** toast appears only if `toastdeleted_status` (or legacy switch) is on. This
     is also the path that was previously wired to the wrong toast method — confirm the toast
     text says "deleted a status", not "deleted a message".
5. Turn only `toastdeleted_group` OFF (leave private/status on) and repeat steps 2–4.
   - **Expected:** only the group toast is suppressed; private and status toasts still fire.

---

## 3. Tasker: outgoing-message broadcast

**What changed:** WAEX now also broadcasts `com.waenhancer.MESSAGE_SENT_EVENT` (extras: `jid`,
`message_id`) when *you* send a message, not just when you receive one.

1. Enable "Tasker Integration" in WAEX settings.
2. Install Tasker (or use `adb` to watch broadcasts: `adb shell cmd broadcast
   com.waenhancer.MESSAGE_SENT_EVENT` is NOT how to test — instead use `adb logcat` or a Tasker
   profile set to listen for Intent `com.waenhancer.MESSAGE_SENT_EVENT`).
3. In Tasker, create a profile: Event → System → Intent Received → Action string
   `com.waenhancer.MESSAGE_SENT_EVENT`. Add a task that shows a flash/toast with
   `%jid` and `%message_id` (Tasker's intent-extra variables).
4. Send a plain text message to any chat from WhatsApp.
   - **Expected:** the Tasker task fires, showing the correct chat JID and a non-empty
     message id.
5. Send a message that gets locally revoked/placeholder-handled (e.g. send then quickly
   "delete for everyone" your own message) and confirm no duplicate/incorrect broadcast fires
   for the type-15 placeholder row (only the original send should trigger the event).
6. Turn Tasker Integration OFF and send another message.
   - **Expected:** no broadcast fires (check Tasker profile doesn't trigger).
7. Send a message to a status/story (if applicable) and confirm it is excluded (no broadcast
   for `status@broadcast`-style jids).

---

## 4. Hide Home Tabs: bottom bar label mode

**What changed:** new `bottom_bar_mode` preference forces the bottom navigation bar's label
visibility mode, independent of which tabs are hidden.

1. If a settings control for `bottom_bar_mode` exists in this build, set it to each of the
   BottomNavigationView `LabelVisibilityMode` values in turn: `0` (LABELED — always show
   labels), `1` (SELECTED — only the active tab shows its label), `2` (UNLABELED — icons
   only), `3` (AUTO — default WhatsApp behavior).
   - If no settings UI exists yet for this key, set it directly via the WAEX preferences
     screen's raw editor, or `adb shell` into the prefs file, as `"0"`, `"1"`, `"2"`, or `"3"`.
2. Restart WhatsApp after each value and open the Home screen.
   - **Expected (mode 0):** every bottom tab shows its text label at all times.
   - **Expected (mode 1):** only the currently selected tab shows a label; others show icon
     only.
   - **Expected (mode 2):** no tab shows a label, icons only, regardless of selection.
   - **Expected (mode 3):** behaves like stock WhatsApp (no WAEX override).
3. With a label mode set, also hide one tab (e.g. Status) via "Hide Home Tabs" and confirm the
   label mode still applies correctly to the remaining visible tabs.
4. Clear the `bottom_bar_mode` value (empty/not set) and confirm the bar returns to WhatsApp's
   normal default behavior with no crash.

---

## 5. AntiRevoke: per-contact override now actually works

**What changed:** the "AntiRevoke" per-contact rule (settable from either WhatsApp's native
Custom Privacy sheet or WAEX's own Per-Contact Privacy screen) used to be saved but ignored.
It's now read at the three incoming-revoke decision points.

1. Turn the **global** Anti-Revoke switch OFF in WAEX settings.
2. Open a specific contact's chat → WhatsApp's native "Custom Privacy" menu entry (or WAEX's
   Per-Contact Privacy screen) → explicitly turn ON "Anti-Revoke Messages" for that one
   contact only. Save.
3. Have that contact send a message, then delete it for everyone.
   - **Expected:** the message is preserved/shown as deleted (anti-revoke fires) for this
     contact specifically, even though the global switch is off.
   - **Known limitation:** if the global switch was off, this decision point only fires when
     the bytecode revoke hook or its SQLite fallback runs per-message — confirm by checking
     the message is NOT silently removed. If this specific case (global OFF, per-contact ON)
     does not work, note it — see the "Known limitation" callout below.
4. Have a *different* contact (no per-contact override) send and delete a message.
   - **Expected:** normal behavior — message is deleted/not preserved, since global is off and
     this contact has no override.
5. Now turn the **global** Anti-Revoke switch ON.
6. For the same contact as step 2, explicitly turn OFF "Anti-Revoke Messages" (per-contact
   override to disable it specifically for them). Save.
7. Have that contact delete a message.
   - **Expected:** the message IS deleted normally (anti-revoke suppressed) for this contact,
     even though it's on globally — this is the primary, well-supported case.
8. Have another contact (no override) delete a message.
   - **Expected:** anti-revoke fires normally (message preserved) since global is on.

> **Known limitation to watch for:** per the implementation, the outermost hook gate still
> checks the *global* switch before parsing the per-contact rule in the primary bytecode path.
> If step 3 above does NOT preserve the message, this is the expected, documented limitation
> (per-contact override can reliably turn AntiRevoke OFF for a contact when global is ON, but
> turning it ON for one contact while global is OFF is not guaranteed in the primary path) —
> confirm this matches expectations rather than treating it as a new bug.

---

## 6. Per-contact privacy editors: default vs. explicit override

**What changed:** both the native "Custom Privacy" sheet (inside WhatsApp, via the hooked
contact-info menu) and WAEX's own Per-Contact Privacy screen used to force every rule to an
explicit true/false the moment you saved once — permanently detaching that contact from any
future global setting change. Now, a switch left at the current global value is saved as "no
override" (follows global), and a contact entry with nothing overridden is deleted entirely.

### 6a. Native in-WhatsApp dialog

1. Set the global "Hide Blue Ticks" (read receipts) switch to **OFF**.
2. Open a contact you've never customized → native "Custom Privacy" menu entry.
   - **Expected:** the "Hide Blue Ticks" switch in the sheet starts in the **OFF** position
     (reflecting the live global value), not a hardcoded default.
3. Without touching anything, tap Save.
   - **Expected:** no per-contact entry is created (check: the contact should NOT appear in
     WAEX's Per-Contact Privacy list afterward, since nothing was overridden).
4. Now flip the global "Hide Blue Ticks" switch to **ON**, and re-open the same contact's
   Custom Privacy sheet.
   - **Expected:** the switch now shows **ON** (tracks the live global default) — confirming it
     wasn't permanently pinned to OFF by the earlier no-op save.
5. This time, explicitly turn the switch **OFF** for this contact (an intentional override)
   and Save.
6. Verify in the chat: read receipts should be hidden-OFF-override behavior for this contact
   (i.e. blue ticks SHOULD appear for this contact) even while the global switch stays ON for
   everyone else.
7. Flip the global switch back to OFF. Re-open this contact's sheet.
   - **Expected:** switch still shows OFF, but is now ambiguous between "still my override" and
     "now matches global again" — functionally harmless either way; the point is the contact's
     explicit choice persisted across the global flip in step 4-5, and only reverts to "follow
     global" if you explicitly re-save it back to matching the (new) global value.
8. Turn Block Incoming Calls ON for a contact via this sheet, leave every other switch
   untouched, and Save.
   - **Expected:** the contact now appears in the Per-Contact Privacy list (since BlockCall has
     no global fallback and is always an explicit rule), with only the call-block rule active.

### 6b. WAEX's own Per-Contact Privacy screen

1. Open WAEX → Privacy → Per-Contact Privacy (or wherever this screen is reached from) for a
   contact with no existing override.
2. Confirm each rule switch (Hide Seen, Hide Typing, Hide Recording, Anti-Revoke) opens showing
   the **live global value** for that setting, not a fixed guess.
3. Save without changing anything.
   - **Expected:** the contact does NOT appear in the list afterward (no empty override row
     left behind).
4. Re-open the editor, flip exactly one switch (e.g. Hide Typing) to the opposite of its current
   global-reflecting state, and Save.
5. Reopen WAEX's Per-Contact Privacy list.
   - **Expected:** this contact now appears, and its chip row shows only the "Typing" chip (or
     whichever single rule you changed) as active — not all four, confirming only the real
     override was persisted.
6. Change the global default for that same rule (e.g. toggle the global "Typing Privacy"
   switch) and reopen the list.
   - **Expected:** the chip for a *different*, non-overridden contact updates to reflect the new
     global value immediately (since it was never pinned); the contact from step 4 keeps
     showing its explicit override, unaffected by the global change.
7. Re-open the editor for the step-4 contact and flip the same switch back to match the (now
   current) global value, then Save.
   - **Expected:** the contact disappears from the list again if that was its only override
     (back to "nothing overridden" = entry removed).

---

## Regression spot-checks

- Confirm WhatsApp still starts normally and no feature from this branch produces a crash log
  (check `adb logcat | grep -i waex` while exercising each section above).
- Confirm existing per-contact entries created *before* this branch (if you have any test data
  from an older build) still load correctly in both the native sheet and WAEX's list screen —
  this validates the nullable-field change in `ContactPrivacy` didn't break old stored JSON
  (every existing explicit `true`/`false` key should still be read and shown as before).
