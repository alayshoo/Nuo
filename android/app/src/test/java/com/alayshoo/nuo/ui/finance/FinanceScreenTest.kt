package com.alayshoo.nuo.ui.finance

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Institution
import com.alayshoo.nuo.finance.InstitutionType
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.alayshoo.nuo.ui.theme.Series
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class FinanceScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private fun owed(id: Long, date: String, value: String) = Snapshot(1, LocalDate.parse(date), BigDecimal(value), id = id)

    /** Owing less is a gain: from below zero, a share of the start would say it fell. */
    @Test
    fun payingOffADebtDoesntReadAsALoss() {
        val ledger = Ledger(
            institutions = listOf(Institution(1, "Bank", InstitutionType.Bank)),
            assetClasses = listOf(AssetClass(1, "Mortgage", Series.Teal, isLiability = true)),
            categories = emptyList(),
            products = listOf(Product(1, 1, 1, "Mortgage")),
            snapshots = listOf(owed(1, "2026-06-01", "10000"), owed(2, "2026-12-01", "9000")),
            transactions = emptyList(), records = emptyList(),
            today = LocalDate.parse("2026-12-09"),
        )
        compose.setContent { NuoTheme { FinanceScreen(ledger = ledger, widgets = emptyList(), period = Period.All) } }
        compose.onNodeWithText("+€1,000  ·  —").assertExists()
    }
}
