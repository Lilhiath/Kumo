package com.example.tuio.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.navigation.NavBackStackEntry

/**
 * Screen transitions (Material 3 "shared axis X"): the new screen comes in from the side with a
 * short slide and a fade, the old one moves slightly the other way and fades out quickly.
 * Emphasized curves: fast start, soft landing. Back (button or predictive gesture) plays it in
 * reverse. Replaces Navigation's default (a linear 700 ms cross-fade, slow and flat).
 */
internal object Motion {
    /** Material "emphasized decelerate": things arrive quickly and settle softly. */
    private val Emphasized = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    private const val DURATION = 350
    private const val FADE_OUT = 120
    private const val FADE_IN = 230
    private const val FADE_IN_DELAY = 60

    private fun slideIn(fromRight: Boolean) = slideInHorizontally(tween(DURATION, easing = Emphasized)) { w ->
        if (fromRight) w / 5 else -w / 10
    } + fadeIn(tween(FADE_IN, delayMillis = FADE_IN_DELAY, easing = LinearOutSlowInEasing))

    private fun slideOut(toLeft: Boolean) = slideOutHorizontally(tween(DURATION, easing = Emphasized)) { w ->
        if (toLeft) -w / 10 else w / 5
    } + fadeOut(tween(FADE_OUT, easing = FastOutLinearInEasing))

    val enter: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = { slideIn(fromRight = true) }
    val exit: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = { slideOut(toLeft = true) }
    val popEnter: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = { slideIn(fromRight = false) }
    val popExit: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = { slideOut(toLeft = false) }
}
