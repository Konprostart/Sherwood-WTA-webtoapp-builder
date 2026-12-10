package com.sherwood.wta.core.studio.git

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The merge gate shared by the agent tool and the Studio inbox button.
 *
 * These are pure checks: no provider, no network. They pin the rule that matters — a pull
 * request is merged only if it is still exactly the one that was reviewed — and that a
 * mismatch is always a refusal, never a silent substitution.
 */
class MergeGuardTest {

    private val repo = GitRepoRef.parse("Konprostart/Sherwood-WTA-webtoapp-builder")!!
    private val sha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    private fun pull(
        number: Int = 7,
        headRef: String = "feature/x",
        baseRef: String = "main",
        merged: Boolean = false
    ) = GitChangeRequest(
        number = number,
        title = "Add a thing",
        state = if (merged) "closed" else "open",
        draft = false,
        merged = merged,
        author = "tester",
        headRef = headRef,
        baseRef = baseRef,
        htmlUrl = "https://github.com/Konprostart/Sherwood-WTA-webtoapp-builder/pull/$number",
        updatedAt = null,
        body = null
    )

    private fun expected(
        repoRef: GitRepoRef = repo,
        number: Int = 7,
        headRef: String = "feature/x",
        baseRef: String = "main",
        headSha: String = sha
    ) = MergeGuard.Expected(repoRef, number, headRef, baseRef, headSha)

    @Test
    fun `everything matching is allowed`() {
        val refusal = MergeGuard.check(expected(), repo, pull(), sha)

        assertThat(refusal).isNull()
    }

    @Test
    fun `sha comparison ignores case`() {
        val refusal = MergeGuard.check(expected(), repo, pull(), sha.uppercase())

        assertThat(refusal).isNull()
    }

    @Test
    fun `a different repository is refused`() {
        val other = GitRepoRef.parse("someone/else")!!
        val refusal = MergeGuard.check(expected(repoRef = other), repo, pull(), sha)

        assertThat(refusal?.reason).contains("repository changed")
    }

    @Test
    fun `a different pull request number is refused`() {
        val refusal = MergeGuard.check(expected(number = 8), repo, pull(number = 7), sha)

        assertThat(refusal?.reason).contains("pull request changed")
    }

    @Test
    fun `a changed head branch is refused`() {
        val refusal = MergeGuard.check(expected(), repo, pull(headRef = "feature/other"), sha)

        assertThat(refusal?.reason).contains("head branch changed")
    }

    @Test
    fun `a changed base branch is refused`() {
        val refusal = MergeGuard.check(expected(), repo, pull(baseRef = "release"), sha)

        assertThat(refusal?.reason).contains("base branch changed")
    }

    @Test
    fun `a force-pushed head is refused`() {
        val moved = "dddddddddddddddddddddddddddddddddddddddd"
        val refusal = MergeGuard.check(expected(), repo, pull(), moved)

        assertThat(refusal?.reason).contains("head commit changed")
    }

    @Test
    fun `an already merged pull request is refused`() {
        val refusal = MergeGuard.check(expected(), repo, pull(merged = true), sha)

        assertThat(refusal?.reason).contains("already merged")
    }

    @Test
    fun `repository identity is checked before branch names`() {
        // A wrong repository must never be excused by coincidentally equal branches: the
        // repository complaint has to win.
        val other = GitRepoRef.parse("someone/else")!!
        val refusal = MergeGuard.check(
            expected(repoRef = other, headRef = "feature/x"),
            repo,
            pull(headRef = "feature/other"),
            "dddddddddddddddddddddddddddddddddddddddd"
        )

        assertThat(refusal?.reason).contains("repository changed")
    }
}
