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
    }

    @Test
    fun formsComeBackFromTheirCodes() {
        for (f in listOf(Form.Inst(0), Form.Inst(3), Form.Class(2), Form.Prod(0, institutionId = 3), Form.Prod(5), Form.Snap(0, productId = 5), Form.Snap(9))) {
            assertEquals(f, Form.of(f.code))
        }
        assertNull(Form.of("zz1"))
    }
}
