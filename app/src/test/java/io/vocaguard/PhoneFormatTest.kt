package io.vocaguard

import io.vocaguard.data.PhoneFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneFormatTest {

    @Test fun dialable_addsPlusToBareInternational() {
        assertEquals("+972543532522", PhoneFormat.dialable("972543532522"))
        assertEquals("+13373828491", PhoneFormat.dialable("13373828491"))
    }

    @Test fun dialable_keepsLocalAndPlusForms() {
        assertEquals("0543532522", PhoneFormat.dialable("054-353-2522"))
        assertEquals("+972543532522", PhoneFormat.dialable("+972 54-353-2522"))    }

    @Test fun display_israeliNumbersInLocalForm() {
        assertEquals("054-353-2522", PhoneFormat.display("972543532522"))
        assertEquals("03-374-1493", PhoneFormat.display("97233741493"))
        assertEquals("054-353-2522", PhoneFormat.display("0543532522"))
        assertEquals("13373828491", PhoneFormat.display("13373828491"))
    }

    @Test fun hiddenCallers() {
        assertTrue(PhoneFormat.isHidden(""))
        assertTrue(PhoneFormat.isHidden("anonymous"))
        assertTrue(PhoneFormat.isHidden("0000000000"))
        assertFalse(PhoneFormat.isHidden("972543532522"))
    }
}
