# Hand-off: the restore date can be a quarter

Written 2026-12-03 by the Android session, for the iOS session. Android shows RESTORE-DATE-QUARTERS
(4.1.6); iOS still shows years only.

- **The screen.** The year list and "I don't remember" are unchanged. Pressing a year selects it and
  opens, under its card, "Any time in <year>" (selected, the same as before) and the quarters of
  that year.
- **The times.** Quarters start at 00:00 UTC on Jan 1, Apr 1, Jul 1 and Oct 1. The first quarter
  uses the year's own time, so 2014's is the genesis time (1389388394). A quarter whose start is
  later than the device's clock is not offered. The time goes to the restore unchanged.
- **The core does not change.** The floor is still `BRRecoveryBirthCheckpointHeight`, which keeps a
  week below the chosen time, and no checkpoint was added. `recovery_date_kat` now also runs that
  rule on every quarter.
- **The warning** says "the period you select" and "an earlier period" instead of "year", and "may
  not be found" instead of "will not be detected".
- **Strings** (13 languages): `restore_date_any_time`, `restore_date_q1` to `restore_date_q4`, and
  the changed `restore_date_warning`, in Android's `strings_wallet.xml` files. Copy them; do not
  translate again.
- **In January**, `BR_RECOVERY_LAST_YEAR` and Android's `recoveryDateOptions` still get the new year
  by hand, together. The quarters follow the year list.
