package com.tallyzero.app.feature.shell

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.EventRepeat
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.vector.ImageVector
import com.tallyzero.app.core.network.UserDto
import com.tallyzero.app.core.theme.ThemeMode
import com.tallyzero.app.feature.auth.AuthUiState
import com.tallyzero.app.feature.budget.BudgetItemTransactionsScreen
import com.tallyzero.app.feature.budget.BudgetScreen
import com.tallyzero.app.feature.budget.BudgetViewModel
import com.tallyzero.app.feature.recurring.RecurringScreen
import com.tallyzero.app.feature.recurring.RecurringViewModel
import com.tallyzero.app.feature.reports.ExportsRepository
import com.tallyzero.app.feature.reports.ReportsScreen
import com.tallyzero.app.feature.reports.ReportsViewModel
import com.tallyzero.app.feature.settings.SettingsScreen
import com.tallyzero.app.feature.settings.SettingsViewModel
import com.tallyzero.app.feature.transactions.TransactionsScreen
import com.tallyzero.app.feature.transactions.TransactionsViewModel

enum class MainTab(val label: String, val icon: ImageVector) {
    BUDGET("Budget", Icons.Outlined.AccountBalanceWallet),
    TRANSACTIONS("Transactions", Icons.AutoMirrored.Outlined.ReceiptLong),
    RECURRING("Recurring", Icons.Outlined.EventRepeat),
    REPORTS("Reports", Icons.Outlined.BarChart),
    SETTINGS("Settings", Icons.Outlined.Settings),
}

/**
 * Picks one uniform label style for all bottom-nav tabs: the largest step of
 * [NavLabelScaleSteps] whose rendering of the longest tab label fits inside one tab slot.
 * Wide screens (e.g. ~412dp) keep the full 12sp; narrower screens step down only as far
 * as needed. The choice is cached until the bar width, density, font scale or base style changes.
 */
@Composable
private fun rememberNavLabelStyle(barWidthPx: Int): TextStyle {
    val baseStyle = MaterialTheme.typography.labelMedium
    val density = LocalDensity.current
    val fontScale = density.fontScale
    val textMeasurer = rememberTextMeasurer()
    val longestLabel = remember { MainTab.entries.maxBy { it.label.length }.label }
    val tabCount = MainTab.entries.size

    return remember(barWidthPx, density, fontScale, baseStyle, textMeasurer) {
        val candidates = NavLabelScaleSteps.map { step ->
            baseStyle.copy(
                fontSize = step.fontSizeSp.sp,
                lineHeight = (step.fontSizeSp + 4f).sp,
                letterSpacing = step.letterSpacingSp.sp,
            )
        }
        val breathingRoomPx = with(density) { NAV_LABEL_BREATHING_ROOM_DP.dp.toPx() }
        val availablePx = availableTabWidthPx(barWidthPx.toFloat(), tabCount, breathingRoomPx)
        val widths = candidates.map { style ->
            textMeasurer.measure(
                text = AnnotatedString(longestLabel),
                style = style,
                maxLines = 1,
                softWrap = false,
            ).size.width.toFloat()
        }
        candidates[selectLargestFittingIndex(widths, availablePx)]
    }
}

@Composable
fun MainShellScreen(
    budgetViewModel: BudgetViewModel,
    transactionsViewModel: TransactionsViewModel,
    recurringViewModel: RecurringViewModel,
    reportsViewModel: ReportsViewModel,
    exportsRepository: ExportsRepository,
    settingsViewModel: SettingsViewModel,
    user: UserDto,
    uiState: AuthUiState,
    onServerUrlChange: (String) -> Unit,
    onTestServer: () -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onSignOut: () -> Unit,
) {
    var selectedTab by rememberSaveable { mutableStateOf(MainTab.BUDGET) }
    var openBudgetId by rememberSaveable { mutableStateOf<String?>(null) }
    var openLineItemId by rememberSaveable { mutableStateOf<String?>(null) }
    // Lives above the item-detail swap so leaving BudgetScreen does not drop the scroll position.
    val budgetListState = rememberLazyListState()
    val budgetListMonthKey = rememberSaveable { mutableStateOf<String?>(null) }

    val hasOpenLineItem = openBudgetId != null && openLineItemId != null

    BackHandler(enabled = hasOpenLineItem) {
        openBudgetId = null
        openLineItemId = null
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val configuration = LocalConfiguration.current
                // Exact container width (handles split-screen / foldables); fall back to the
                // configuration width if the parent ever leaves the width unbounded.
                val barWidthPx = if (constraints.hasBoundedWidth) {
                    constraints.maxWidth
                } else {
                    with(density) { configuration.screenWidthDp.dp.roundToPx() }
                }
                val navLabelStyle = rememberNavLabelStyle(barWidthPx)
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                ) {
                    MainTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = selectedTab == tab,
                            onClick = {
                                openBudgetId = null
                                openLineItemId = null
                                selectedTab = tab
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = {
                                Text(
                                    tab.label,
                                    modifier = Modifier.wrapContentWidth(
                                        align = Alignment.CenterHorizontally,
                                        unbounded = true,
                                    ),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Visible,
                                    style = navLabelStyle,
                                )
                            },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            val bId = openBudgetId
            val itemId = openLineItemId
            if (bId != null && itemId != null) {
                BudgetItemTransactionsScreen(
                    budgetId = bId,
                    lineItemId = itemId,
                    viewModel = budgetViewModel,
                    transactionsViewModel = transactionsViewModel,
                    onBack = {
                        openBudgetId = null
                        openLineItemId = null
                    },
                )
            } else {
                when (selectedTab) {
                    MainTab.BUDGET -> BudgetScreen(
                        viewModel = budgetViewModel,
                        onOpenLineItem = { budgetId, lineItemId ->
                            openBudgetId = budgetId
                            openLineItemId = lineItemId
                        },
                        listState = budgetListState,
                        listMonthKey = budgetListMonthKey,
                    )
                    MainTab.TRANSACTIONS -> TransactionsScreen(
                        viewModel = transactionsViewModel,
                        onGoToBudget = { selectedTab = MainTab.BUDGET },
                    )
                    MainTab.RECURRING -> RecurringScreen(
                        viewModel = recurringViewModel,
                        onOpenLineItem = { budgetId, lineItemId ->
                            openBudgetId = budgetId
                            openLineItemId = lineItemId
                        },
                        onGoToBudget = { selectedTab = MainTab.BUDGET },
                    )
                    MainTab.REPORTS -> ReportsScreen(
                        viewModel = reportsViewModel,
                        exportsRepository = exportsRepository,
                    )
                    MainTab.SETTINGS -> SettingsScreen(
                        viewModel = settingsViewModel,
                        user = user,
                        authUiState = uiState,
                        onServerUrlChange = onServerUrlChange,
                        onTestServer = onTestServer,
                        onThemeModeChange = onThemeModeChange,
                        onSignOut = onSignOut,
                    )
                }
            }
        }
    }
}
