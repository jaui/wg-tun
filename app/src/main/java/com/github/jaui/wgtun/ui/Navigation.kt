package com.github.jaui.wgtun.ui

/**
 * Where the app currently is.
 *
 * Hand-rolled rather than `navigation-compose`. The whole graph is five destinations and the back
 * stack is never more than three deep; the library's route parsing, argument typing and
 * `NavBackStackEntry` scoping would all be machinery in service of a `when` block. It would also
 * be the app's first dependency that owns the shape of the UI layer.
 *
 * Encoded as strings because the stack is saved through a `SavedStateHandle`, and a `Bundle` takes
 * a `StringArrayList` without anything having to be `Parcelable`.
 */
internal sealed interface Screen {

    val route: String

    data object List : Screen {
        override val route: String get() = "list"
    }

    /** Read-only view of one profile. */
    data class Detail(val profileId: Long) : Screen {
        override val route: String get() = "detail:$profileId"
    }

    /** Editing one profile. Id 0 means a new one, matching `ProfileRepository.save`. */
    data class Editor(val profileId: Long) : Screen {
        override val route: String get() = "editor:$profileId"

        val isNew: Boolean get() = profileId == NEW_PROFILE_ID
    }

    data object Log : Screen {
        override val route: String get() = "log"
    }

    data object Settings : Screen {
        override val route: String get() = "settings"
    }

    companion object {
        const val NEW_PROFILE_ID = 0L

        /**
         * The inverse of [route].
         *
         * Anything unrecognised becomes [List]. A saved stack survives an app update, and an
         * older route left over from one is not worth crashing on.
         */
        fun of(route: String): Screen {
            val id = { route.substringAfter(':', "").toLongOrNull() ?: NEW_PROFILE_ID }
            return when {
                route == List.route -> List
                route == Log.route -> Log
                route == Settings.route -> Settings
                route.startsWith("detail:") -> Detail(id())
                route.startsWith("editor:") -> Editor(id())
                else -> List
            }
        }
    }
}
