package pl.cgconnector.app.ui.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.serialization.Serializable
import pl.cgconnector.app.R
import pl.cgconnector.app.StartScreen
import pl.cgconnector.app.ui.activities.ActivitiesRoute
import pl.cgconnector.app.ui.detail.ActivityDetailRoute
import pl.cgconnector.app.ui.goal.GoalEditorRoute
import pl.cgconnector.app.ui.hrzones.HrZonesRoute
import pl.cgconnector.app.ui.plan.PlanWorkoutRoute
import pl.cgconnector.app.ui.progress.ProgressCategoryRoute
import pl.cgconnector.app.ui.progress.ProgressRoute
import pl.cgconnector.app.ui.progress.TagProgressRoute
import pl.cgconnector.app.ui.queue.QueueRoute
import pl.cgconnector.app.ui.settings.SettingsRoute
import pl.cgconnector.app.ui.setup.SetupRoute
import pl.cgconnector.app.ui.today.TodayRoute
import pl.cgconnector.app.ui.vo2max.Vo2MaxRoute
import pl.cgconnector.app.domain.workout.WorkoutSport
import pl.cgconnector.app.ui.workout.FreeformWizardRoute
import pl.cgconnector.app.ui.workout.FreeformWizardViewModel
import pl.cgconnector.app.ui.workout.NewWorkoutButton
import pl.cgconnector.app.ui.workout.RunningWizardRoute
import pl.cgconnector.app.ui.workout.RunningWizardViewModel
import pl.cgconnector.app.ui.workout.StrengthWizardRoute
import pl.cgconnector.app.ui.workout.StrengthWizardViewModel
import kotlin.reflect.KClass

@Serializable
data object SettingsDestination

@Serializable
data object SetupDestination

@Serializable
data object ActivitiesDestination

/** Nazwa pola musi zgadzać się z `ActivityDetailViewModel.ARG_ACTIVITY_ID`. */
@Serializable
data class ActivityDetailDestination(val activityId: Long)

@Serializable
data object Vo2MaxDestination

@Serializable
data object TodayDestination

@Serializable
data object GoalEditorDestination

@Serializable
data object HrZonesDestination

@Serializable
data object QueueDestination

@Serializable
data object ProgressDestination

/** [type]: `running` | `strength` | `climbing`; nazwa pola = `ProgressTagsViewModel.ARG_TYPE`. */
@Serializable
data class ProgressCategoryDestination(val type: String)

/** [exercise]: nazwa ćwiczenia z Garmina albo null (ekran tagu); nazwy pól = `TagProgressViewModel.ARG_*`. */
@Serializable
data class TagProgressDestination(
    val tag: String,
    val exercise: String? = null,
)

/**
 * Kreator treningu z krokami. [sport]: `running`, `cycling` albo `swimming` (`RunningWizardViewModel.ARG_SPORT`).
 * [copyFromId]: id wpisu Planu do skopiowania; nazwa pola = `RunningWizardViewModel.ARG_COPY_FROM_ID`.
 */
@Serializable
data class RunningWizardDestination(
    val sport: String = "running",
    val copyFromId: Long = RunningWizardViewModel.NO_COPY,
    /** Id wpisu Planu do edycji (zastąpienia); nazwa pola = `RunningWizardViewModel.ARG_REPLACE_ID`. */
    val replaceId: Long = RunningWizardViewModel.NO_COPY,
)

/** [copyFromId]: id wpisu Planu do skopiowania; nazwa pola = `StrengthWizardViewModel.ARG_COPY_FROM_ID`. */
@Serializable
data class StrengthWizardDestination(
    val copyFromId: Long = StrengthWizardViewModel.NO_COPY,
    /** Id wpisu Planu do edycji (zastąpienia); nazwa pola = `StrengthWizardViewModel.ARG_REPLACE_ID`. */
    val replaceId: Long = StrengthWizardViewModel.NO_COPY,
)

/** [id]: wiersz kolejki Planu; nazwa pola = `PlanWorkoutViewModel.ARG_ID`. */
@Serializable
data class PlanWorkoutDestination(val id: Long)

/** [sport]: `other` albo `bouldering`; nazwy pól = stałe `FreeformWizardViewModel.ARG_*`. */
@Serializable
data class FreeformWizardDestination(
    val sport: String = "other",
    val copyFromId: Long = FreeformWizardViewModel.NO_COPY,
)

/** Zakładki dolnego paska. */
private enum class TopLevel(
    val destination: Any,
    val route: KClass<*>,
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int,
) {
    TODAY(TodayDestination, TodayDestination::class, R.string.nav_today, R.drawable.ic_nav_today),
    ACTIVITIES(ActivitiesDestination, ActivitiesDestination::class, R.string.nav_activities, R.drawable.ic_nav_activities),
    QUEUE(QueueDestination, QueueDestination::class, R.string.nav_queue, R.drawable.ic_nav_queue),
    PROGRESS(ProgressDestination, ProgressDestination::class, R.string.nav_progress, R.drawable.ic_nav_progress),
    SETTINGS(SettingsDestination, SettingsDestination::class, R.string.nav_settings, R.drawable.ic_nav_settings),
}

@Composable
fun CgNavHost(start: StartScreen) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val showBottomBar = TopLevel.entries.any { tab -> currentDestination?.hasRoute(tab.route) == true }

    Scaffold(
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    TopLevel.entries.forEach { tab ->
                        val selected = currentDestination?.hierarchy?.any { it.hasRoute(tab.route) } == true
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navController.navigateToTab(tab.destination) },
                            icon = { Icon(painterResource(tab.icon), contentDescription = null) },
                            label = { Text(stringResource(tab.label)) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination =
                when (start) {
                    StartScreen.SETUP -> SetupDestination
                    StartScreen.SETTINGS -> SettingsDestination
                    StartScreen.HOME -> TodayDestination
                },
            // Ekrany mają własne Scaffoldy; wcięcia zużyte tutaj nie mogą być dodane drugi raz.
            modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding),
        ) {
            composable<SetupDestination> {
                // Po kreatorze (albo przejściu do ręcznej konfiguracji) kreator znika ze stosu.
                SetupRoute(
                    onFinished = {
                        navController.navigate(TodayDestination) {
                            popUpTo(navController.graph.id) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                    onManualSetup = {
                        navController.navigate(SettingsDestination) {
                            popUpTo(navController.graph.id) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable<SettingsDestination> {
                SettingsRoute(
                    onSaved = {
                        navController.navigate(TodayDestination) {
                            popUpTo(navController.graph.id) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                    onOpenHrZones = { navController.navigate(HrZonesDestination) },
                )
            }
            composable<HrZonesDestination> { HrZonesRoute(onBack = { navController.popBackStack() }) }
            composable<ActivitiesDestination> {
                ActivitiesRoute(
                    onOpenSettings = { navController.navigateToTab(SettingsDestination) },
                    onOpenActivity = { id -> navController.navigate(ActivityDetailDestination(id)) },
                )
            }
            composable<ActivityDetailDestination> {
                ActivityDetailRoute(onBack = { navController.popBackStack() })
            }
            composable<TodayDestination> {
                TodayRoute(
                    onOpenPlan = { navController.navigateToTab(QueueDestination) },
                    onOpenVo2Max = { navController.navigate(Vo2MaxDestination) },
                    onOpenSettings = { navController.navigateToTab(SettingsDestination) },
                    onOpenGoal = { navController.navigate(GoalEditorDestination) },
                    onOpenActivity = { id -> navController.navigate(ActivityDetailDestination(id)) },
                )
            }
            composable<GoalEditorDestination> { GoalEditorRoute(onDone = { navController.popBackStack() }) }
            composable<Vo2MaxDestination> { Vo2MaxRoute(onBack = { navController.popBackStack() }) }
            composable<QueueDestination> {
                QueueRoute(
                    onCopy = { item ->
                        when (item.sport) {
                            WorkoutSport.RUNNING, WorkoutSport.CYCLING, WorkoutSport.SWIMMING ->
                                navController.navigate(RunningWizardDestination(item.sport.apiValue, copyFromId = item.id))
                            WorkoutSport.STRENGTH -> navController.navigate(StrengthWizardDestination(copyFromId = item.id))
                            WorkoutSport.OTHER, WorkoutSport.BOULDERING ->
                                navController.navigate(FreeformWizardDestination(item.sport.apiValue, copyFromId = item.id))
                            null -> Unit
                        }
                    },
                    onOpen = { item -> navController.navigate(PlanWorkoutDestination(item.id)) },
                    floatingActionButton = {
                        NewWorkoutButton(
                            onNewSteps = { sport -> navController.navigate(RunningWizardDestination(sport.apiValue)) },
                            onNewStrength = { navController.navigate(StrengthWizardDestination()) },
                            onNewFreeform = { sport -> navController.navigate(FreeformWizardDestination(sport.apiValue)) },
                        )
                    },
                )
            }
            composable<PlanWorkoutDestination> {
                PlanWorkoutRoute(
                    onBack = { navController.popBackStack() },
                    onEdit = { item ->
                        when (item.sport) {
                            WorkoutSport.RUNNING, WorkoutSport.CYCLING, WorkoutSport.SWIMMING ->
                                navController.navigate(RunningWizardDestination(item.sport.apiValue, replaceId = item.id))
                            WorkoutSport.STRENGTH -> navController.navigate(StrengthWizardDestination(replaceId = item.id))
                            else -> Unit
                        }
                    },
                )
            }
            composable<ProgressDestination> {
                ProgressRoute(onOpenCategory = { type -> navController.navigate(ProgressCategoryDestination(type.apiValue)) })
            }
            composable<ProgressCategoryDestination> {
                ProgressCategoryRoute(
                    onBack = { navController.popBackStack() },
                    onOpenTag = { tag -> navController.navigate(TagProgressDestination(tag.key)) },
                )
            }
            composable<TagProgressDestination> { entry ->
                val tag = entry.toRoute<TagProgressDestination>().tag
                TagProgressRoute(
                    onBack = { navController.popBackStack() },
                    onOpenExercise = { exercise -> navController.navigate(TagProgressDestination(tag, exercise)) },
                    onOpenActivity = { id -> navController.navigate(ActivityDetailDestination(id)) },
                )
            }
            composable<RunningWizardDestination> {
                // Po edycji wracamy do Planu, nie do szczegółów zastąpionego wpisu.
                RunningWizardRoute(
                    onDone = { navController.popBackStack() },
                    onSaved = { if (!navController.popBackStack(QueueDestination, inclusive = false)) navController.popBackStack() },
                )
            }
            composable<StrengthWizardDestination> {
                // Po edycji wracamy do Planu, nie do szczegółów zastąpionego wpisu.
                StrengthWizardRoute(
                    onDone = { navController.popBackStack() },
                    onSaved = { if (!navController.popBackStack(QueueDestination, inclusive = false)) navController.popBackStack() },
                )
            }
            composable<FreeformWizardDestination> { FreeformWizardRoute(onDone = { navController.popBackStack() }) }
        }
    }
}

/**
 * Standardowe przełączanie zakładek: jedna kopia ekranu, zachowany stan, „wstecz” wraca do zakładki Dziś.
 * Po pierwszej konfiguracji korzeniem stosu jest Dziś, a nie startowy ekran grafu (Ustawienia).
 */
private fun NavHostController.navigateToTab(destination: Any) {
    val rootId =
        runCatching { getBackStackEntry(TodayDestination).destination.id }.getOrNull()
            ?: graph.findStartDestination().id
    navigate(destination) {
        popUpTo(rootId) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
