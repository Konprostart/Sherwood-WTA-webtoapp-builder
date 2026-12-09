package com.sherwood.wta.core.agent.tool.builtin

import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.frontend.RepoBridgeCommitFailureKind
import com.sherwood.wta.core.frontend.RepoBridgeCommitResult
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression for the push-diagnostic gap.
 *
 * A failed `GitOpenChangeRequest` previously described what went wrong but never named the
 * failure kind or the HTTP status, so an operator could not tell "the token was refused"
 * (HTTP 401/403) from "the request never left the device" (no HTTP call). The tool now
 * appends both.
 *
 * These are source-level tests of the reporter. They do not perform a GitHub operation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PublishFailureReportingTest {

    // The reporter is internal so the test asserts the real production text directly.
    private fun describe(failure: RepoBridgeCommitResult.Failure): String =
        GitOpenChangeRequestTool().descriptionOf(failure)

    @Test
    fun `an api failure names its kind and http status`() {
        val text = describe(
            RepoBridgeCommitResult.Failure(RepoBridgeCommitFailureKind.FORBIDDEN, "Forbidden", 403)
        )

        assertThat(text).contains("failure: FORBIDDEN")
        assertThat(text).contains("HTTP 403")
    }

    @Test
    fun `a pre-network failure says no http call was made`() {
        val text = describe(RepoBridgeCommitResult.Failure(RepoBridgeCommitFailureKind.NO_CHANGES))

        assertThat(text).contains("failure: NO_CHANGES")
        assertThat(text).contains("no HTTP call")
    }

    @Test
    fun `every kind renders without throwing and names itself`() {
        RepoBridgeCommitFailureKind.entries.forEach { kind ->
            val text = describe(RepoBridgeCommitResult.Failure(kind))

            assertThat(text).contains("failure: ${kind.name}")
        }
    }

    @Test
    fun `the message never carries request credentials`() {
        // The reporter only ever sees an enum, a status and a host-supplied message.
        val text = describe(
            RepoBridgeCommitResult.Failure(
                RepoBridgeCommitFailureKind.UNAUTHORIZED,
                "Bad credentials",
                401
            )
        )

        assertThat(text).doesNotContain("ghp_")
        assertThat(text).doesNotContain("Authorization")
        assertThat(text).doesNotContain("Bearer")
    }

    @Test
    fun `rate limiting is distinguishable from a permission refusal`() {
        val limited = describe(
            RepoBridgeCommitResult.Failure(RepoBridgeCommitFailureKind.RATE_LIMITED, null, 429)
        )
        val forbidden = describe(
            RepoBridgeCommitResult.Failure(RepoBridgeCommitFailureKind.FORBIDDEN, null, 403)
        )

        assertThat(limited).contains("RATE_LIMITED")
        assertThat(limited).contains("HTTP 429")
        assertThat(forbidden).contains("FORBIDDEN")
        assertThat(forbidden).contains("HTTP 403")
    }

    @Test
    fun `a host rejection keeps its message`() {
        val text = describe(
            RepoBridgeCommitResult.Failure(
                RepoBridgeCommitFailureKind.REMOTE_REJECTED,
                "tree sha does not match",
                422
            )
        )

        assertThat(text).contains("tree sha does not match")
        assertThat(text).contains("HTTP 422")
    }
}
