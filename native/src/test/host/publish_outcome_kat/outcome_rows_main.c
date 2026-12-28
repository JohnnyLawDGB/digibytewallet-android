// Prints BRPublishOutcomeOf, row by row, for the Kotlin mirror (core/sync/PublishOutcome.kt).
//
// The instrumented PublishOutcomeParityTest compares the two tables on a device, and androidTest runs in no CI
// job. So the C table is also written down once, in outcome_rows.txt beside this file: run.sh prints the rows
// from the header and fails when the file differs, and a Kotlin unit test (PublishOutcomeRowsParityTest, which
// every CI run executes) holds PublishOutcome.of to the same file. A change to either table that is not made in
// the other fails one of the two (PR 343 final review).
//
// One row per line: name, this platform's errno, BRPublishKind's number, shouldRetry, isTerminal.
#include <stdio.h>
#include <errno.h>

#include "BRPublishOutcome.h"

static void row(const char *name, int error)
{
    BRPublishOutcome o = BRPublishOutcomeOf(error);

    printf("%s %d %d %d %d\n", name, error, (int)o.kind, o.shouldRetry ? 1 : 0, o.isTerminal ? 1 : 0);
}

int main(void)
{
    row("ACCEPTED", 0);
    row("EINVAL", EINVAL);
    row("ENOTCONN", ENOTCONN);
    row("ETIMEDOUT", ETIMEDOUT);
    row("GATE", BR_SEND_GATE_EPUBLISH);
    row("ECANCELED", ECANCELED);
    row("OTHER", 999);
    return 0;
}
