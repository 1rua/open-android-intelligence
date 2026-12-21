package com.openandroidintelligence.conversation.motion

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints

internal fun Modifier.conditionalGraphicsLayer(
    needsLayer: State<Boolean>,
    layerBlock: GraphicsLayerScope.() -> Unit,
): Modifier = this then ConditionalGraphicsLayerElement(needsLayer = needsLayer, layerBlock = layerBlock)

private class ConditionalGraphicsLayerElement(
    private val needsLayer: State<Boolean>,
    private val layerBlock: GraphicsLayerScope.() -> Unit,
) : ModifierNodeElement<ConditionalGraphicsLayerNode>() {
    override fun create(): ConditionalGraphicsLayerNode = ConditionalGraphicsLayerNode(
        needsLayer = needsLayer,
        layerBlock = layerBlock,
    )

    override fun update(node: ConditionalGraphicsLayerNode) {
        val changed = node.needsLayer != needsLayer || node.layerBlock != layerBlock
        node.needsLayer = needsLayer
        node.layerBlock = layerBlock
        if (changed) {
            node.invalidatePlacement()
        }
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "conditionalGraphicsLayer"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ConditionalGraphicsLayerElement) return false
        return needsLayer == other.needsLayer && layerBlock == other.layerBlock
    }

    override fun hashCode(): Int = 31 * needsLayer.hashCode() + layerBlock.hashCode()
}

private class ConditionalGraphicsLayerNode(
    var needsLayer: State<Boolean>,
    var layerBlock: GraphicsLayerScope.() -> Unit,
) : Modifier.Node(), LayoutModifierNode {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            if (!needsLayer.value) {
                placeable.place(0, 0)
            } else {
                placeable.placeWithLayer(x = 0, y = 0, layerBlock = layerBlock)
            }
        }
    }
}
