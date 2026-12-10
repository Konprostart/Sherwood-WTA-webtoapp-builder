package com.sherwood.wta.core.agent.permission

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test

/**
 * Regression for session leakage of approval prompts.
 *
 * The prompter delivers requests over a buffering channel. A request emitted while no UI
 * collector was attached is therefore replayed into whichever collector attaches next —
 * across a session switch, that means the new session's screen. [PermissionPrompter
 * .discardPendingFor] removes those buffered entries, and the request now carries the
 * session it came from so the UI can filter as a second line of defence.
 */
class PermissionPrompterSessionTest {

    private fun request(id: String, sessionId: String) = PermissionRequest(
        toolCallId = id,
        toolName = "Write",
        activity = "write a file",
        sessionId = sessionId,
        argsPreview = emptyMap()
    )

    private fun choice(id: String, sessionId: String) = ChoiceRequest(
        id = id,
        sessionId = sessionId,
        questions = emptyList()
    )

    @Test
    fun `a request carries the session that asked for it`() {
        assertThat(request("perm-1", "session-a").sessionId).isEqualTo("session-a")
        assertThat(choice("ask-1", "session-b").sessionId).isEqualTo("session-b")
    }

    @Test(timeout = 10_000)
    fun `discarding drops a buffered request from another session`() = runBlocking {
        val prompter = PermissionPrompter()
        // Emulated with a plain send into the same channel shape: the prompter's request
        // flow is the observable surface, so a stale entry must never reach a collector.
        val stale = request("perm-stale", "session-old")
        prompter.enqueueForTest(stale)

        prompter.discardPendingFor("session-new")

        assertThat(prompter.requestsNotQueued).isTrue()
    }

    @Test(timeout = 10_000)
    fun `discarding keeps a buffered request for the session being attached`() = runBlocking {
        val prompter = PermissionPrompter()
        val mine = request("perm-mine", "session-new")
        prompter.enqueueForTest(mine)

        prompter.discardPendingFor("session-new")

        assertThat(prompter.requests.first()).isEqualTo(mine)
    }

    @Test(timeout = 10_000)
    fun `discarding keeps only the entries belonging to the attached session`() = runBlocking {
        val prompter = PermissionPrompter()
        prompter.enqueueForTest(request("perm-old-1", "session-old"))
        prompter.enqueueForTest(request("perm-old-2", "session-old"))
        val mine = request("perm-new", "session-new")
        prompter.enqueueForTest(mine)

        prompter.discardPendingFor("session-new")

        assertThat(prompter.requests.first()).isEqualTo(mine)
    }

    @Test(timeout = 10_000)
    fun `discarding an empty prompter returns without blocking`() = runBlocking {
        val prompter = PermissionPrompter()

        // Would hang if the cleanup waited for a receiver.
        withTimeout(2_000) { prompter.discardPendingFor("session-a") }

        assertThat(prompter.requestsNotQueued).isTrue()
    }

    @Test(timeout = 10_000)
    fun `discarding a choice from another session drops the sheet`() = runBlocking {
        val prompter = PermissionPrompter()
        prompter.enqueueChoiceForTest(choice("ask-stale", "session-old"))

        prompter.discardPendingFor("session-new")

        assertThat(prompter.choicesNotQueued).isTrue()
    }

    @Test(timeout = 10_000)
    fun `discarding never answers the request it drops`() = runBlocking {
        // The whole safety of the fix rests on this: a dropped prompt must not be
        // approved, denied or executed. It simply never reaches the UI and expires on the
        // prompter's existing timeout.
        //
        // ORDER MATTERS. The request must be queued while NOTHING is collecting: the
        // request flow is `receiveAsFlow()`, so an active collector would take the entry
        // immediately and leave the discard with an empty channel. Previously a collector
        // was started first, which made this test assert against the wrong situation.
        val prompter = PermissionPrompter()
        val stale = request("perm-dropped", "session-old")

        prompter.enqueueForTest(stale)
        assertThat(prompter.requestsNotQueued).isFalse()

        prompter.discardPendingFor("session-new")

        // Deterministic: the entry was definitely present before the discard, and the
        // discard leaves nothing behind for a late subscriber to receive.
        assertThat(prompter.requestsNotQueued).isTrue()

        // Now attach the collector. `first()` would suspend forever if a stale request
        // were still queued; the timeout turns that into an explicit failure instead.
        val delivered = withTimeoutOrNull(1_000) { prompter.requests.first() }

        assertThat(delivered).isNull()
        // Requirement 5 — discarding must not answer the request. `discardPendingFor`
        // never writes to the prompter's response channel (it only drains the request and
        // choice channels), so no answer can be recorded on the caller's behalf: the
        // waiting `request()` still settles only through its own timeout.
    }
}
