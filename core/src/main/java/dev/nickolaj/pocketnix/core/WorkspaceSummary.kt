package dev.nickolaj.pocketnix.core

/** Summary of one guest workspace for the shell's overview, page list, and bar. */
data class WorkspaceSummary(
    val id: String,
    val name: String,
    val local: Boolean,
    val status: GuestStatus,
    /** True when this guest has a running/connected engine (even if not focused). */
    val connected: Boolean,
    /** True when this guest is watched while disconnected. */
    val watched: Boolean = false,
    /** Status detail from the watch stream when disconnected and watched; null otherwise. */
    val watchDetail: String? = null,
    /** Number of open window pages (excluding the launcher). */
    val pages: Int = 0,
    /** Titles of open pages, for compact previews in adjacent overview workspaces. */
    val pageTitles: List<String> = emptyList(),
    /** Number of pages wanting attention. */
    val attention: Int = 0,
    /** True when this is the currently focused workspace. */
    val focused: Boolean = false
)
