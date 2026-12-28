package ai.opencode.feature.session

import ai.opencode.server.model.OpenCodeDelivery
import org.junit.Assert.assertEquals
import org.junit.Test

/** SMIOpenCode fork: which delivery a tap on Send sends with, per the Queue by Default setting. */
class DeliveryMenuTests {
    @Test fun tapSteersWhenQueueByDefaultIsOff() {
        assertEquals(OpenCodeDelivery.Steer, tapDelivery(false))
    }

    @Test fun tapQueuesWhenQueueByDefaultIsOn() {
        assertEquals(OpenCodeDelivery.Queue, tapDelivery(true))
    }
}
