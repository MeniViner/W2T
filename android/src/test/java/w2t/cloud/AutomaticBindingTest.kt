package w2t.cloud

import org.junit.Assert.*
import org.junit.Test
import w2t.drive.*

class AutomaticBindingTest {
    @Test fun firstSetupCreatesOnlyOnConfirmedAbsence() {
        assertTrue(allowAutomaticBinding(Discovery.Missing,false,false,false))
        assertFalse(allowAutomaticBinding(Discovery.Missing,true,false,false))
        assertFalse(allowAutomaticBinding(Discovery.Ambiguous,false,false,false))
        assertFalse(allowAutomaticBinding(Discovery.Inaccessible,false,false,false))
    }

    @Test fun automaticOpenRespectsLocksAndEncryption() {
        val plain = Discovery.Found(CloudDrive(7,15,"#w2t-v3:test"))
        assertTrue(allowAutomaticBinding(plain,true,false,false))
        assertFalse(allowAutomaticBinding(plain,true,true,false))
        assertFalse(allowAutomaticBinding(plain,true,false,true))
        assertFalse(allowAutomaticBinding(Discovery.Found(CloudDrive(7,15,"protected")),true,false,false))
    }
}
