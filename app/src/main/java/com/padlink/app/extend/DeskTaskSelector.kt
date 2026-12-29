package com.padlink.app.extend

/**
 * Pure snapshot of a root task returned by ActivityTaskManager.
 */
internal data class RootTaskSnapshot(
    val rootTaskId: Int,
    val displayId: Int,
    val visible: Boolean,
    val isFocused: Boolean,
    val windowingMode: Int,
    val activityType: Int,
    val topPackage: String?,
    val basePackage: String?,
    val childTaskIds: IntArray,
    val childPackages: List<String>,
    val zOrder: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RootTaskSnapshot) return false
        return rootTaskId == other.rootTaskId &&
            displayId == other.displayId &&
            visible == other.visible &&
            isFocused == other.isFocused &&
            windowingMode == other.windowingMode &&
            activityType == other.activityType &&
            topPackage == other.topPackage &&
            basePackage == other.basePackage &&
            childTaskIds.contentEquals(other.childTaskIds) &&
            childPackages == other.childPackages &&
            zOrder == other.zOrder
    }

    override fun hashCode(): Int {
        var result = rootTaskId
        result = 31 * result + displayId
        result = 31 * result + visible.hashCode()
        result = 31 * result + isFocused.hashCode()
        result = 31 * result + windowingMode
        result = 31 * result + activityType
        result = 31 * result + (topPackage?.hashCode() ?: 0)
        result = 31 * result + (basePackage?.hashCode() ?: 0)
        result = 31 * result + childTaskIds.contentHashCode()
        result = 31 * result + childPackages.hashCode()
        result = 31 * result + zOrder
        return result
    }
}

/**
 * Pure selection logic for moving tasks across displays.
 * Prioritizes visible freeform windows (e.g., ColorOS floating small windows)
 * and never requires isFocused == true on virtual displays (dsh-Go #3264).
 */
internal object DeskTaskSelector {
    const val ACTIVITY_TYPE_UNDEFINED = 0
    const val ACTIVITY_TYPE_STANDARD = 1
    const val ACTIVITY_TYPE_HOME = 2
    const val ACTIVITY_TYPE_RECENTS = 3

    const val WINDOWING_MODE_FULLSCREEN = 1
    const val WINDOWING_MODE_PINNED = 2
    const val WINDOWING_MODE_FREEFORM = 5
    const val WINDOWING_MODE_MULTI_WINDOW = 6

    val DEFAULT_EXCLUDED_PACKAGES: Set<String> = setOf(
        "com.android.systemui",
        "com.android.launcher",
        "com.android.launcher3",
        "com.oppo.launcher",
        "com.oneplus.launcher",
        "com.coloros.launcher",
        "com.oplus.launcher",
        "com.oplus.gesture",
        "com.oplus.exsystemservice"
    )

    fun collectLauncherPackages(roots: List<RootTaskSnapshot>): Set<String> {
        val result = LinkedHashSet<String>(DEFAULT_EXCLUDED_PACKAGES)
        for (root in roots) {
            if (root.activityType == ACTIVITY_TYPE_HOME || root.activityType == ACTIVITY_TYPE_RECENTS) {
                root.topPackage?.takeIf { it.isNotBlank() }?.let(result::add)
                root.basePackage?.takeIf { it.isNotBlank() }?.let(result::add)
            }
        }
        return result
    }

    fun resolvePackage(
        root: RootTaskSnapshot,
        selfPackage: String,
        excluded: Set<String>
    ): String? {
        fun allowed(pkg: String?): String? {
            if (pkg.isNullOrBlank()) return null
            if (pkg == selfPackage || pkg in excluded) return null
            return pkg
        }
        allowed(root.topPackage)?.let { return it }
        allowed(root.basePackage)?.let { return it }
        return root.childPackages.lastOrNull { allowed(it) != null }
    }

    fun isSingleAppRoot(root: RootTaskSnapshot, targetPackage: String): Boolean {
        if (root.childTaskIds.size <= 1) return true
        val distinct = root.childPackages.filter { it.isNotBlank() }.toSet()
        return distinct.isNotEmpty() && distinct.all { it == targetPackage }
    }

    private fun matchesPackage(root: RootTaskSnapshot, packageName: String): Boolean {
        return root.topPackage == packageName ||
            root.basePackage == packageName ||
            root.childPackages.any { it == packageName }
    }

    fun selectTopMovable(
        roots: List<RootTaskSnapshot>,
        sourceDisplayId: Int,
        selfPackage: String,
        extraExcluded: Set<String> = emptySet()
    ): Pair<RootTaskSnapshot, String>? {
        val excluded = HashSet<String>(collectLauncherPackages(roots))
        excluded.addAll(extraExcluded)
        excluded.add(selfPackage)

        val candidates = ArrayList<Pair<RootTaskSnapshot, String>>()
        for (root in roots) {
            if (root.rootTaskId <= 0 || root.displayId != sourceDisplayId || !root.visible) continue
            if (root.activityType != ACTIVITY_TYPE_STANDARD && root.activityType != ACTIVITY_TYPE_UNDEFINED) continue
            if (root.windowingMode == WINDOWING_MODE_PINNED) continue
            val pkg = resolvePackage(root, selfPackage, excluded) ?: continue
            if (!isSingleAppRoot(root, pkg)) continue
            candidates.add(root to pkg)
        }
        if (candidates.isEmpty()) return null

        val comparator = Comparator<Pair<RootTaskSnapshot, String>> { a, b ->
            val ra = a.first
            val rb = b.first
            val freeformCmp = (rb.windowingMode == WINDOWING_MODE_FREEFORM)
                .compareTo(ra.windowingMode == WINDOWING_MODE_FREEFORM)
            if (freeformCmp != 0) return@Comparator freeformCmp
            val focusedCmp = rb.isFocused.compareTo(ra.isFocused)
            if (focusedCmp != 0) return@Comparator focusedCmp
            ra.zOrder.compareTo(rb.zOrder)
        }
        return candidates.minWithOrNull(comparator)
    }

    fun selectByPackage(
        roots: List<RootTaskSnapshot>,
        sourceDisplayId: Int,
        packageName: String
    ): RootTaskSnapshot? {
        if (packageName.isBlank()) return null
        val candidates = roots.filter { root ->
            root.rootTaskId > 0 &&
                root.displayId == sourceDisplayId &&
                matchesPackage(root, packageName) &&
                isSingleAppRoot(root, packageName)
        }
        if (candidates.isEmpty()) return null

        val comparator = Comparator<RootTaskSnapshot> { a, b ->
            val visCmp = b.visible.compareTo(a.visible)
            if (visCmp != 0) return@Comparator visCmp
            val freeformCmp = (b.windowingMode == WINDOWING_MODE_FREEFORM)
                .compareTo(a.windowingMode == WINDOWING_MODE_FREEFORM)
            if (freeformCmp != 0) return@Comparator freeformCmp
            val focusedCmp = b.isFocused.compareTo(a.isFocused)
            if (focusedCmp != 0) return@Comparator focusedCmp
            val singleChildCmp = (b.childTaskIds.size <= 1).compareTo(a.childTaskIds.size <= 1)
            if (singleChildCmp != 0) return@Comparator singleChildCmp
            a.zOrder.compareTo(b.zOrder)
        }
        return candidates.minWithOrNull(comparator)
    }
}
