package li.gkd.app.learning

import kotlinx.serialization.json.JsonObject

/** No observation, approval, activation or production rollback commands in this first slice. */
class CandidateTransitions(private val validation: CandidateValidation) {
    fun create(id: String, target: CandidateTarget, proposal: JsonObject): CandidateRecord {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val hash = validation.validate(proposal, target)
        return CandidateRecord(id, 1, target, proposal, hash, CandidateState.DRAFT)
    }

    fun edit(current: CandidateRecord, expectedRevision: Long, proposal: JsonObject): CandidateRecord {
        checkRevision(current, expectedRevision)
        val hash = validation.validate(proposal, current.target)
        return current.copy(
            revision = Math.addExact(current.revision, 1), proposal = proposal, ruleHash = hash,
            state = CandidateState.VALIDATING, staticValidatedHash = null, reviewBinding = null,
            history = current.history + CandidateRevision(current.revision, current.proposal, current.ruleHash),
        )
    }

    fun validateStatic(current: CandidateRecord, expectedRevision: Long): CandidateRecord {
        checkRevision(current, expectedRevision)
        val hash = validation.validate(current.proposal, current.target)
        if (hash != current.ruleHash) throw CandidateException("REVIEW_CONFLICT")
        return current.copy(revision = Math.addExact(current.revision, 1),
            state = CandidateState.VALIDATING, staticValidatedHash = hash, reviewBinding = null)
    }

    fun checkReviewBinding(current: CandidateRecord, binding: CandidateReviewBinding) {
        if (binding.candidateId != current.id || binding.revision != current.revision ||
            binding.canonicalRuleHash != current.ruleHash || binding.fixtureSetHash.isBlank())
            throw CandidateException("REVIEW_CONFLICT")
        // A correct binding is necessary, never sufficient: fixture/observation integration is absent.
        throw CandidateException("REVIEW_NOT_IMPLEMENTED")
    }

    private fun checkRevision(current: CandidateRecord, expected: Long) {
        if (current.revision != expected) throw CandidateException("REVIEW_CONFLICT")
    }
}
