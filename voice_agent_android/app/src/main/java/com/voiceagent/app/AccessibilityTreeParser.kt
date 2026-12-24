package com.voiceagent.app

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

data class InteractiveNode(
    val id: Int,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val className: String,
    val bounds: Rect,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val nodeRef: AccessibilityNodeInfo
)

data class ScreenDump(
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val summaryJson: String,
    val nodeMap: Map<Int, InteractiveNode>,
    val interactiveCount: Int
)

object AccessibilityTreeParser {

    private const val MAX_NODES = 120

    fun parse(
        root: AccessibilityNodeInfo?,
        packageName: String = "",
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
        excludePackage: String = ""
    ): ScreenDump {
        val nodeMap = mutableMapOf<Int, InteractiveNode>()
        if (root == null) {
            return ScreenDump(packageName, screenWidth, screenHeight, "[]", nodeMap, 0)
        }

        var nextId = 0
        var interactiveCount = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        val jsonArray = JSONArray()

        while (queue.isNotEmpty() && nextId < MAX_NODES) {
            val node = queue.removeFirst()

            // Skip our own floating overlay nodes if they ever leak into the tree
            val nodePkg = node.packageName?.toString().orEmpty()
            if (excludePackage.isNotEmpty() && nodePkg == excludePackage && packageName != excludePackage) {
                continue
            }

            // Enqueue children first so we don't miss children of non-interactive containers
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }

            if (!node.isVisibleToUser) continue

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
            val isClickable = node.isClickable
            val isEditable = node.isEditable
            val isScrollable = node.isScrollable
            val isCheckable = node.isCheckable
            val isChecked = node.isChecked
            val className = node.className?.toString()?.substringAfterLast(".") ?: "View"

            val bounds = Rect()
            node.getBoundsInScreen(bounds)

            val isVisible = bounds.width() > 2 && bounds.height() > 2 &&
                bounds.right > 0 && bounds.bottom > 0 &&
                bounds.left < screenWidth && bounds.top < screenHeight

            val isInteractive = isClickable || isEditable || isScrollable || isCheckable
            val hasContent = text.isNotEmpty() || desc.isNotEmpty()

            if (isVisible && (isInteractive || hasContent)) {
                val assignedId = nextId++
                if (isInteractive) interactiveCount++

                val interactiveNode = InteractiveNode(
                    id = assignedId,
                    text = text,
                    contentDescription = desc,
                    viewId = viewId,
                    className = className,
                    bounds = bounds,
                    isClickable = isClickable,
                    isEditable = isEditable,
                    isScrollable = isScrollable,
                    nodeRef = node
                )
                nodeMap[assignedId] = interactiveNode

                val typeLabel = when {
                    isEditable -> "Input"
                    isCheckable -> if (isChecked) "Toggle(ON)" else "Toggle(OFF)"
                    isClickable -> "Button"
                    isScrollable -> "Scrollable"
                    else -> "Text"
                }

                val obj = JSONObject().apply {
                    put("id", assignedId)
                    put("type", typeLabel)
                    if (text.isNotEmpty()) put("text", text.take(140))
                    if (desc.isNotEmpty() && desc != text) put("desc", desc.take(100))
                    if (viewId.isNotEmpty()) put("res", viewId.take(50))
                    if (node.isFocused) put("focused", true)
                    if (!node.isEnabled) put("disabled", true)
                    put("cx", bounds.centerX())
                    put("cy", bounds.centerY())
                }
                jsonArray.put(obj)
            }
        }

        return ScreenDump(
            packageName = packageName,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            summaryJson = jsonArray.toString(),
            nodeMap = nodeMap,
            interactiveCount = interactiveCount
        )
    }
}
