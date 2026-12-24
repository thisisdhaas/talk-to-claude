package personal.cartalk.core

/** One element on Claude's screen, copied out of Android's accessibility tree so the logic can be tested off the phone. */
class UiNode(
    val text: String = "",
    val label: String = "",
    val clickable: Boolean = false,
    val enabled: Boolean = true,
    /** A text box, such as Claude's message box. */
    val editable: Boolean = false,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    /** The Android element this was copied from. */
    val source: Any? = null,
) {
    var parent: UiNode? = null
        private set
    val children: List<UiNode> get() = _children
    private val _children = mutableListOf<UiNode>()

    val width get() = maxOf(0, right - left)
    val height get() = maxOf(0, bottom - top)
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2

    fun canTouch(screenWidth: Int, screenHeight: Int) =
        enabled && width > 0 && height > 0 && centerX in 0 until screenWidth && centerY in 0 until screenHeight

    fun add(child: UiNode): UiNode {
        child.parent = this
        _children += child
        return this
    }

    /** This element, then everything inside it, top to bottom. */
    fun all(): Sequence<UiNode> = sequence {
        yield(this@UiNode)
        for (child in children) yieldAll(child.all())
    }

    /** This element, then the ones around it, from the inside out. */
    fun andParents(): Sequence<UiNode> = generateSequence(this) { it.parent }
}
