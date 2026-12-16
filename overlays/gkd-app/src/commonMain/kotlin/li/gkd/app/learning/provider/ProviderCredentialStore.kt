package li.gkd.app.learning.provider

/** Session memory only: no filesystem, settings, host environment or export integration. */
class ProviderCredentialStore {
    private val values = mutableMapOf<String, String>()
    private var revision = 0L
    @Synchronized fun put(reference: String, secret: String) {
        if (reference.isBlank() || secret.isBlank() || secret.any { it.isISOControl() })
            throw ProviderException("CREDENTIAL_INVALID")
        values[reference] = secret
        revision = Math.addExact(revision, 1)
    }
    @Synchronized fun clear() { values.clear(); revision = Math.addExact(revision, 1) }
    @Synchronized fun version(): Long = revision
    @Synchronized fun header(reference: String, expectedVersion: Long): String {
        if (revision != expectedVersion) throw ProviderException("PREVIEW_STALE")
        return "Bearer " + (values[reference] ?: throw ProviderException("CREDENTIAL_MISSING"))
    }
    override fun toString() = "ProviderCredentialStore(redacted)"
}
