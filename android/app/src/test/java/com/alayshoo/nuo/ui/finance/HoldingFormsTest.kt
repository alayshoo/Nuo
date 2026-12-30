package com.alayshoo.nuo.ui.finance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

class HoldingFormsTest {
    @Test
    fun amountsAreReadHoweverTheyAreTyped() {
        assertEquals(BigDecimal("1250.50"), number("1250.50"))
        assertEquals(BigDecimal("1250.50"), number("1250,50"))
        assertEquals(BigDecimal("1250.50"), number("1.250,50"))
        assertEquals(BigDecimal("1250.50"), number("1,250.50"))
        assertEquals(BigDecimal("-20"), number("-20"))
        assertNull(number(""))
        assertNull(number("1.2.3"))
        assertNull(number("-"))
        // Amounts are written as the app shows them: a lone separator before three digits groups thousands.
        assertEquals(BigDecimal("1250"), number("1,250", money = true))
        assertEquals(BigDecimal("1250"), number("1.250", money = true))
        assertEquals(BigDecimal("0.125"), number("0.125", money = true))
        assertEquals(BigDecimal("12.5"), number("12,5", money = true))
        assertEquals(BigDecimal("1250000"), number("1.250.000", money = true))
        assertEquals(BigDecimal("1250000.5"), number("1,250,000.5", money = true))
        // Units are not money: 0.125 bitcoin, 1.250 shares.
        assertEquals(BigDecimal("1.250"), number("1.250"))
        assertEquals(BigDecimal("1.25"), number("1,25"))
        assertNull(number("1,25,0"))
        assertNull(number("1.250,5.0"))
        assertNull(number("12e3"))
        assertNull(number("1,2.5", money = true))
        assertEquals(BigDecimal("12345.5"), number("12,345.5", money = true))
    }

    @Test
    fun formsComeBackFromTheirCodes() {
        for (f in listOf(Form.Inst(0), Form.Inst(3), Form.Class(2), Form.Prod(0, institutionId = 3), Form.Prod(5), Form.Snap(0, productId = 5), Form.Snap(9))) {
            assertEquals(f, Form.of(f.code))
        }
        assertNull(Form.of("zz1"))
    }

    /** A goal's price and what goes towards it are money too: written as the app shows them, thousands are thousands. */
    @Test
    fun goalAmountsAreReadLikeAnyOther() {
        assertEquals(BigDecimal("25000"), typedOf("25,000"))
        assertEquals(BigDecimal("1250"), typedOf("1.250"))
        assertEquals(BigDecimal("1250.50"), typedOf("1,250.50"))
        assertEquals(BigDecimal("12.5"), typedOf("12,5"))
        assertEquals(BigDecimal("1.250"), typedOf("1.250", units = true))
        assertNull(typedOf("0"))
        assertNull(typedOf(""))
    }
}
