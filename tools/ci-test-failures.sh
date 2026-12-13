#!/usr/bin/env bash
#
# Says, in a form a reader without admin rights can see, which tests failed.
#
# A red CI job is opaque from outside the repository: the job log answers 403 and the report
# artifacts 401. The one thing that stays public is the check-run annotations
# (GET /repos/{owner}/{repo}/check-runs/{job_id}/annotations), and the only annotation the
# nightly run carried was "Unable to connect to localhost/<unresolved>:32771" — which named
# neither the test nor the cause, and was not the failure. So this script makes the job emit
# the annotation itself: one `::error` per failed test, plus a row in the step summary.
#
# It reads the plain-text reports, `*/target/{surefire,failsafe}-reports/*.txt`, where a failed
# test is a line ending in `<<< FAILURE!` or `<<< ERROR!` followed by the exception. The
# per-class summary line also ends that way and starts with `Tests run:`; it is skipped.
#
# The cause is every line of the exception's message, up to the first stack frame or blank line,
# at most MAX_CAUSE_LINES of them. Only the first line used to be kept, and an AssertJ failure
# puts nothing on it but `java.lang.AssertionError: `, with the message on the lines below: the
# annotation named the test and said nothing about why it failed.
#
# It always exits 0. It runs in an `if: failure()` step inside a job that is already red, and
# must not replace Maven's verdict with its own. Finding nothing prints nothing: a job can be
# red for a reason that is not a test, and inventing a failure would be worse than silence.
#
# Reads the tree only. No build, no network.
#
#   bash tools/ci-test-failures.sh
#
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
export LC_ALL=C

# GitHub's workflow-command escaping: without it a '%' or a newline in an exception message
# truncates the annotation.
escape() {
    local s=$1
    s=${s//'%'/'%25'}
    s=${s//$'\r'/'%0D'}
    s=${s//$'\n'/'%0A'}
    printf '%s' "$s"
}

summary="${GITHUB_STEP_SUMMARY:-/dev/null}"
found=0
MAX_CAUSE_LINES=5

mapfile -t reports < <(
    find . \( -path '*/target/surefire-reports/*.txt' -o -path '*/target/failsafe-reports/*.txt' \) \
        -type f -print | sort
)

# One row in the summary and one annotation for the failure collected so far, if any.
report_failure() {
    [ "${#cause_lines[@]}" -gt 0 ] || return 0
    if [ "$found" = 0 ]; then
        {
            echo "## Failed tests"
            echo
            echo "| Test | Cause |"
            echo "|------|-------|"
        } >>"$summary"
    fi
    found=$(( found + 1 ))
    local name="${class##*.}#${method##*.}"
    local joined
    joined=$(printf '%s\n' "${cause_lines[@]}")
    # A table cell holds one line: the lines are joined with spaces, and a '|' is escaped
    local cell=${joined//$'\n'/ }
    cell=${cell//|/\\|}
    echo "| \`$name\` | \`$cell\` |" >>"$summary"
    echo "::error title=$(escape "$name")::$(escape "$joined")"
    cause_lines=()
}

for report in "${reports[@]}"; do
    class=""
    collecting=0
    method=""
    cause_lines=()
    while IFS= read -r line || [ -n "$line" ]; do
        trimmed=${line%"${line##*[![:space:]]}"}
        marker=0
        if [[ $line == *"<<< FAILURE!" || $line == *"<<< ERROR!" ]]; then
            marker=1
        fi
        if [ "$collecting" = 1 ]; then
            if [ "$marker" = 1 ] || [[ $line =~ ^[[:space:]]+at[[:space:]] ]] \
                    || { [ -z "$trimmed" ] && [ "${#cause_lines[@]}" -gt 0 ]; } \
                    || [ "${#cause_lines[@]}" -ge "$MAX_CAUSE_LINES" ]; then
                # The message ends at the first stack frame, blank line or next failure
                collecting=0
                report_failure
            else
                # A blank line before the message is skipped, as it always was
                if [ -n "$trimmed" ]; then
                    cause_lines+=("$trimmed")
                fi
                continue
            fi
        fi
        if [[ $line == "Test set: "* ]]; then
            class=${line#Test set: }
        elif [ "$marker" = 1 ] && [[ $line != "Tests run:"* ]]; then
            method=${line%%[[:space:]]*}
            collecting=1
        fi
    done <"$report"
    report_failure
done
