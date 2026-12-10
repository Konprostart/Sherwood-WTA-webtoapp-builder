package com.sherwood.wta.core.agent.permission

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
        // prompter's existing timeout. Here we assert it is never delivered at all.
        val prompter = PermissionPrompter()
        val delivered = CompletableDeferred<PermissionRequest>()
        // yield the dispatcher so the collector is actually subscribed before enqueuing;
        // otherwise "nothing was delivered" would be vacuously true.
        val collector = async {
            prompter.requests.collect { delivered.complete(it) }
        }
        kotlinx.coroutines.yield()

        prompter.enqueueForTest(request("perm-dropped", "session-old"))
        prompter.discardPendingFor("session-new")

        // Nothing is queued for the collector, so it stays suspended.
        kotlinx.coroutines.delay(200)
        assertThat(delivered.isCompleted).isFalse()
        collector.cancel()
    }
}
