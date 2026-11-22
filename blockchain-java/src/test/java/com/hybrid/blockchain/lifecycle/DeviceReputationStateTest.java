package com.hybrid.blockchain.lifecycle;

import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.Storage;
import com.hybrid.blockchain.identity.SSIManager;
import com.hybrid.blockchain.reputation.ReputationEngine;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-167] Device reputation lives only in the replicated device record: node-local storage neither
 * overrides it on read nor receives it on write, so two nodes with different histories agree.
 */
class DeviceReputationStateTest {

    @SuppressWarnings("unchecked")
    private static void register(DeviceLifecycleManager m, String id) throws Exception {
        DeviceLifecycleManager.DeviceRecord r = new DeviceLifecycleManager.DeviceRecord(id, "TestMaker", "ModelX");
        r.setStatus(DeviceLifecycleManager.DeviceStatus.ACTIVE);
        r.setOwner("hbowner");
        r.setReputationScore(0.5);
        java.lang.reflect.Field f = DeviceLifecycleManager.class.getDeclaredField("deviceRegistry");
        f.setAccessible(true);
        ((Map<String, DeviceLifecycleManager.DeviceRecord>) f.get(m)).put(id, r);
    }

    @Test
    void storageDoesNotOverrideOrMirrorTheReplicatedScore() throws Exception {
        Storage storage = new Storage(Files.createTempDirectory("dev-rep-").toString(),
                HexUtils.decode("00112233445566778899001122334455"));
        try {
            DeviceLifecycleManager withStorage = new DeviceLifecycleManager(new SSIManager(), storage);
            DeviceLifecycleManager withoutStorage = new DeviceLifecycleManager(new SSIManager(), null);   // e.g. after a restart
            register(withStorage, "dev-1");
            register(withoutStorage, "dev-1");

            withStorage.recordDeviceActivity("dev-1", true);
            withoutStorage.recordDeviceActivity("dev-1", true);
            assertThat(withStorage.getDeviceRecord("dev-1").getReputationScore())
                    .isEqualTo(withoutStorage.getDeviceRecord("dev-1").getReputationScore());

            ReputationEngine.writeScore("dev-1", 0.01, storage);   // a stale node-local value
            assertThat(withStorage.getDeviceRecord("dev-1").getReputationScore()).as("not overridden by storage")
                    .isEqualTo(withoutStorage.getDeviceRecord("dev-1").getReputationScore());
        } finally {
            storage.close();
        }
    }
}
