# MARKET-WEBVIEW-TOR: a Tor change starts the Market over

Status: built on branch `fix/market-webview-tor` (4.1.6). Gated: the owner merges it.
A security row: this file states the invariant and the fix. The finding's detail and its sources
stay in the private records.

## The invariant

Turning the Tor setting on, or off, leaves nothing of the Market (the retained DigiStamp WebView)
from the other mode:

1. **No page keeps running.** The retained view, its page and whatever it has open are gone the
   moment the change is handled, not at the next visit.
2. **No session, cache or storage carries over.** The cookie jar, web storage and the HTTP cache the
   two DigiStamp hosts used before the change are cleared, and the cookie removal is read back
   (`MarketSessionEnd`, the same routine the Digi-ID settings use).
3. **The next visit starts from the beginning.** With Tor on, it is asked the Tor notice again, even
   if the user continued past it earlier in the same process. With Tor on or off, it builds a new
   WebView.
4. **Fail closed.** Until 1 to 3 are done for the latest change, the Market does not open. If they
   cannot be confirmed, it stays closed for the rest of the process, and the next launch deletes the
   web data before any WebView exists.

## What develop did (reproduction, by reading the code and by unit test)

- The Tor switch (`SettingsViewModel.setTorEnabled`) wrote the setting and started or stopped Tor.
  Nothing in the app reacted to it on the Market's side: `DigistampWebViewHost.destroy()` had two
  callers, the wipe and the Digi-ID settings, and the view a Tor-off visit built stayed alive,
  detached, after Tor was turned on.
- `MarketTorNotice` kept its "Continue" for the whole process, whatever happened to the setting
  after it. A user who continued with Tor on, then turned Tor off and on again, was not asked again.
- The cookie jar and web storage were never cleared by a Tor change, so a Market session opened in
  one mode was the session of the other.

`MarketTorChangeTest` holds each of these: run against develop's code (no reset wired to the
setting, an answer that outlives a change), its arms fail.

## The fix

**One signal, from the setting itself.** `TorManager` counts the changes of the setting in this
process (`settingChanges`), and bumps the count in the setter before the setting's flow shows the
new value (the file's edit stays the setter's first statement), only
when the value really changes. Every path that writes the setting (the Settings switch, the old
upgrade prompt, a future one) goes through that setter, so nothing has to remember to call the
Market.

**One owner of the reset: `MarketTorChange`** (app module, bound at process start in
`DigiByteApp.onCreate`, right after the launch isolation). It follows `settingChanges` on the main
thread and, for each change it has not settled, in this order:

1. forgets the notice's answer (`MarketTorNotice.forget`);
2. writes the web data's owner as `tor-changed` (`WebSessionIsolation.markTorChanged`, committed),
   so a process that dies before step 3 finishes leaves the web data to the next launch's delete;
3. ends the Market session: releases (destroys) the retained view, removes every cookie and waits for
   the store's answer, flushes, clears web storage, reads both hosts back
   (`MarketSessionEnd.onDevice(...).end()`); the host also forgets its pending destination and its
   reload-on-return mark;
4. only when 3 confirmed: puts the owner back to the active wallet, and only if it still reads
   `tor-changed` (a wipe's `wiped` mark is never overwritten; both writes take the same lock), and
   marks the change settled.

**The screen asks the gate before anything else.** `DigistampScreen` holds, on entry,
`MarketTorChange.isSettledNow(torManager.settingChanges.value)`: the latest change was handled and
its reset held. It reads that BEFORE it reads the notice's answer, because a settled change has
already taken back any earlier Continue. When it is false the screen leaves, like the launch
isolation's refusal. So the order is: isolation, Tor change settled, Tor notice, web content. An
unbound process (no `bind`) reads as not settled.

### Interaction with WebSessionIsolation

The Tor reset reuses the isolation's owner mark rather than adding a second store: `tor-changed` is
an owner no wallet id can be (like `wiped`), so a launch that finds it deletes the web data
synchronously before any WebView exists, then writes the active wallet as owner. A wipe's mark and
the Tor reset's write-back share one lock, and the write-back only replaces its own mark. No new
prefs file; `dgb_web_session_owner` is already on the list a verified wipe may leave.

### Interaction with the Market sign-in on id.digistamp.co

The session ends, so the user signs in to the Market again after a Tor change. A sign-in that was
pending in the retained page (the request lives in the page's memory) is lost with the page; the
user starts it again. The identity does not change: the per-site Digi-ID key comes from the callback
URL and the wallet's site-key root, and a Tor change touches neither. The Hub session is not part of
this row (HUB-WS-TOR covers long-lived connections across a route change).

### What this does not do

The Market's WebView still does not go through Tor (its network stack does not use the app's
proxy). The notice says so, and this row keeps that true after a change; routing the WebView itself
is a separate, larger item.

No new strings: the fail-closed refusal leaves silently, as the launch isolation's does. If the owner
wants it explained, that is a new string in every language.

## Questions for the owner

1. **Sign in again after a Tor change: yes?** Built that way: the session is ended in both
   directions. The alternative keeps the cookies and only destroys the view, so the session would
   follow the user across the change, which the invariant above forbids.
2. **Turning Tor off clears too?** Built that way (the invariant names both directions). Off is the
   weaker direction: the site loses nothing it would not see anyway, but the user also signs in again.
3. **A reset that cannot be confirmed closes the Market for the rest of the process, silently.** Is
   a short message wanted (a new string in all 13 languages)?
4. **This file is public.** The completion roadmap (section "Wave 0") planned the design in private.
   This version states only the invariant and the fix; the finding's detail stays in the private
   records. Keep it here, or move it?

## Tests

- `core`: `TorSettingChangesTest`: the count bumps once per real change, not for a write of the same
  value, and before the setting's flow shows the new value.
- `app`: `MarketTorChangeTest` (the order of the reset, fail closed at each step, the owner write-back
  that never overwrites another mark, settled only when confirmed, a later change re-opens it, and
  a change during a reset is handled after it, the released view forgets its pending destination and
  return mark, an unbound process opens nothing); `MarketTorNoticeTest` (an answer does not outlive
  `forget`); `WebSessionIsolationTest` (the new mark is no wallet id, a launch that finds it clears).
- Source gates: `MarketTorChangeGateTest` (`DigiByteApp.onCreate` binds the reset after the launch
  isolation; `DigistampScreen` reads the settled gate before the notice's answer, and its refusing
  branch leaves and holds neither the notice nor the web content; `MarketTorChange` ends the session
  through `MarketSessionEnd`), and in `TorSettingChangesTest` the setter counts the change before it
  writes the value.
