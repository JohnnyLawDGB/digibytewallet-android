# MARKET-WEBVIEW-TOR: a Tor change starts the Market over

Status: built on branch `fix/market-webview-tor` (4.1.6). Gated: the owner merges it.
A security row: this file states the invariant and the fix. The finding's detail and its sources
stay in the private records.

## The invariant

Turning the Tor setting on, or off, leaves nothing of the Market (the retained DigiStamp WebView)
from the other mode:

1. **No page keeps running.** The retained view, its page and whatever it has open are gone the
   moment the change is handled, not at the next visit.
2. **No session, cache or storage carries over.** The cookie jar, web storage and the HTTP disk cache the
   two DigiStamp hosts used before the change are cleared, and the cookie removal is read back
   (`MarketSessionEnd`, the same routine the Digi-ID settings use).
3. **The next visit starts from the beginning.** With Tor on, it is asked the Tor notice again, even
   if the user continued past it earlier in the same process. With Tor on or off, it builds a new
   WebView.
4. **Fail closed.** Until 1 to 3 are done for the latest change, the Market does not open. If they
   cannot be confirmed, the Market stays closed. Each later visit to the Market tries the whole reset
   again (reopening the app often returns to the same process, so a restart cannot be promised as
   the way out), and only a visit whose retry also fails says "try again later". A launch of a new
   process deletes the web data before any WebView exists.

## What develop did

Develop did not react to a Tor change on the Market side.

The tests in the Tests section are new with this change and do not compile against develop, so they
show nothing about it there. What they show is that each part of the fix is load-bearing: each was
taken out on its own (a mutation) and the tests went red.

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
   so a process that dies before step 4 finishes leaves the web data to the next launch's delete.
   It is not written over a wipe's `wiped` mark, which already makes the next launch clear;
3. clears the WebView's HTTP disk cache (`DigistampWebViewHost.clearHttpCache`, `clearCache(true)`):
   on the retained view while it still exists, so before step 4 destroys it, or else on a WebView
   made for that call alone from the application context, with the least settings and script off,
   on which nothing but the cache clear and its destroy is ever called, destroyed at once;
4. ends the Market session: releases (destroys) the retained view, removes every cookie and waits for
   the store's answer, flushes, clears web storage, reads both hosts back
   (`MarketSessionEnd.onDevice(...).end()`); the host also forgets its pending destination and its
   reload-on-return mark;
5. only when 3 was made and 4 confirmed: puts the owner back to the active wallet, only if this launch
   had verified the web data and only if the owner still reads `tor-changed` (a wipe's `wiped` mark is never overwritten; every owner write after
   launch takes the same lock), and marks the change settled.

A change whose reset could not be confirmed is FAILED; one whose reset has not finished is PENDING.
Resets never run at once (one lock): the setting's follower and a retry from the screen queue.

**The screen asks the gate before anything else.** `DigistampScreen` holds, on entry,
`MarketTorChange.stateNow(torManager.settingChanges.value)`. It reads that BEFORE it reads the
notice's answer, because a settled change has already taken back any earlier Continue. When it is not
SETTLED it opens nothing. PENDING: it leaves, like the launch isolation's refusal. FAILED: it tries the
reset once more (`MarketTorChange.retryNow`), showing only a progress indicator; if the retry settles
it goes on to the notice (read again for the new state) and the web content, and if it fails too the
screen says "The Market is unavailable right now. Try again later." (`market_unavailable_try_later`,
in every language) and leaves.
So the order is: isolation, Tor change settled, Tor notice, web content. An unbound process (no
`bind`) reads as PENDING.

### Interaction with WebSessionIsolation

The Tor reset reuses the isolation's owner mark rather than adding a second store: `tor-changed` is
an owner no wallet id can be (like `wiped`), so a launch that finds it deletes the web data
synchronously before any WebView exists, then writes the active wallet as owner. A wipe's mark and
the Tor reset's writes share one lock: the reset's mark is not written over `wiped`, and its
write-back only replaces its own mark. After a launch that could not delete the data (the Market is
closed for that process) there is no write-back at all: the mark stays for the next launch. No new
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

One new string, `market_unavailable_try_later`, shown only when a retry of a FAILED reset fails too
(owner question 3). The translations are machine-assisted, like the rest.

## Questions for the owner

1. **Sign in again after a Tor change: yes?** Built that way: the session is ended in both
   directions. The alternative keeps the cookies and only destroys the view, so the session would
   follow the user across the change, which the invariant above forbids.
2. **Turning Tor off clears too?** Built that way (the invariant names both directions). Off is the
   weaker direction: the site loses nothing it would not see anyway, but the user also signs in again.
3. **A reset that cannot be confirmed keeps the Market closed.** Built so that each visit retries the
   reset, and a retry that fails too shows "The Market is unavailable right now. Try again later." in
   all 13 languages (lead's recommendation, pending the owner). "Until you restart the app" was the
   first wording and was dropped: reopening the app often returns to the same process. Removing the
   message is one branch in `DigistampScreen` and one key.
4. **This file is public.** The completion roadmap (section "Wave 0") planned the design in private.
   This version states only the invariant and the fix; the finding's detail stays in the private
   records. The lead recommends it stays here; pending the owner.

## Tests

- `core`: `TorSettingChangesTest`: the count bumps once per real change, not for a write of the same
  value, and before the setting's flow shows the new value.
- `app`: `MarketTorChangeTest` (the order of the reset, the cache cleared before the view is
  released, PENDING versus FAILED, fail closed at each step, the owner write-back
  that never overwrites another mark, settled only when confirmed, a later change re-opens it, and
  a change during a reset is handled after it, the released view forgets its pending destination and
  return mark, an unbound process opens nothing, a retry runs the whole reset only for a FAILED
  change, a retry that fails again stays FAILED, two resets never run at once); `MarketTorNoticeTest` (an answer does not outlive
  `forget`); `WebSessionIsolationTest` (the new mark is no wallet id, a launch that finds it clears, it is never
  written over `wiped`).
- Source gates, read from code with comments blanked: `MarketTorChangeGateTest` (`DigiByteApp.onCreate`
  binds the reset after the launch isolation; `DigistampScreen` holds exactly the gate's answer in a
  `remember` and reads it before the notice's answer, and its refusing branch leaves, holds neither
  the notice nor the web content, retries only a FAILED reset, opens on a retry that settled and
  explains only a retry that failed too; `bind` wires each seam to the call
  that does its step; `DigistampWebViewGateTest` holds the short-lived view to an allow-list: its
settings with script off, `clearCache(true)` and `destroy()`, nothing else), `DigistampWebSettingsTest`
(script off for that view), and in `TorSettingChangesTest` the setter counts the change before the
  setting's flow shows the value. `DigistampScreen` is on `OnboardingHardcodedStringTest`'s COVERED
  list.
