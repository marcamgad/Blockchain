package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-152] Queued actuator writes run only for the applied block, and nothing else stays queued. */
class HardwareQueueTest {

    @Test
    void onlyTheAppliedBlocksActionsRunAndTheQueueEmpties() throws Exception {
        HardwareManager hw = new HardwareManager();
        hw.queueActuator("SIMULATION_123", 100L, 7L);   // a block-building simulation
        hw.queueActuator("rejected-block", 100L, 8L);
        hw.queueActuator("applied-block", 100L, 9L);
        hw.commitDeferredActions("applied-block");
        assertThat(hw.pendingActionCount()).as("simulation and rejected entries are dropped").isZero();
        assertThat(hw.getActuatorState(100L)).isEqualTo(9L);
    }

    @Test
    void actionsOfBlocksAwaitingFinalityAreKept() throws Exception {
        HardwareManager hw = new HardwareManager();
        hw.queueActuator("final-block", 100L, 1L);
        hw.queueActuator("awaiting-block", 100L, 2L);
        hw.queueActuator("SIMULATION_9", 100L, 3L);
        hw.commitDeferredActions("final-block", java.util.Set.of("awaiting-block"));
        assertThat(hw.getActuatorState(100L)).isEqualTo(1L);
        assertThat(hw.pendingActionCount()).as("only the awaiting block's action remains").isEqualTo(1);
        hw.commitDeferredActions("awaiting-block", java.util.Set.of());
        assertThat(hw.getActuatorState(100L)).isEqualTo(2L);
    }

    @Test
    void theQueueIsBounded() throws Exception {
        HardwareManager hw = new HardwareManager();
        for (int i = 0; i < HardwareManager.MAX_DEFERRED + 50; i++) hw.queueActuator("SIMULATION_" + i, 100L, i);
        assertThat(hw.pendingActionCount()).isEqualTo(HardwareManager.MAX_DEFERRED);
    }
}
