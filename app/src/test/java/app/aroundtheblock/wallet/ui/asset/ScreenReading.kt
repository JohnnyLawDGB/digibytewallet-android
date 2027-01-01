package app.aroundtheblock.wallet.ui.asset

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull

/** What a screen reader is given of a window drawn under Robolectric. */
internal fun roots(view: View): List<ViewRootForTest> =
    listOfNotNull(view as? ViewRootForTest) + ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { roots(g.getChildAt(it)) } } ?: emptyList())

internal fun tree(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::tree)

internal fun nodes(window: View): List<SemanticsNode> = roots(window).flatMap { tree(it.semanticsOwner.rootSemanticsNode) }

internal fun SemanticsNode.words(): List<String> =
    config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

/** The one thing in [window] that says [words] and can be pressed, or null. */
internal fun button(words: String, window: View): SemanticsNode? =
    nodes(window).singleOrNull { words in it.words() && SemanticsActions.OnClick in it.config }

internal fun SemanticsNode.press() { config[SemanticsActions.OnClick].action!!.invoke() }
