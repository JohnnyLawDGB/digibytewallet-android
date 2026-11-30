// Host KAT for BRStrandedSend.h -- the stranded-send sweep's decision.
//
// Carries Android's StrandedSendSelectorTest.kt case for case (same heights, attempt counts and
// times). The Kotlin tests feed the rule through its row parser; the parser stays on Android
// (the row text is the JNI's format), so each case here starts from what the parser hands the
// rule: listed or not, the listed height (0 = unreadable), and whether the listing is full.
//
// The plan_* cases are the ancestors-first rule (TX-QUEUE): what one sweep publishes and in what
// order, from each re-published send's ancestry as the wallet gives it (BRWalletUnconfirmedAncestry;
// the walk itself is unconfirmed_ancestry_kat). The sweep is modelled as Android runs it: the sends in
// txid order, one BRStrandedPlanAddGroup per send whose decision is REPUBLISH.
//
// Built four times by run.sh:
//   -DSTRANDED_SEND_UNFIXED       the sweep before the rule; every RED case fails
//   -DSTRANDED_PLAN_FIT_UNFIXED   a group left out for room answered like one already in the plan,
//                                 so its attempt is counted; every FIT_RED case fails
//   -DSTRANDED_ANCESTORS_UNFIXED  the sweep before ancestors-first (each send alone, in txid order,
//                                 a wait each); every ANCESTOR_RED case fails
//   (default)                     the shipped rule; every case passes

#include "BRStrandedSend.h"
#include <stdio.h>
#include <string.h>

static int g_failed = 0;

static void result(const char *name, int pass, const char *detail)
{
    if (! pass) {
        printf("FAIL: %s%s%s\n", name, detail ? ": " : "", detail ? detail : "");
        g_failed = 1;
    }
    printf("RESULT %s %s\n", name, pass ? "pass" : "fail");
}

static const char *name(BRStrandedAction a)
{
    switch (a) {
    case BRStrandedRepublish: return "REPUBLISH";
    case BRStrandedHold: return "HOLD";
    case BRStrandedSettleConfirmed: return "SETTLE_CONFIRMED";
    case BRStrandedSettleAgedOut: return "SETTLE_AGED_OUT";
    case BRStrandedSettleGaveUp: return "SETTLE_GAVE_UP";
    }
    return "?";
}

#define NOW 1790000000000LL   // the Kotlin tests' clock

// The rule's constants as Kotlin spells them (StrandedSendSelector.kt), NOT the header's macros:
// a case written against BR_STRANDED_* passes whatever value the header gives them, so a changed
// constant would drift from Android unseen.
#define KT_DETAILS_WINDOW 100u          // DETAILS_WINDOW = 100
#define KT_MAX_ATTEMPTS   3u            // MAX_ATTEMPTS = 3
#define KT_HOLD_MS        3600000LL     // HOLD_MS = 60 * 60 * 1000L

// A txid whose every byte is tag: the sweep's txid order is then the order of the tags.
static UInt256 id(uint8_t tag)
{
    UInt256 h;
    memset(h.u8, tag, sizeof(h.u8));
    return h;
}

// Whether the plan is exactly the transactions tagged tags[0..n-1], in that order, and takes its
// waits after exactly the steps flagged in waits[].
static int planIs(const BRStrandedPublishStep *plan, size_t count, const uint8_t *tags, const int *waits, size_t n)
{
    if (count != n) return 0;
    for (size_t i = 0; i < n; i++) {
        if (! UInt256Eq(plan[i].txHash, id(tags[i])) || (plan[i].waitAfter != 0) != (waits[i] != 0)) return 0;
    }
    return 1;
}

static const char *planText(const BRStrandedPublishStep *plan, size_t count, char *buf, size_t len)
{
    size_t at = 0;
    buf[0] = 0;
    for (size_t i = 0; i < count && at + 8 < len; i++) {
        at += (size_t)snprintf(buf + at, len - at, "%s%02x%s", i ? " " : "", plan[i].txHash.u8[0], plan[i].waitAfter ? "+wait" : "");
    }
    return buf;
}

// One group offered to the plan; the plan's count afterwards, as the sweep carries it.
static size_t add(BRStrandedPublishStep *plan, size_t count, size_t cap, const UInt256 *ancestry, size_t n)
{
    (void)BRStrandedPlanAddGroup(plan, &count, cap, ancestry, n);
    return count;
}

static const char *groupName(BRStrandedGroupResult r)
{
    switch (r) {
    case BRStrandedGroupAdded: return "ADDED";
    case BRStrandedGroupAlreadyThere: return "ALREADY_THERE";
    case BRStrandedGroupDidNotFit: return "DID_NOT_FIT";
    case BRStrandedGroupEmpty: return "EMPTY";
    }
    return "?";
}

static void planCases(void)
{
    char why[300], txt[200];
    BRStrandedPublishStep plan[32];
    size_t n;

    // The sweep's buffer for one group, as a literal: a send and the 24 ancestors a node takes.
    result("plan_group_max_is_25", BR_STRANDED_GROUP_MAX == 25u, NULL);

    // A child whose txid sorts before its parent's, both due this sweep. Txid order publishes the
    // child first, and a node that lacks the parent holds it as an orphan. The plan: the parent,
    // then the child, one wait after the pair; the parent's own turn then adds nothing and no wait.
    {
        UInt256 child[2] = { id(0x22), id(0x11) };   // the ancestry of 0x11: its parent 0x22, then itself
        UInt256 parent[1] = { id(0x22) };
        uint8_t want[2] = { 0x22, 0x11 }; int waits[2] = { 0, 1 };
        n = add(plan, 0, 32, child, 2);     // txid 0x11 first
        n = add(plan, n, 32, parent, 1);    // then txid 0x22
        snprintf(why, sizeof(why), "plan: %s", planText(plan, n, txt, sizeof(txt)));
        result("plan_parent_before_child_whatever_the_txid_order",
               planIs(plan, n, want, waits, 2) && BRStrandedPlanWaits(plan, n) == 1, why);
    }

    // A parent on its hourly hold (three tries made, the last ten minutes ago) is not among the
    // sends this sweep re-publishes; its child is. The parent still goes out, first. A parent with
    // no record at all (a send made on another device) reaches the plan the same way.
    {
        BRStrandedAction held = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, KT_MAX_ATTEMPTS, NOW - 600000, NOW);
        BRStrandedAction due = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, 0, 0, NOW);
        UInt256 child[2] = { id(0x11), id(0x22) };   // parent 0x11 (held), the child 0x22
        uint8_t want[2] = { 0x11, 0x22 }; int waits[2] = { 0, 1 };
        n = 0;
        if (held == BRStrandedRepublish) { UInt256 p[1] = { id(0x11) }; n = add(plan, n, 32, p, 1); }
        if (due == BRStrandedRepublish) n = add(plan, n, 32, child, 2);
        snprintf(why, sizeof(why), "parent %s, child %s, plan: %s", name(held), name(due), planText(plan, n, txt, sizeof(txt)));
        result("plan_parent_on_its_hourly_hold_still_goes_first",
               held == BRStrandedHold && due == BRStrandedRepublish && planIs(plan, n, want, waits, 2), why);
    }

    // A train of four, all due, whose txids run against their order: one group, one wait.
    {
        // the train is 0x44 <- 0x33 <- 0x22 <- 0x11 (0x44 the oldest); the sweep takes 0x11 first
        UInt256 a11[4] = { id(0x44), id(0x33), id(0x22), id(0x11) };
        UInt256 a22[3] = { id(0x44), id(0x33), id(0x22) };
        UInt256 a33[2] = { id(0x44), id(0x33) };
        UInt256 a44[1] = { id(0x44) };
        uint8_t want[4] = { 0x44, 0x33, 0x22, 0x11 }; int waits[4] = { 0, 0, 0, 1 };
        n = add(plan, 0, 32, a11, 4);
        n = add(plan, n, 32, a22, 3);
        n = add(plan, n, 32, a33, 2);
        n = add(plan, n, 32, a44, 1);
        snprintf(why, sizeof(why), "plan: %s (%zu waits)", planText(plan, n, txt, sizeof(txt)), BRStrandedPlanWaits(plan, n));
        result("plan_one_wait_for_the_group", planIs(plan, n, want, waits, 4) && BRStrandedPlanWaits(plan, n) == 1, why);
    }

    // Two sends on one unconfirmed parent: the parent is published once, before both; each group
    // that published something takes its wait.
    {
        UInt256 c1[2] = { id(0x33), id(0x11) };
        UInt256 c2[2] = { id(0x33), id(0x22) };
        UInt256 p[1] = { id(0x33) };
        uint8_t want[3] = { 0x33, 0x11, 0x22 }; int waits[3] = { 0, 1, 1 };
        n = add(plan, 0, 32, c1, 2);
        n = add(plan, n, 32, c2, 2);
        n = add(plan, n, 32, p, 1);
        snprintf(why, sizeof(why), "plan: %s", planText(plan, n, txt, sizeof(txt)));
        result("plan_shared_parent_published_once", planIs(plan, n, want, waits, 3), why);
    }

    // An ancestry the wallet could not give whole (a train longer than a node takes): its members
    // are the older part of the chain and are published as they are; the send is not among them.
    {
        UInt256 part[2] = { id(0x33), id(0x22) };   // the send, 0x11, is missing: not complete
        uint8_t want[2] = { 0x33, 0x22 }; int waits[2] = { 0, 1 };
        n = add(plan, 0, 32, part, 2);
        snprintf(why, sizeof(why), "plan: %s", planText(plan, n, txt, sizeof(txt)));
        result("plan_incomplete_ancestry_published_as_given", planIs(plan, n, want, waits, 2), why);
    }

    // A group that does not fit the plan adds nothing: never a part of it.
    {
        UInt256 first[1] = { id(0x55) };
        UInt256 pair[2] = { id(0x22), id(0x11) };
        uint8_t want[1] = { 0x55 }; int waits[1] = { 1 };
        n = add(plan, 0, 2, first, 1);
        n = add(plan, n, 2, pair, 2);
        snprintf(why, sizeof(why), "plan: %s", planText(plan, n, txt, sizeof(txt)));
        result("plan_group_that_does_not_fit_adds_nothing", planIs(plan, n, want, waits, 1), why);
    }

    // A transaction named twice in one ancestry is published once.
    {
        UInt256 twice[3] = { id(0x22), id(0x22), id(0x11) };
        uint8_t want[2] = { 0x22, 0x11 }; int waits[2] = { 0, 1 };
        n = add(plan, 0, 32, twice, 3);
        snprintf(why, sizeof(why), "plan: %s", planText(plan, n, txt, sizeof(txt)));
        result("plan_duplicate_in_a_group_published_once", planIs(plan, n, want, waits, 2), why);
    }

    // Nothing to add: an empty group or a missing one. The plan is left as it was, and the answer is
    // EMPTY: not an attempt.
    {
        UInt256 one[1] = { id(0x11) };
        uint8_t want[1] = { 0x11 }; int waits[1] = { 1 };
        size_t before;
        BRStrandedGroupResult r1, r2;
        n = add(plan, 0, 32, one, 1);
        before = n;
        r1 = BRStrandedPlanAddGroup(plan, &n, 32, one, 0);
        r2 = BRStrandedPlanAddGroup(plan, &n, 32, NULL, 1);
        snprintf(why, sizeof(why), "plan: %s, empty %s, missing %s", planText(plan, n, txt, sizeof(txt)), groupName(r1), groupName(r2));
        result("plan_nothing_to_add_leaves_the_plan",
               before == 1 && planIs(plan, n, want, waits, 1) && r1 == BRStrandedGroupEmpty && r2 == BRStrandedGroupEmpty &&
               ! BRStrandedGroupCountsAttempt(BRStrandedGroupEmpty) && BRStrandedPlanContains(plan, n, id(0x11)) &&
               ! BRStrandedPlanContains(plan, n, id(0x12)) && ! BRStrandedPlanContains(NULL, 3, id(0x11)) &&
               BRStrandedPlanWaits(NULL, 3) == 0, why);
    }

    // The answers that count an attempt: a group that was taken, and a group whose every
    // transaction was already in the plan (it goes out this sweep behind another send's group).
    {
        UInt256 child[2] = { id(0x22), id(0x11) };
        UInt256 parent[1] = { id(0x22) };
        BRStrandedGroupResult r1, r2;
        n = 0;
        r1 = BRStrandedPlanAddGroup(plan, &n, 32, child, 2);
        r2 = BRStrandedPlanAddGroup(plan, &n, 32, parent, 1);
        snprintf(why, sizeof(why), "child %s, parent %s, plan: %s", groupName(r1), groupName(r2), planText(plan, n, txt, sizeof(txt)));
        result("plan_taken_and_already_there_count_the_attempt",
               r1 == BRStrandedGroupAdded && BRStrandedGroupCountsAttempt(r1) && n == 2 &&
               BRStrandedGroupCountsAttempt(BRStrandedGroupAlreadyThere) && ! BRStrandedGroupCountsAttempt(BRStrandedGroupDidNotFit), why);
    }

    // A group left out for room is reported as such, the plan is as it was, and its send's attempt
    // is NOT counted: it was not published, and counting it would use up the turn of a send that,
    // in a fixed order, is left out every sweep. Here the plan is full (one step, capacity one).
    {
        UInt256 first[1] = { id(0x55) };
        UInt256 pair[2] = { id(0x22), id(0x11) };
        uint8_t want[1] = { 0x55 }; int waits[1] = { 1 };
        BRStrandedGroupResult r;
        n = add(plan, 0, 1, first, 1);
        r = BRStrandedPlanAddGroup(plan, &n, 1, pair, 2);
        snprintf(why, sizeof(why), "answer %s, counts %d, plan: %s", groupName(r), BRStrandedGroupCountsAttempt(r),
                 planText(plan, n, txt, sizeof(txt)));
        result("plan_group_that_does_not_fit_is_reported_and_not_counted",
               r == BRStrandedGroupDidNotFit && ! BRStrandedGroupCountsAttempt(r) && planIs(plan, n, want, waits, 1), why);
    }

    // A plan smaller than one group, with nothing in it: the answer is "did not fit", never "already
    // there" (nothing is there). So is the answer of a plan that does not exist.
    {
        UInt256 pair[2] = { id(0x22), id(0x11) };
        BRStrandedGroupResult r1, r2, r3;
        size_t none = 0, over = 5;
        n = 0;
        r1 = BRStrandedPlanAddGroup(plan, &n, 0, pair, 2);
        r2 = BRStrandedPlanAddGroup(NULL, &none, 32, pair, 2);
        r3 = BRStrandedPlanAddGroup(plan, &over, 4, pair, 2);
        snprintf(why, sizeof(why), "no room %s, no plan %s, count above capacity %s", groupName(r1), groupName(r2), groupName(r3));
        result("plan_smaller_than_a_group_did_not_fit_not_already_there",
               r1 == BRStrandedGroupDidNotFit && n == 0 && r2 == BRStrandedGroupDidNotFit && none == 0 &&
               r3 == BRStrandedGroupDidNotFit && over == 5 &&
               BRStrandedPlanAddGroup(plan, NULL, 32, pair, 2) == BRStrandedGroupDidNotFit, why);
    }
}

int main(void)
{
    char why[200];
    BRStrandedAction a, b, c;

    planCases();

    // The heights of the Kotlin tests' rows: a confirmed asset send (24,082,399), the sentinel.
    // "the exact confirmed asset-send row parses as confirmed at its height"
    result("heights_classify",
           BRStrandedHeightIsConfirmed(24082399) && BRStrandedHeightIsConfirmed(24082557) &&
           ! BRStrandedHeightIsConfirmed(TX_UNCONFIRMED) && ! BRStrandedHeightIsConfirmed(0) &&
           ! BRStrandedHeightIsConfirmed((uint32_t)TX_UNCONFIRMED + 1u), NULL);

    // "a send listed at a confirmed height is settled, not re-published"
    a = BRStrandedSendDecide(1, 24082399, BRStrandedListingIsFull(10, 9), 0, 0, NOW);
    snprintf(why, sizeof(why), "got %s", name(a));
    result("confirmed_listed_settles", a == BRStrandedSettleConfirmed && BRStrandedActionSettles(a), why);

    // "a send listed at the unconfirmed sentinel is re-published"
    a = BRStrandedSendDecide(1, TX_UNCONFIRMED, BRStrandedListingIsFull(10, 9), 0, 0, NOW);
    snprintf(why, sizeof(why), "got %s", name(a));
    result("sentinel_listed_republishes", a == BRStrandedRepublish && ! BRStrandedActionSettles(a), why);

    // "a send absent from a full window has aged out of it and is settled": zero re-publishes.
    a = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(KT_DETAILS_WINDOW, KT_DETAILS_WINDOW), 0, 0, NOW);
    snprintf(why, sizeof(why), "got %s", name(a));
    result("absent_from_full_window_aged_out", a == BRStrandedSettleAgedOut && BRStrandedActionSettles(a), why);

    // An absent send in a full window is aged out whatever its attempt count: Kotlin's decide()
    // tests `details.full` before `tried.count` (StrandedSendSelector.kt:119-120), so a send tried
    // once, or up to the cap, is still SETTLE_AGED_OUT, never REPUBLISH or SETTLE_GAVE_UP.
    a = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(KT_DETAILS_WINDOW, 1), 1, NOW - 90000, NOW);
    b = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(KT_DETAILS_WINDOW, 1), KT_MAX_ATTEMPTS, NOW - 90000, NOW);
    snprintf(why, sizeof(why), "tried once %s, tried %u times %s", name(a), KT_MAX_ATTEMPTS, name(b));
    result("absent_from_full_window_aged_out_after_attempts",
           a == BRStrandedSettleAgedOut && b == BRStrandedSettleAgedOut, why);

    // "a send absent from a window that is not full is tried a bounded number of times"
    {
        int ok = 1; uint32_t n;
        for (n = 0; n < KT_MAX_ATTEMPTS; n++)
            if (BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(10, 10), n, NOW - 90000, NOW) != BRStrandedRepublish) ok = 0;
        a = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(10, 10), KT_MAX_ATTEMPTS, NOW - 90000, NOW);
        snprintf(why, sizeof(why), "first %u tries %s, then %s", KT_MAX_ATTEMPTS, ok ? "REPUBLISH" : "not all REPUBLISH", name(a));
        result("absent_tried_then_given_up", ok && a == BRStrandedSettleGaveUp && BRStrandedActionSettles(a), why);
    }

    // "an unconfirmed send is held after the attempt cap and tried again after the hold"
    a = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, KT_MAX_ATTEMPTS, NOW - 90000, NOW);
    b = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, KT_MAX_ATTEMPTS, NOW - KT_HOLD_MS, NOW);
    snprintf(why, sizeof(why), "capped %s, hold over %s", name(a), name(b));
    result("unconfirmed_held_then_retried", a == BRStrandedHold && ! BRStrandedActionSettles(a) && b == BRStrandedRepublish, why);

    // "a malformed row neither throws nor makes the other rows unconfirmed": a row whose height
    // cannot be read is listed at 0, tried, then held like any unconfirmed send; never given up.
    a = BRStrandedSendDecide(1, 0, 0, 0, 0, NOW);
    b = BRStrandedSendDecide(1, 0, 0, KT_MAX_ATTEMPTS, NOW, NOW);
    snprintf(why, sizeof(why), "first %s, capped %s", name(a), name(b));
    result("unreadable_height_tried_then_held", a == BRStrandedRepublish && b == BRStrandedHold, why);

    // "a send absent from a full window of unconfirmed rows is re-published, not aged out"
    a = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(KT_DETAILS_WINDOW, 0), 0, 0, NOW);
    b = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(KT_DETAILS_WINDOW, 0), KT_MAX_ATTEMPTS, NOW, NOW);
    snprintf(why, sizeof(why), "full=%d, first %s, capped %s", BRStrandedListingIsFull(KT_DETAILS_WINDOW, 0), name(a), name(b));
    result("all_unconfirmed_window_not_full",
           ! BRStrandedListingIsFull(KT_DETAILS_WINDOW, 0) && a == BRStrandedRepublish && b == BRStrandedSettleGaveUp, why);

    // "one confirmed row anchors a full window, and an absent send is aged out"
    a = BRStrandedSendDecide(0, 0, BRStrandedListingIsFull(KT_DETAILS_WINDOW, 1), 0, 0, NOW);
    snprintf(why, sizeof(why), "full=%d, got %s", BRStrandedListingIsFull(KT_DETAILS_WINDOW, 1), name(a));
    result("one_confirmed_row_anchors_full", BRStrandedListingIsFull(KT_DETAILS_WINDOW, 1) && a == BRStrandedSettleAgedOut, why);

    // Beyond the Kotlin tests: the window bound itself, and the clock edges.
    result("window_bound",
           ! BRStrandedListingIsFull(KT_DETAILS_WINDOW - 1, KT_DETAILS_WINDOW - 1) &&
           BRStrandedListingIsFull(KT_DETAILS_WINDOW + 5, 1), NULL);
    a = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, KT_MAX_ATTEMPTS, NOW - KT_HOLD_MS + 1, NOW);
    b = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, KT_MAX_ATTEMPTS, NOW + 5000, NOW);   // clock went back
    c = BRStrandedSendDecide(1, TX_UNCONFIRMED, 0, KT_MAX_ATTEMPTS - 1, NOW, NOW);     // under the cap
    snprintf(why, sizeof(why), "1 ms short %s, clock back %s, under cap %s", name(a), name(b), name(c));
    result("hold_edges", a == BRStrandedHold && b == BRStrandedHold && c == BRStrandedRepublish, why);

    // A held send the core marks invalid is conflicted: it is not re-published, and since 4.1.2 it
    // is removed only once that verdict has held through the refusal hold (BRStrandedRefusalHold,
    // Android InvalidSendRemoval.kt; refusal_hold_kat covers the hold). A held valid one and one
    // the wallet does not hold are not conflicted (BRWalletTransactionIsValid reads 1 for those).
    result("conflicted_only_when_held_and_invalid",
           BRStrandedSendIsConflicted(1, 0) && ! BRStrandedSendIsConflicted(1, 1) && ! BRStrandedSendIsConflicted(0, 1) &&
           ! BRStrandedSendIsConflicted(0, 0), NULL);

    if (! g_failed) printf("ALL PASS\n");
    return g_failed;
}
