package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Agent-first layer 3: the UI surface. Runs a UI hierarchy dump on the
 * target device (TV or phone) and answers in a compact JSON form: either
 * the nested tree or, by default, the flat list of actionable elements
 * with their tap centers. tapByMatch closes the loop: it finds the first
 * element whose text, content description or resource id contains a
 * fragment and taps its center, so an agent acts on what it read instead
 * of guessing coordinates from a screenshot.
 */
object UiTree {

    private const val DUMP_PATH = "/data/local/tmp/bifrost_ui.xml"
    private val BOUNDS_RE = Regex("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]")

    fun command(context: Context, body: JSONObject): JSONObject {
        val device = body.optString("device", "")
        if (device != "tv" && device != "phone") {
            return Actions.fail(
                "unknown_device", "device must be tv or phone"
            )
        }
        val mode = body.optString("mode", "interactive")
        if (mode != "tree" && mode != "interactive") {
            return Actions.fail(
                "invalid_param", "mode must be tree or interactive", "mode"
            )
        }
        val maxNodes = body.optInt("max_nodes", 400).coerceIn(10, 1000)
        return dump(context, device, mode, maxNodes)
    }

    /** The ui_tree typed action: same dump, rewrapped as an act result. */
    fun actResult(
        context: Context, device: String, mode: String, maxNodes: Int
    ): JSONObject {
        val resp = dump(context, device, mode, maxNodes.coerceIn(10, 1000))
        if (!resp.optBoolean("ok")) return resp
        val result = JSONObject()
        val keys = resp.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k != "ok") result.put(k, resp.get(k))
        }
        return Actions.ok(result)
    }

    /** The ui_tap typed action: find an element by fragment and tap it. */
    fun tapResult(
        context: Context, device: String, params: JSONObject
    ): JSONObject {
        val text = params.optString("text", "")
        val desc = params.optString("desc", "")
        val id = params.optString("id", "")
        if (text.isEmpty() && desc.isEmpty() && id.isEmpty()) {
            return Actions.fail(
                "missing_param",
                "ui_tap needs one of text, desc or id", "text"
            )
        }
        val root = loadRoot(context, device)
            ?: return Actions.fail(
                "ui_unavailable",
                "the device returned no UI hierarchy"
            )
        val matches = mutableListOf<Element>()
        walk(root) { el ->
            if (matches(el, text, desc, id)) matches += el
        }
        val index = params.optInt("index", 0)
        if (index < 0 || index >= matches.size) {
            return Actions.fail(
                "not_found",
                "no UI element matches (${matches.size} found)"
            )
        }
        val el = matches[index]
        val b = boundsOf(el)
            ?: return Actions.fail(
                "ui_unavailable", "the matched element has no bounds"
            )
        val cx = (b[0] + b[2]) / 2
        val cy = (b[1] + b[3]) / 2
        val target = if (device == "phone") "PHONE" else "AUTO"
        val resolved = Connections.resolve(context, target)
            ?: return Actions.fail(
                "device_unavailable", "device '$device' is not connected"
            )
        val result = Connections.exec(
            resolved.first, listOf("shell", "input tap $cx $cy"), false, 30
        )
        if (result.rc != 0) {
            return Actions.fail("exec_failed", "tap failed (rc ${result.rc})")
        }
        return Actions.ok(
            JSONObject()
                .put("tapped", summary(el))
                .put("center", JSONArray().put(cx).put(cy))
                .put("matches", matches.size)
        )
    }

    private fun matches(
        el: Element, text: String, desc: String, id: String
    ): Boolean {
        if (el.tagName != "node") return false
        if (text.isNotEmpty() &&
            !el.getAttribute("text").contains(text, ignoreCase = true)
        ) return false
        if (desc.isNotEmpty() &&
            !el.getAttribute("content-desc")
                .contains(desc, ignoreCase = true)
        ) return false
        if (id.isNotEmpty()) {
            val rid = el.getAttribute("resource-id")
            if (rid != id && !rid.endsWith("/$id")) return false
        }
        return true
    }

    fun dump(
        context: Context, device: String, mode: String, maxNodes: Int
    ): JSONObject {
        val root = loadRoot(context, device)
            ?: return Actions.fail(
                "ui_unavailable",
                "the device returned no UI hierarchy " +
                    "(locked, or an app that exposes no accessibility nodes)"
            )
        val resp = JSONObject()
            .put("ok", true)
            .put("device", device)
            .put("mode", mode)
        if (mode == "tree") {
            val budget = intArrayOf(maxNodes)
            val tree = JSONArray()
            val children = root.childNodes
            for (i in 0 until children.length) {
                val n = children.item(i)
                if (n.nodeType == Node.ELEMENT_NODE &&
                    (n as Element).tagName == "node"
                ) {
                    nodeJson(n, budget)?.let { tree.put(it) }
                }
            }
            resp.put("tree", tree)
            if (budget[0] <= 0) resp.put("truncated", true)
        } else {
            val elements = JSONArray()
            var truncated = false
            walk(root) { el ->
                if (elements.length() >= maxNodes) {
                    truncated = true
                } else if (isActionable(el)) {
                    elements.put(summary(el))
                }
            }
            resp.put("elements", elements)
            if (truncated) resp.put("truncated", true)
        }
        return resp
    }

    private fun isActionable(el: Element): Boolean {
        if (el.tagName != "node") return false
        return el.getAttribute("clickable") == "true" ||
            el.getAttribute("focusable") == "true" ||
            el.getAttribute("checkable") == "true" ||
            el.getAttribute("text").isNotEmpty() ||
            el.getAttribute("content-desc").isNotEmpty()
    }

    /** Compact per-node summary used by both output modes. */
    private fun summary(el: Element): JSONObject {
        val o = JSONObject()
        val cls = el.getAttribute("class")
        if (cls.isNotEmpty()) o.put("class", cls.substringAfterLast('.'))
        val rid = el.getAttribute("resource-id")
        if (rid.isNotEmpty()) o.put("id", rid.substringAfterLast('/'))
        val text = el.getAttribute("text")
        if (text.isNotEmpty()) o.put("text", text)
        val desc = el.getAttribute("content-desc")
        if (desc.isNotEmpty()) o.put("desc", desc)
        val b = boundsOf(el)
        if (b != null) {
            o.put(
                "bounds",
                JSONArray().put(b[0]).put(b[1]).put(b[2]).put(b[3])
            )
            o.put(
                "center",
                JSONArray().put((b[0] + b[2]) / 2).put((b[1] + b[3]) / 2)
            )
        }
        for (flag in listOf("clickable", "focusable", "scrollable",
            "checkable", "selected")) {
            if (el.getAttribute(flag) == "true") o.put(flag, true)
        }
        if (el.getAttribute("enabled") == "false") o.put("enabled", false)
        return o
    }

    private fun nodeJson(el: Element, budget: IntArray): JSONObject? {
        if (budget[0] <= 0) return null
        budget[0]--
        val o = summary(el)
        val children = JSONArray()
        val nodes = el.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.ELEMENT_NODE &&
                (n as Element).tagName == "node"
            ) {
                nodeJson(n, budget)?.let { children.put(it) }
            }
        }
        if (children.length() > 0) o.put("children", children)
        return o
    }

    private fun boundsOf(el: Element): IntArray? {
        val m = BOUNDS_RE.find(el.getAttribute("bounds")) ?: return null
        return IntArray(4) { m.groupValues[it + 1].toInt() }
    }

    private fun walk(el: Element, visit: (Element) -> Unit) {
        val nodes = el.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val child = n as Element
                if (child.tagName == "node") visit(child)
                walk(child, visit)
            }
        }
    }

    private fun loadRoot(context: Context, device: String): Element? {
        val target = if (device == "phone") "PHONE" else "AUTO"
        val resolved = Connections.resolve(context, target) ?: return null
        val dump = Connections.exec(
            resolved.first,
            listOf("shell", "uiautomator dump $DUMP_PATH"), false, 30
        )
        if (dump.rc != 0) return null
        val cat = Connections.exec(
            resolved.first, listOf("exec-out", "cat $DUMP_PATH"), false, 30
        )
        if (cat.rc != 0 || cat.stdout.isEmpty()) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            try {
                factory.setFeature(
                    "http://apache.org/xml/features/disallow-doctype-decl",
                    true
                )
            } catch (e: Exception) {
                // Feature unsupported on this parser; the input is the
                // device's own dump, continue without it.
            }
            factory.newDocumentBuilder()
                .parse(ByteArrayInputStream(cat.stdout))
                .documentElement
        } catch (e: Exception) {
            null
        }
    }
}
