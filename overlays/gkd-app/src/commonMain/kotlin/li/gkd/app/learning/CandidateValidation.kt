package li.gkd.app.learning

import kotlinx.serialization.json.*
import li.gkd.app.subscription.RawSubscriptionParser

/**
 * Structured entry for locally constructed proposals only, not a provider wire decoder.
 * Text is deliberately closed until duplicate JSON5 keys can be checked before AST creation.
 */
class CandidateValidation(private val policy: CandidatePolicy) {
    fun validateText(@Suppress("UNUSED_PARAMETER") source: String): Nothing =
        throw CandidateException("TEXT_ENTRY_NOT_IMPLEMENTED")

    fun validate(proposal: JsonObject, target: CandidateTarget): String {
        if (proposal.toString().toByteArray(Charsets.UTF_8).size > policy.maxDocumentBytes)
            fail("BUDGET_EXCEEDED", "$")
        keys(proposal, setOf("proposalSchemaVersion", "app", "evidence", "uncertainties"), "$")
        if (integer(proposal["proposalSchemaVersion"], "$.proposalSchemaVersion") != 1L)
            fail("SCHEMA_INVALID", "$.proposalSchemaVersion")
        strings(proposal["evidence"], "$.evidence", policy.maxSelectorsPerRule)
        strings(proposal["uncertainties"], "$.uncertainties", policy.maxSelectorsPerRule)
        val app = obj(proposal["app"], "$.app")
        keys(app, setOf("id", "groups"), "$.app")
        if (text(app["id"], "$.app.id") != target.packageName) fail("TARGET_MISMATCH", "$.app.id")
        require(target.packageName.isNotBlank() && target.activityId.isNotBlank() && target.versionCode >= 0)
        val groups = array(app["groups"], "$.app.groups", policy.maxGroups)
        val groupKeys = mutableSetOf<Long>()
        groups.forEachIndexed { index, element ->
            val path = "$.app.groups[$index]"
            val group = obj(element, path)
            keys(group, setOf("key", "name", "enable", "activityIds", "versionCode", "matchTime",
                "actionMaximum", "actionCd", "matchDelay", "actionDelay", "rules"), path)
            if (!groupKeys.add(key(group["key"], "$path.key"))) fail("DUPLICATE_KEY", "$path.key")
            text(group["name"], "$path.name")
            val enable = group["enable"] as? JsonPrimitive
            if (enable == null || enable.isString || enable.booleanOrNull != false)
                fail("SCHEMA_INVALID", "$path.enable")
            if (strings(group["activityIds"], "$path.activityIds", 1) != listOf(target.activityId))
                fail("TARGET_MISMATCH", "$path.activityIds")
            val version = obj(group["versionCode"], "$path.versionCode")
            keys(version, setOf("include"), "$path.versionCode")
            val included = array(version["include"], "$path.versionCode.include", 1)
            if (integer(included.single(), "$path.versionCode.include[0]") != target.versionCode.toLong())
                fail("VERSION_MISMATCH", "$path.versionCode")
            listOf("matchTime", "actionCd", "matchDelay", "actionDelay").forEach { name ->
                group[name]?.let {
                    if (integer(it, "$path.$name") !in 0..policy.maxTimeMillis)
                        fail("BUDGET_EXCEEDED", "$path.$name")
                }
            }
            group["actionMaximum"]?.let {
                if (integer(it, "$path.actionMaximum") !in 1..policy.maxActions.toLong())
                    fail("BUDGET_EXCEEDED", "$path.actionMaximum")
            }
            val ruleKeys = mutableSetOf<Long>()
            array(group["rules"], "$path.rules", policy.maxRulesPerGroup).forEachIndexed { ri, ruleElement ->
                val rp = "$path.rules[$ri]"
                val rule = obj(ruleElement, rp)
                keys(rule, setOf("key", "action", "matches", "excludeMatches"), rp)
                if (!ruleKeys.add(key(rule["key"], "$rp.key"))) fail("DUPLICATE_KEY", "$rp.key")
                if (text(rule["action"], "$rp.action") !in policy.allowedActions)
                    fail("ACTION_NOT_ALLOWED", "$rp.action")
                val matches = strings(rule["matches"], "$rp.matches", policy.maxSelectorsPerRule)
                // Conservative compound-only syntax: no relations, OR, descendant target or
                // quoted text masquerading as an id predicate. Production compiler still checks
                // attribute names/types. Each positive selector must anchor its own target.
                val anchor = "\\[id=\"" + Regex.escape(target.packageName) +
                    ":id/[A-Za-z0-9_]+\"\\]"
                val predicate = "\\[[A-Za-z][A-Za-z0-9_]*=(?:\"[^\"\\\\\\r\\n]*\"|true|false|[0-9]+)\\]"
                val anchoredCompound = Regex("$anchor(?:$predicate)*")
                if (matches.isEmpty() || matches.any { !anchoredCompound.matches(it) })
                    fail("SCHEMA_INVALID", "$rp.matches")
                rule["excludeMatches"]?.let { strings(it, "$rp.excludeMatches", policy.maxSelectorsPerRule) }
            }
        }
        val raw = RawSubscriptionParser.parseApp(app)
        raw.groups.forEachIndexed { index, group ->
            if (group.validationError != null) fail("INVALID_SELECTOR", "$.app.groups[$index]")
        }
        return candidateHash(canonical(app))
    }

    private fun canonical(value: JsonElement): String = when (value) {
        is JsonObject -> value.toSortedMap().entries.joinToString(",", "{", "}") {
            JsonPrimitive(it.key).toString() + ":" + canonical(it.value)
        }
        is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
        else -> value.toString()
    }

    private fun keys(value: JsonObject, allowed: Set<String>, path: String) {
        value.keys.firstOrNull { it !in allowed }?.let { fail("UNKNOWN_FIELD", "$path.$it") }
    }
    private fun obj(value: JsonElement?, path: String) = value as? JsonObject ?: fail("SCHEMA_INVALID", path)
    private fun integer(value: JsonElement?, path: String): Long {
        val p = value as? JsonPrimitive ?: fail("SCHEMA_INVALID", path)
        if (p.isString) fail("SCHEMA_INVALID", path)
        return p.longOrNull ?: fail("SCHEMA_INVALID", path)
    }
    private fun key(value: JsonElement?, path: String): Long = integer(value, path).also {
        if (it !in 0..Int.MAX_VALUE.toLong()) fail("SCHEMA_INVALID", path)
    }
    private fun text(value: JsonElement?, path: String): String {
        val p = value as? JsonPrimitive ?: fail("SCHEMA_INVALID", path)
        if (!p.isString || p.content.isBlank() || p.content.length > policy.maxSelectorLength)
            fail("SCHEMA_INVALID", path)
        return p.content
    }
    private fun array(value: JsonElement?, path: String, max: Int): JsonArray {
        val result = value as? JsonArray ?: fail("SCHEMA_INVALID", path)
        if (result.isEmpty() || result.size > max) fail("BUDGET_EXCEEDED", path)
        return result
    }
    private fun strings(value: JsonElement?, path: String, max: Int): List<String> {
        val result = value as? JsonArray ?: fail("SCHEMA_INVALID", path)
        if (result.size > max) fail("BUDGET_EXCEEDED", path)
        return result.mapIndexed { i, item -> text(item, "$path[$i]") }
    }
    private fun fail(code: String, path: String): Nothing = throw CandidateException(code, path)
}
