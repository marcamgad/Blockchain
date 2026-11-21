package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.io.File;
import java.math.BigInteger;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Validates that multiple nodes running the same smart contract
 * reach the same hardware state and state root.
 */
public class IoTEndToEndTest {

    @Test
    public void testMultiNodeConsensus() throws Exception {
        String dir1 = "test-data-1-" + UUID.randomUUID().toString();
        String dir2 = "test-data-2-" + UUID.randomUUID().toString();
        
        File f1 = new File(dir1);
        File f2 = new File(dir2);
        Blockchain node1 = null;
        Blockchain node2 = null;

        try {
            // Setup Validator Key
            BigInteger privateKey = new BigInteger("123456789");
            byte[] publicKey = Crypto.derivePublicKey(privateKey);
            Validator v1 = new Validator("V1", publicKey);
            PoAConsensus poa = new PoAConsensus(Collections.singletonList(v1));

            Mempool mem1 = new Mempool();
            Mempool mem2 = new Mempool();

            node1 = new Blockchain(new Storage(dir1, Config.STORAGE_AES_KEY), mem1, poa);
            node2 = new Blockchain(new Storage(dir2, Config.STORAGE_AES_KEY), mem2, poa);

        node1.init();

        // Ensure node2 starts from the exact same genesis
        node2.chain.clear();
        node2.chain.add(node1.getLatestBlock());
        // Since state is updated during genesis block creation in init, we should copy
        // it or just re-calc
        // In our case, genesis state is empty.

        // Setup a contract with capabilities
        String contractAddr = "0xCONTRACT";
        node1.getState().addCapability(contractAddr, new Capability(Capability.Type.WRITE_ACTUATOR, 100L));
        node2.getState().addCapability(contractAddr, new Capability(Capability.Type.WRITE_ACTUATOR, 100L));

        // PUSH 1 (Value), PUSH 100 (DeviceID), PUSH 2 (WRITE_ACTUATOR), SYSCALL, STOP
        java.nio.ByteBuffer code = java.nio.ByteBuffer.allocate(32);
        code.put(OpCode.PUSH.getByte()).putLong(1L);
        code.put(OpCode.PUSH.getByte()).putLong(100L);
        code.put(OpCode.PUSH.getByte()).putLong(2L);
        code.put(OpCode.SYSCALL.getByte());
        code.put(OpCode.STOP.getByte());

        java.math.BigInteger alicePriv = java.math.BigInteger.valueOf(456);
        byte[] alicePub = Crypto.derivePublicKey(alicePriv);
        String aliceAddr = Crypto.deriveAddress(alicePub);

        node1.getState().credit(aliceAddr, 1000);
        node2.getState().credit(aliceAddr, 1000);

        // [HC-142] the actuator program is the contract's deployed code. Before, the test sent it as
        // transaction data to an address without code, which is the attack HC-142 closes.
        node1.getState().ensure(contractAddr);
        node1.getState().setCode(contractAddr, code.array());
        node2.getState().ensure(contractAddr);
        node2.getState().setCode(contractAddr, code.array());

        Transaction tx = new Transaction.Builder()
                .type(Transaction.Type.CONTRACT)
                .to(contractAddr)
                .data(new byte[0])
                .fee(10)
                .nonce(1)
                .sign(alicePriv, alicePub);

        mem1.add(tx);
        Block b1 = node1.createBlock("V1", 10);
        poa.signBlock(b1, v1, privateKey);

        node1.applyBlock(b1);
        node2.applyBlock(b1);

        assertEquals(node1.getLatestBlock().getStateRoot(), node2.getLatestBlock().getStateRoot());

        // Finality: The block with the transaction is at index 1
        // We need 6 MORE blocks after it for it to be finalized (total chain size = 8)
        // Currently chain size is 2 (genesis + block with tx)
        for (int i = 0; i < 7; i++) {
            Block b = node1.createBlock("V1", 0);
            poa.signBlock(b, v1, privateKey);
            node1.applyBlock(b);
            node2.applyBlock(b);
        }

        // Now chain size is 9, so block at index 1 has 6 confirmations
        // Hardware actions should be committed
        assertEquals(1L, node1.getHardwareManager().getActuatorState(100L),
                "Actuator state should be 1 after finality");
        assertEquals(1L, node2.getHardwareManager().getActuatorState(100L),
                "Both nodes should have same actuator state");

        } finally {
            if (node1 != null && node1.getStorage() != null) node1.getStorage().close();
            if (node2 != null && node2.getStorage() != null) node2.getStorage().close();
            deleteDir(f1);
            deleteDir(f2);
        }
    }

    private void deleteDir(File file) {
        File[] contents = file.listFiles();
        if (contents != null) {
            for (File f : contents) {
                deleteDir(f);
            }
        }
        file.delete();
    }
}
