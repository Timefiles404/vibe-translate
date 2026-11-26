package dev.vibetranslate.common.bridge

import dev.vibetranslate.core.pipeline.ComponentAstProjector
import java.util.Optional
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.FormattedText
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor

/**
 * Lossless semantic bridge between Minecraft [Component] trees and `:core` [ComponentAstProjector],
 * including [McStyleGradientAdapter] for per-character RGB rainbow/gradient coalescing & interpolation.
 */
object McComponentAstBridge {

    object McStyleGradientAdapter : ComponentAstProjector.GradientAdapter<Style> {
        override fun extractRgb(style: Style): Int? = style.color?.value

        override fun nonColorIdentity(style: Style): Any = style.withColor(null as TextColor?)

        override fun withRgb(baseStyle: Style, rgb24: Int): Style =
            baseStyle.withColor(TextColor.fromRgb(rgb24 and 0xFFFFFF))
    }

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

    fun toAstNodeFromFormattedText(formattedText: FormattedText): ComponentAstProjector.AstNode<Style> {
        if (formattedText is Component) return toAstNode(formattedText)
        val leaves = ArrayList<ComponentAstProjector.AstNode<Style>>()
        formattedText.visit(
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
