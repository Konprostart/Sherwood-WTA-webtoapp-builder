package com.sherwood.wta.core.studio.git

/**
 * The one place that decides whether a pull request may be merged.
 *
 * Both merge paths — the agent's `GitMergePullRequest` tool and the Studio inbox button —
 * run this before calling a host. It exists because the two used to differ: the tool
 * compared nothing at all, and the UI button merged whatever the list row last showed.
 *
 * Two rules matter:
 *
 *  - A mismatch is a REFUSAL, never a silent substitution. The caller must not "correct"
 *    the expectation to the live value and carry on: that would merge a commit nobody
 *    reviewed.
 *  - This comparison runs against a freshly read pull request, but it is still not
 *    atomic. The merge call repeats the expected SHA to the host, which rejects it with a
 *    409 if the head moved in between. Neither check alone is sufficient.
 */
object MergeGuard {

    /**
     * What the user actually reviewed. Every field is required: an unverified merge is not
     * a supported outcome.
     */
    data class Expected(
        val repository: GitRepoRef,
        val number: Int,
        val headRef: String,
        val baseRef: String,
        val headSha: String
    )

    /** A refusal naming exactly which expectation failed. */
    data class Refusal(val reason: String)

    /**
     * Validates [live] against [expected].
     *
     * @param liveRepository the repository the caller believes it is acting on; identity is
     *   checked first so a wrong repo can never be excused by a coincidentally equal branch.
     * @return null when the merge may proceed, otherwise the reason it may not.
     */
    fun check(
        expected: Expected,
        liveRepository: GitRepoRef,
        livePull: GitChangeRequest,
        liveHeadSha: String
    ): Refusal? {
        if (liveRepository != expected.repository) {
            return Refusal(
                "repository changed: expected '${expected.repository}', " +
                    "acting on '$liveRepository'. Nothing was merged."
            )
        }
        if (livePull.number != expected.number) {
            return Refusal(
                "pull request changed: expected #${expected.number}, " +
                    "found #${livePull.number}. Nothing was merged."
            )
        }
        if (livePull.merged) {
            return Refusal("#${expected.number} is already merged.")
        }
        if (livePull.headRef != expected.headRef) {
            return Refusal(
                "head branch changed since review (expected '${expected.headRef}', " +
                    "remote now '${livePull.headRef}'). Nothing was merged."
            )
        }
        if (livePull.baseRef != expected.baseRef) {
            return Refusal(
                "base branch changed since review (expected '${expected.baseRef}', " +
                    "remote now '${livePull.baseRef}'). Nothing was merged."
            )
        }
        if (!liveHeadSha.equals(expected.headSha, ignoreCase = true)) {
            return Refusal(
                "head commit changed since review (expected '${expected.headSha.take(12)}', " +
                    "remote now '${liveHeadSha.take(12)}'). Nothing was merged."
            )
        }
        return null
    }
}
