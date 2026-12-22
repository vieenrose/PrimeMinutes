package studio.primeminutes.ui.components

/** Window width breakpoints (Material window size classes), in dp. */
enum class WidthClass {
    COMPACT, MEDIUM, EXPANDED;

    companion object {
        const val MEDIUM_DP = 600
        const val EXPANDED_DP = 840
        /** The single reading column never grows wider than this. */
        const val READING_MAX_DP = 720

        fun of(widthDp: Int): WidthClass = when {
            widthDp >= EXPANDED_DP -> EXPANDED
            widthDp >= MEDIUM_DP -> MEDIUM
            else -> COMPACT
        }

        /** Session screen: 摘要 and 逐字稿 side by side. A landscape phone keeps its two panes below 840 dp. */
        fun twoPane(widthDp: Int, landscape: Boolean, hasOverview: Boolean): Boolean =
            hasOverview && (landscape || of(widthDp) == EXPANDED)
    }
}
