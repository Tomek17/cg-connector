package pl.cgconnector.app.ui.navigation

import androidx.activity.BackEventCompat
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.unit.IntOffset
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import kotlin.reflect.KClass

/**
 * Animacje przejść między ekranami.
 *
 * - Wejście głębiej (szczegóły, kreator): nowy ekran wjeżdża z prawej na całą szerokość,
 *   poprzedni odsuwa się lekko w lewo (paralaksa).
 * - Cofanie: odwrotnie, ekran zjeżdża w prawo i odsłania poprzedni.
 * - Gest „wstecz” (predictive back, Android 14+): to samo cofanie, ale ekran idzie za palcem;
 *   po puszczeniu kończy się albo wraca na miejsce. Gest od prawej krawędzi przesuwa ekran w lewo.
 * - Zakładki dolnego paska i ekran powitalny: krótkie przenikanie („fade through”), bez przesuwania,
 *   bo zakładki leżą obok siebie, a nie jedna pod drugą.
 */
internal object NavTransitions {
    /** Ekrany, między którymi przejście jest przenikaniem, a nie przesuwaniem. */
    private val rootRoutes: List<KClass<*>> =
        listOf(
            TodayDestination::class,
            ActivitiesDestination::class,
            QueueDestination::class,
            ProgressDestination::class,
            SettingsDestination::class,
            SetupDestination::class,
        )

    /** Material 3 „emphasized decelerate”: szybki start, miękkie hamowanie. */
    private val Emphasized = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

    private const val PUSH_MS = 380
    private const val POP_MS = 320

    /** W geście czas animacji = postęp palca, więc krzywa liniowa, żeby ekran nie wyprzedzał palca. */
    private const val PREDICTIVE_MS = 300

    private const val FADE_IN_MS = 210
    private const val FADE_IN_DELAY_MS = 90
    private const val FADE_OUT_MS = 90

    /** Ułamek szerokości, o jaki przesuwa się ekran pod spodem. */
    private const val PARALLAX = 4

    private fun NavDestination.isRoot() = rootRoutes.any { hasRoute(it) }

    private fun AnimatedContentTransitionScope<NavBackStackEntry>.betweenRoots() =
        initialState.destination.isRoot() && targetState.destination.isRoot()

    private fun fadeThroughIn(): EnterTransition =
        fadeIn(tween(FADE_IN_MS, FADE_IN_DELAY_MS, LinearOutSlowInEasing)) +
            scaleIn(tween(FADE_IN_MS, FADE_IN_DELAY_MS, LinearOutSlowInEasing), initialScale = 0.96f)

    private fun fadeThroughOut(): ExitTransition = fadeOut(tween(FADE_OUT_MS, easing = FastOutLinearInEasing))

    val enter: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
        if (betweenRoots()) fadeThroughIn() else slideInHorizontally(tween(PUSH_MS, easing = Emphasized)) { it }
    }

    val exit: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
        if (betweenRoots()) {
            fadeThroughOut()
        } else {
            slideOutHorizontally(tween(PUSH_MS, easing = Emphasized)) { -it / PARALLAX }
        }
    }

    val popEnter: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
        if (betweenRoots()) fadeThroughIn() else slideInHorizontally(tween(POP_MS, easing = Emphasized)) { -it / PARALLAX }
    }

    val popExit: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
        if (betweenRoots()) fadeThroughOut() else slideOutHorizontally(tween(POP_MS, easing = Emphasized)) { it }
    }

    val predictivePopEnter: AnimatedContentTransitionScope<NavBackStackEntry>.(Int) -> EnterTransition = { edge ->
        if (betweenRoots()) {
            fadeIn(tween(PREDICTIVE_MS, easing = LinearEasing)) +
                scaleIn(tween(PREDICTIVE_MS, easing = LinearEasing), initialScale = 0.96f)
        } else {
            val sign = if (edge == BackEventCompat.EDGE_RIGHT) 1 else -1
            slideInHorizontally(tween<IntOffset>(PREDICTIVE_MS, easing = LinearEasing)) { sign * it / PARALLAX }
        }
    }

    val predictivePopExit: AnimatedContentTransitionScope<NavBackStackEntry>.(Int) -> ExitTransition = { edge ->
        if (betweenRoots()) {
            fadeOut(tween(PREDICTIVE_MS, easing = LinearEasing))
        } else {
            val sign = if (edge == BackEventCompat.EDGE_RIGHT) -1 else 1
            slideOutHorizontally(tween<IntOffset>(PREDICTIVE_MS, easing = LinearEasing)) { sign * it }
        }
    }
}
