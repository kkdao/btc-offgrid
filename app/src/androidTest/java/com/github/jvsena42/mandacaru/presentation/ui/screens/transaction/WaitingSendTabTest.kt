package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.jvsena42.mandacaru.R
import com.github.jvsena42.mandacaru.data.wallet.BuiltOutput
import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.presentation.ui.components.isOpenTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The app builds the tab next to the open one too, here the Wallet tab with a transaction waiting. */
@RunWith(AndroidJUnit4::class)
class WaitingSendTabTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val pager = PagerState(currentPage = 0) { 2 }

    private val title =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.transactions).lowercase()

    private val waiting = SendUiState(
        built = BuiltSend(
            psbtBase64 = "cHNidP8B",
            inputs = emptyList(),
            outputs = listOf(BuiltOutput("tb1qexample", 5_000, OutputKind.RECIPIENT)),
            feeSats = 200,
            feeRateSatPerVb = 1.0,
        ),
    )

    private fun show(isWalletOpen: () -> Boolean) = composeRule.setContent {
        HorizontalPager(state = pager, modifier = Modifier.height(300.dp), beyondViewportPageCount = 1) { page ->
            if (page == 0) {
                Text("another tab", modifier = Modifier.fillMaxSize())
            } else {
                ScreenTransactionContent(
                    uiState = TransactionUiState(),
                    onAction = {},
                    sendState = waiting,
                    bottomContentPadding = 120.dp,
                    isOpenTab = isWalletOpen(),
                )
            }
        }
    }

    @Test
    fun aWaitingSendDoesNotPullTheAppToTheWalletTab_andIsScrolledToOnceThatTabIsOpened() {
        show { pager.isOpenTab(1) }
        composeRule.waitForIdle()
        assertEquals(0, pager.currentPage)

        composeRule.runOnIdle { pager.requestScrollToPage(1) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("text_send_not_sent").assertIsDisplayed()
        // Scrolled away, so the line above is not on screen by itself.
        composeRule.onNodeWithText(title).assertIsNotDisplayed()
    }

    @Test
    fun aTabThatIsBeingLeftIsNoLongerTheOpenOne() {
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            scope = rememberCoroutineScope()
            HorizontalPager(state = pager, beyondViewportPageCount = 1) { Text("tab $it", modifier = Modifier.fillMaxSize()) }
        }
        composeRule.waitForIdle()
        assertTrue(pager.isOpenTab(0))

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { scope.launch { pager.animateScrollToPage(1) } }
        composeRule.mainClock.advanceTimeBy(100)
        assertEquals("still gliding", 0, pager.settledPage)
        assertFalse(pager.isOpenTab(0))

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertTrue(pager.isOpenTab(1))
    }

    /** What the test above guards against: the scroll moves the tabs too, not only the page. */
    @Test
    fun aScrollOnATabThatIsNotOpenOpensIt() {
        show { true }
        composeRule.waitUntil(timeoutMillis = 5_000) { pager.currentPage == 1 }
    }
}
