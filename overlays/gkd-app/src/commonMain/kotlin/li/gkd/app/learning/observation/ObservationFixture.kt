package li.gkd.app.learning.observation

import kotlinx.serialization.json.*
import li.gkd.app.learning.*
import li.gkd.app.learning.provider.StrictProposalDecoder
import li.gkd.selector.NodeAdapter

class ObservationFixture private constructor(
    val target: CandidateTarget, val hash: String, val nodes: List<Node>,
) {
    data class Node(val id: Int, val parentId: Int?, val attrs: Map<String, Any>)
    val root = nodes.single { it.parentId == null }
    private val byId = nodes.associateBy { it.id }
    private val children = nodes.groupBy { it.parentId }
    val adapter = object : NodeAdapter<Node>() {
        override fun getAttr(target: Any, name: String): Any? = (target as? Node)?.let {
            when (name) {
                "index" -> children[it.parentId].orEmpty().indexOf(it)
                "childCount" -> getChildCount(it)
                else -> it.attrs[name]
            }
        }
        override fun getName(node: Node) = node.attrs["name"] as? String
        override fun getChildCount(node: Node) = children[node.id].orEmpty().size
        override fun getChild(node: Node, index: Int) = children[node.id]?.getOrNull(index)
        override fun getParent(node: Node) = node.parentId?.let(byId::get)
        override fun getNodeKey(node: Node): Any = node.id
    }
    companion object {
        fun decode(text: String, policy: LearningPolicy, expected: CandidateTarget): ObservationFixture {
            fun invalid(): Nothing = throw CandidateException("FIXTURE_INVALID")
            val value = StrictProposalDecoder(policy.json(policy.fixtureBytes)).decode(text.toByteArray())
            if (value.keys != setOf("schemaVersion", "packageName", "activityId", "versionCode", "nodes")) invalid()
            fun integer(v: JsonElement?): Int = (v as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
            fun string(v: JsonElement?): String = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
            if (integer(value["schemaVersion"]) != 1) invalid()
            val target = CandidateTarget(string(value["packageName"]), string(value["activityId"]), integer(value["versionCode"]))
            if (target != expected) throw CandidateException("TARGET_MISMATCH")
            val array = value["nodes"] as? JsonArray ?: invalid()
            if (array.isEmpty() || array.size > policy.fixtureNodes) invalid()
            val strings = setOf("id", "name", "text", "desc", "packageName")
            val booleans = setOf("clickable", "longClickable", "checkable", "checked", "focusable", "focused", "scrollable", "enabled", "selected", "visibleToUser")
            val integers = setOf("left", "top", "right", "bottom", "width", "height")
            val nodes = array.map { element ->
                val obj = element as? JsonObject ?: invalid()
                if (obj.keys != setOf("id", "parentId", "attrs")) invalid()
                val attrs = obj["attrs"] as? JsonObject ?: invalid()
                val decoded = attrs.mapValues { (key, v) ->
                    when (key) {
                        in strings -> string(v)
                        in booleans -> (v as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid()
                        in integers -> integer(v)
                        else -> invalid()
                    }
                }
                if (decoded["packageName"] != expected.packageName) invalid()
                Node(integer(obj["id"]), if (obj["parentId"] == JsonNull) null else integer(obj["parentId"]), decoded)
            }
            val byId = nodes.associateBy { it.id }
            if (byId.size != nodes.size || nodes.count { it.parentId == null } != 1) invalid()
            nodes.forEach { node ->
                val seen = mutableSetOf<Int>()
                var current: Node? = node
                while (current != null) {
                    val visiting = current
                    if (!seen.add(visiting.id)) invalid()
                    current = visiting.parentId?.let { byId[it] ?: invalid() }
                }
            }
            // Strict decoder retains input order; hash binds the exact normalized JSON fixture.
            return ObservationFixture(target, candidateHash(value.toString()), nodes)
        }
    }
}
