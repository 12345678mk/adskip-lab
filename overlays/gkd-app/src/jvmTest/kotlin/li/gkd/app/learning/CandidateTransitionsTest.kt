package li.gkd.app.learning

import kotlin.test.*

class CandidateTransitionsTest {
    @Test fun editingInvalidatesEvidenceAndPreservesHistory() {
        val transitions = CandidateTransitions(learningValidation())
        val first = transitions.create("candidate", learningTarget(), learningProposal())
        val checked = transitions.validateStatic(first, 1)
        assertEquals(first.ruleHash, checked.staticValidatedHash)
        assertEquals(CandidateState.VALIDATING, checked.state) // not fixture/observation success
        val edited = transitions.edit(checked, 2, learningProposal())
        assertEquals(3L, edited.revision)
        assertNull(edited.staticValidatedHash)
        assertNull(edited.reviewBinding)
        assertEquals(checked.proposal, edited.history.single().proposal)
    }

    @Test fun staleEditsAndReviewBindingsFail() {
        val transitions = CandidateTransitions(learningValidation())
        val first = transitions.create("candidate", learningTarget(), learningProposal())
        val next = transitions.edit(first, 1, learningProposal())
        assertEquals("REVIEW_CONFLICT", assertFailsWith<CandidateException> {
            transitions.edit(next, 1, learningProposal())
        }.code)
        assertEquals("REVIEW_CONFLICT", assertFailsWith<CandidateException> {
            transitions.checkReviewBinding(next,
                CandidateReviewBinding(first.id, first.revision, first.ruleHash, "fixtures"))
        }.code)
        assertEquals("REVIEW_NOT_IMPLEMENTED", assertFailsWith<CandidateException> {
            transitions.checkReviewBinding(next,
                CandidateReviewBinding(next.id, next.revision, next.ruleHash, "fixtures"))
        }.code)
    }
}
