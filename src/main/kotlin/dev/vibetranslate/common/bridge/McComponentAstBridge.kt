package dev.vibetranslate.common.bridge

import dev.vibetranslate.core.pipeline.ComponentAstProjector
import java.util.Optional
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style

/**
 * Lossless semantic bridge between Minecraft [Component] trees and `:core` [ComponentAstProjector].
 *
 * Uses Minecraft's own [Component.visit] with [Style.EMPTY] so inherited RGB/Legacy colors,
 * custom resourcepack fonts, bold/italic/strikethrough/obfuscated flags, HoverEvents, ClickEvents,
 * and Insertions remain intact as direct [Style] object references across 1.20.1..26.3.
 */
object McComponentAstBridge {

    fun toAstNode(component: Component): ComponentAstProjector.AstNode<Style> {
        val leaves = ArrayList<ComponentAstProjector.AstNode<Style>>()
        component.visit(
            FormattedText.StyledContentConsumer<Unit> { effectiveStyle, segmentText ->
                if (segmentText.isNotEmpty()) {
                    leaves.add(
                        ComponentAstProjector.AstNode(
                            content = ComponentAstProjector.NodeContent.Text(segmentText),
                            style = effectiveStyle,
                        ),
                    )
                }
                Optional.empty()
            },
            Style.EMPTY,
        )

        return ComponentAstProjector.AstNode(
            content = ComponentAstProjector.NodeContent.Text(""),
            style = Style.EMPTY,
            children = leaves,
        )
    }

    fun fromAstNode(root: ComponentAstProjector.AstNode<Style>): MutableComponent {
        val out = Component.empty().withStyle(root.style)

        fun appendNode(node: ComponentAstProjector.AstNode<Style>) {
            when (val c = node.content) {
                is ComponentAstProjector.NodeContent.Text -> {
                    if (c.value.isNotEmpty()) {
                        out.append(Component.literal(c.value).withStyle(node.style))
                    }
                }
                is ComponentAstProjector.NodeContent.ImmutableAtom -> {
                    val payloadComponent = c.payload as? Component
                    if (payloadComponent != null) {
                        out.append(payloadComponent.copy().withStyle(node.style))
                    } else if (c.label.isNotEmpty()) {
                        out.append(Component.literal(c.label).withStyle(node.style))
                    }
                }
            }
            for (child in node.children) {
                appendNode(child)
            }
        }

        appendNode(root)
        return out
    }

    fun mergeStyles(parent: Style, child: Style): Style {
        if (parent === Style.EMPTY) return child
        if (child === Style.EMPTY) return parent
        return child.applyTo(parent)
    }
}
