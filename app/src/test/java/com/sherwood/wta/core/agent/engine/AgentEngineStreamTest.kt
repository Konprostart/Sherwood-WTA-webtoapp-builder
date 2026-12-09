package com.sherwood.wta.core.agent.engine

import androidx.test.core.app.ApplicationProvider
import com.sherwood.wta.core.agent.files.ProjectFileManager
import com.sherwood.wta.core.agent.llm.ChatRequest
import com.sherwood.wta.core.agent.llm.FinishReason
import com.sherwood.wta.core.agent.llm.LlmEvent
import com.sherwood.wta.core.agent.llm.LlmGateway
import com.sherwood.wta.core.agent.permission.PermissionChecker
import com.sherwood.wta.core.agent.permission.PermissionPrompter
import com.sherwood.wta.core.agent.todo.TodoManager
import com.sherwood.wta.core.i18n.Strings
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolRegistry
import com.sherwood.wta.data.dao.WebAppDao
import com.sherwood.wta.data.dao.WebAppStartupCandidate
import com.sherwood.wta.data.dao.WebAppSummary
import com.sherwood.wta.core.ai.ApiKeyRotation
import com.sherwood.wta.core.ai.LimitScope
import com.sherwood.wta.data.model.AiModel
import com.sherwood.wta.data.model.AiProvider
import com.sherwood.wta.data.model.ApiKeyConfig
import com.sherwood.wta.data.model.AppType
import com.sherwood.wta.data.model.ModelCapability
import com.sherwood.wta.data.model.SavedModel
import com.sherwood.wta.data.model.WebApp
import com.sherwood.wta.data.repository.WebAppRepository
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end regression tests for the agent turn loop. The #742 collector
 * re-subscribed the cold gateway flow per event, so a turn never received any
 * content (UI stuck on "thinking") while the provider was spammed with
 * duplicate requests. The gateway fake below is a cold callbackFlow just like
 * the real providers and counts how many times its producer runs.
 */
@RunWith(RobolectricTestRunner::class)
class AgentEngineStreamTest {

    @Test(timeout = 15_000)
    fun `a turn subscribes the LLM stream exactly once and completes`() = runBlocking {
        val producerRuns = AtomicInteger(0)
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                producerRuns.incrementAndGet()
                trySend(LlmEvent.Started)
                trySend(LlmEvent.TextDelta("Hello"))
                trySend(LlmEvent.TextDelta(", world"))
                trySend(LlmEvent.Done(FinishReason.STOP))
                close() // real providers close right after the terminal event
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        assertEquals("one request attempt must subscribe the stream once", 1, producerRuns.get())
        assertEquals("Hello, world", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.delta })
        // The accumulated buffer must grow monotonically — #749 briefly rebuilt it per
        // delta, leaving only the newest fragment (body streamed in replacing chunks
        // and the persisted message ended up one token long).
        assertEquals(
            "the last delta must carry the FULL accumulated text",
            "Hello, world",
            events.filterIsInstance<AgentEvent.TextDelta>().last().accumulated
        )
        val completed = events.last()
        assertTrue(completed is AgentEvent.Completed)
        assertEquals("Hello, world", (completed as AgentEvent.Completed).summary)
    }

    /**
     * Thinking arrives first and anchors a TH marker in the accumulated text; body
     * deltas must append AFTER the marker, keeping both intact across the stream.
     */
    @Test(timeout = 15_000)
    fun `thinking marker and body text accumulate into one interleaved buffer`() = runBlocking {
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                trySend(LlmEvent.Started)
                trySend(LlmEvent.ThinkingDelta("let me think"))
                trySend(LlmEvent.TextDelta("Hello"))
                trySend(LlmEvent.TextDelta(", "))
                trySend(LlmEvent.TextDelta("world"))
                trySend(LlmEvent.Done(FinishReason.STOP))
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        val last = events.filterIsInstance<AgentEvent.TextDelta>().last()
        assertEquals(
            "marker must survive the body deltas that follow it",
            "\u2063TH:th-turn-1\u2063Hello, world",
            last.accumulated
        )
    }

    /**
     * A tool call that follows streamed prose must not truncate that prose: the TC
     * marker is appended after it in the accumulated text.
     */
    @Test(timeout = 15_000)
    fun `prose before a tool call marker is not truncated`() = runBlocking {
        val producerRuns = AtomicInteger(0)
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                if (producerRuns.incrementAndGet() == 1) {
                    trySend(LlmEvent.Started)
                    trySend(LlmEvent.TextDelta("before the call"))
                    trySend(LlmEvent.ToolCallBegin("call_1", "noop"))
                    trySend(LlmEvent.ToolCallEnd("call_1", "noop", "{}"))
                    trySend(LlmEvent.Done(FinishReason.TOOL_CALLS))
                } else {
                    trySend(LlmEvent.Started)
                    trySend(LlmEvent.TextDelta("done"))
                    trySend(LlmEvent.Done(FinishReason.STOP))
                }
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        val firstStreamAccumulated = events.filterIsInstance<AgentEvent.TextDelta>()
            .first { it.accumulated.contains("TC:call_1") }
            .accumulated
        assertTrue(
            "the marker event must still carry the prose that preceded it",
            firstStreamAccumulated.startsWith("before the call\u2063TC:call_1\u2063")
        )
    }

    @Test(timeout = 15_000)
    fun `recoverable stream error retries with a fresh request`() = runBlocking {
        val producerRuns = AtomicInteger(0)
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                val attempt = producerRuns.incrementAndGet()
                trySend(LlmEvent.Started)
                if (attempt == 1) {
                    trySend(LlmEvent.Error("stream interrupted", recoverable = true))
                } else {
                    trySend(LlmEvent.TextDelta("recovered"))
                    trySend(LlmEvent.Done(FinishReason.STOP))
                }
                close() // real providers close right after the terminal event
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        assertEquals("the retry must re-request through the gateway", 2, producerRuns.get())
        assertTrue(events.filterIsInstance<AgentEvent.Notice>().isNotEmpty())
        assertTrue(events.filterIsInstance<AgentEvent.TextDelta>().any { it.delta == "recovered" })
        assertTrue(events.last() is AgentEvent.Completed)
    }

    /**
     * A stream that opens, completes with zero deltas, and closes is a distinct
     * outcome from a request error. The Completed summary must say so explicitly —
     * an empty summary previously made the whole turn vanish (nothing persisted).
     */
    @Test(timeout = 15_000)
    fun `an empty stream completes with an explicit empty-response summary`() = runBlocking {
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                trySend(LlmEvent.Started)
                trySend(LlmEvent.Done(FinishReason.STOP))
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        val completed = events.last()
        assertTrue(completed is AgentEvent.Completed)
        assertEquals(
            com.sherwood.wta.core.i18n.Strings.agentEmptyResponse,
            (completed as AgentEvent.Completed).summary
        )
    }

    /**
     * A hard (non-recoverable) stream error must fail the turn with the provider's
     * message — the UI and the session both rely on this message being present.
     */
    @Test(timeout = 15_000)
    fun `a hard stream error fails the turn with the provider message`() = runBlocking {
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                trySend(LlmEvent.Started)
                trySend(LlmEvent.Error("API key invalid or expired (401)"))
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        val failed = events.last()
        assertTrue(failed is AgentEvent.Failed)
        assertEquals("API key invalid or expired (401)", (failed as AgentEvent.Failed).message)
    }

    @Test(timeout = 15_000)
    fun `a rate-limited key switches to the next one without waiting out a long cooldown`() = runBlocking {
        val keyA = ApiKeyConfig(id = "a", provider = AiProvider.GOOGLE, apiKey = "key-a-1111")
        val keyB = ApiKeyConfig(id = "b", provider = AiProvider.GOOGLE, apiKey = "key-b-2222")
        val seen = mutableListOf<String>()
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                seen += req.apiKey.id
                trySend(LlmEvent.Started)
                if (req.apiKey.id == "a") {
                    trySend(LlmEvent.TextDelta("partial"))
                    trySend(LlmEvent.Error(
                        "Rate limited (429)",
                        recoverable = true,
                        retryAfterMs = 86_000_000,
                        httpCode = 429,
                        limitScope = LimitScope.MODEL
                    ))
                } else {
                    trySend(LlmEvent.TextDelta("ok"))
                    trySend(LlmEvent.Done(FinishReason.STOP))
                }
                close()
                awaitClose { }
            }
        }

        val events = AgentEngine(
            gateway,
            PermissionChecker(PermissionPrompter()),
            keyRotation = ApiKeyRotation()
        ).run(input(key = keyA, pool = listOf(keyA, keyB))).toList(mutableListOf())

        assertEquals(listOf("a", "b"), seen)
        assertTrue(events.filterIsInstance<AgentEvent.Notice>().any {
            it.message.contains("2222")
        })
        val completed = events.last()
        assertTrue(completed is AgentEvent.Completed)
        assertEquals("ok", (completed as AgentEvent.Completed).summary)
        assertEquals(
            "ok",
            events.filterIsInstance<AgentEvent.TextDelta>().last().accumulated
        )
    }

    @Test(timeout = 20_000)
    fun `exhausted length continuations flag the completion as truncated`() = runBlocking {
        // One turn, four LENGTH responses. The engine continues up to three times
        // (`maxContinuations` in AgentEngine), so the fourth exhausts the budget and the
        // turn ends with an ordinary Completed that must carry the truncation flag.
        val attempt = AtomicInteger(0)
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                val n = attempt.incrementAndGet()
                val letter = when (n) {
                    1 -> "a"
                    2 -> "b"
                    3 -> "c"
                    else -> "d"
                }
                trySend(LlmEvent.Started)
                trySend(LlmEvent.TextDelta(letter))
                trySend(LlmEvent.Done(FinishReason.LENGTH))
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        assertEquals("four attempts: three continuations plus the exhausted one", 4, attempt.get())

        val notices = events.filterIsInstance<AgentEvent.Notice>().map { it.message }
        assertEquals(
            "one continuation notice per permitted retry",
            3,
            notices.count { it == Strings.agentContinuing }
        )
        // The warning used to travel as a transient Notice, which the Completed event
        // immediately overwrote in the ViewModel and the snackbar then dismissed. It is
        // now a property of the completion itself, so it cannot be lost that way.
        val completed = events.last()
        assertTrue("turn must complete", completed is AgentEvent.Completed)
        completed as AgentEvent.Completed
        assertTrue(
            "exhausted LENGTH budget must mark the summary as truncated",
            completed.summaryTruncated
        )
        assertEquals("abcd", completed.summary)
    }

    /**
     * The truncation flag is TURN-level: it must survive later tool rounds of the same
     * turn and still be set on a Completed that arrives after the final response came
     * back with a clean STOP. Deriving the flag from the last finishReason would report
     * `false` here even though the transcript really was cut off.
     */
    @Test(timeout = 20_000)
    fun `truncation survives a later tool round that completes cleanly`() = runBlocking {
        val attempt = AtomicInteger(0)
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                val n = attempt.incrementAndGet()
                trySend(LlmEvent.Started)
                when (n) {
                    1 -> {
                        trySend(LlmEvent.TextDelta("a"))
                        trySend(LlmEvent.Done(FinishReason.LENGTH))
                    }
                    2 -> {
                        trySend(LlmEvent.TextDelta("b"))
                        trySend(LlmEvent.Done(FinishReason.LENGTH))
                    }
                    3 -> {
                        trySend(LlmEvent.TextDelta("c"))
                        trySend(LlmEvent.Done(FinishReason.LENGTH))
                    }
                    // Fourth response: spent budget, prose AND a tool call.
                    4 -> {
                        trySend(LlmEvent.TextDelta("d"))
                        trySend(LlmEvent.ToolCallBegin("call_1", "noop"))
                        trySend(LlmEvent.ToolCallEnd("call_1", "noop", "{}"))
                        trySend(LlmEvent.Done(FinishReason.LENGTH))
                    }
                    else -> {
                        trySend(LlmEvent.TextDelta("finish"))
                        trySend(LlmEvent.Done(FinishReason.STOP))
                    }
                }
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        assertEquals("five streams: three continuations, the spent one, one tool round", 5, attempt.get())
        assertTrue(
            "the tool call must actually execute in its own round",
            events.any { it is AgentEvent.ToolFinished && it.name == "noop" }
        )

        val completed = events.last()
        assertTrue("turn must complete", completed is AgentEvent.Completed)
        completed as AgentEvent.Completed
        assertEquals("one executed tool call is counted", 1, completed.toolCallCount)
        assertTrue(
            "the final round ended in STOP, but the turn was truncated earlier",
            completed.summaryTruncated
        )
    }

    @Test(timeout = 15_000)
    fun `a clean stop is not flagged as truncated`() = runBlocking {
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                trySend(LlmEvent.Started)
                trySend(LlmEvent.TextDelta("complete answer"))
                trySend(LlmEvent.Done(FinishReason.STOP))
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        val completed = events.last() as AgentEvent.Completed
        assertEquals("complete answer", completed.summary)
        assertTrue("a STOP turn is a whole summary", !completed.summaryTruncated)
    }

    /** A turn that never speaks at all still must not claim truncation. */
    @Test(timeout = 15_000)
    fun `an empty stream is not flagged as truncated`() = runBlocking {
        val gateway = object : LlmGateway {
            override fun chatStream(req: ChatRequest): Flow<LlmEvent> = callbackFlow {
                trySend(LlmEvent.Started)
                trySend(LlmEvent.Done(FinishReason.STOP))
                close()
                awaitClose { }
            }
        }

        val events = engine(gateway).run(input()).toList(mutableListOf())

        val completed = events.last() as AgentEvent.Completed
        assertEquals(Strings.agentEmptyResponse, completed.summary)
        assertTrue("no budget was ever spent", !completed.summaryTruncated)
    }

    private fun engine(gateway: LlmGateway) =
        AgentEngine(gateway, PermissionChecker(PermissionPrompter()))

    private fun input(
        key: ApiKeyConfig = ApiKeyConfig(id = "key-1", provider = AiProvider.OPENAI, apiKey = "test-key"),
        pool: List<ApiKeyConfig> = emptyList()
    ): AgentEngine.Input {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val toolContext = ToolContext(
            androidContext = ctx,
            sessionId = "test-session",
            fileManager = ProjectFileManager(ctx),
            textModel = SavedModel(
                model = AiModel(id = "test-model", name = "Test Model", provider = AiProvider.OPENAI),
                apiKeyId = "key-1",
                capabilities = listOf(ModelCapability.TEXT)
            ),
            textApiKey = key,
            textKeyPool = pool,
            prompter = PermissionPrompter(),
            todos = TodoManager(),
            appRepository = WebAppRepository(FakeWebAppDao())
        )
        return AgentEngine.Input(
            systemPrompt = "test",
            history = emptyList(),
            userMessage = "hi",
            toolContext = toolContext,
            registry = ToolRegistry(emptyList())
        )
    }

    /** The repository eagerly reads three Flow properties at construction; the rest is never called in tool-free turns. */
    private class FakeWebAppDao : WebAppDao {
        override fun getAllWebApps(): Flow<List<WebApp>> = flowOf(emptyList())
        override fun getAllWebAppSummaries(): Flow<List<WebAppSummary>> = flowOf(emptyList())
        override fun getHttpWebApps(appType: AppType): Flow<List<WebApp>> = flowOf(emptyList())
        override suspend fun getStartupCandidatesWithoutIcons(appType: AppType, limit: Int): List<WebAppStartupCandidate> = throw NotImplementedError()
        override suspend fun getWebAppById(id: Long): WebApp? = throw NotImplementedError()
        override fun getWebAppByIdFlow(id: Long): Flow<WebApp?> = throw NotImplementedError()
        override suspend fun insert(webApp: WebApp): Long = throw NotImplementedError()
        override suspend fun update(webApp: WebApp) = throw NotImplementedError()
        override suspend fun delete(webApp: WebApp) = throw NotImplementedError()
        override suspend fun deleteById(id: Long) = throw NotImplementedError()
        override suspend fun updateActivationStatus(id: Long, activated: Boolean) = throw NotImplementedError()
        override suspend fun upgradeRemoteHttpUrls(appType: AppType, updatedAt: Long): Int = throw NotImplementedError()
        override suspend fun getCount(): Int = throw NotImplementedError()
        override fun searchWebApps(query: String): Flow<List<WebApp>> = throw NotImplementedError()
        override suspend fun insertAll(webApps: List<WebApp>): List<Long> = throw NotImplementedError()
        override suspend fun updateAll(webApps: List<WebApp>) = throw NotImplementedError()
        override suspend fun deleteAll(webApps: List<WebApp>) = throw NotImplementedError()
        override suspend fun deleteByIds(ids: List<Long>) = throw NotImplementedError()
        override suspend fun updateActivationStatusBatch(ids: List<Long>, activated: Boolean) = throw NotImplementedError()
        override suspend fun getWebAppsByIds(ids: List<Long>): List<WebApp> = throw NotImplementedError()
        override fun getActivatedWebApps(): Flow<List<WebApp>> = throw NotImplementedError()
        override fun getRecentWebApps(limit: Int): Flow<List<WebApp>> = throw NotImplementedError()
        override suspend fun countByName(name: String, excludeId: Long): Int = throw NotImplementedError()
        override suspend fun clearCategoryId(categoryId: Long) = throw NotImplementedError()
        override suspend fun getAllUrls(): List<String> = throw NotImplementedError()
        override suspend fun updateHomeSortIndex(id: Long, index: Int) = throw NotImplementedError()
    }
}
