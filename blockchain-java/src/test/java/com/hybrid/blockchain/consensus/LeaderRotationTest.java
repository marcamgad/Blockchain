package com.hybrid.blockchain.consensus;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Config;
import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-191] Found in the 2026-11-25 harness run: the leader changed only on a view change, so one
 * validator led 47 of 53 blocks and took 47 of 53 rewards. The leader now rotates every
 * Config.LEADER_TERM_BLOCKS blocks inside a view; a view change still moves it on by one.
 */
class LeaderRotationTest {

    private final TestKeyPair[] k = {new TestKeyPair(1), new TestKeyPair(2), new TestKeyPair(3), new TestKeyPair(4)};

    private PBFTConsensus node(int self) {
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus c = new PBFTConsensus(set, k[self].getAddress(), k[self].getPrivateKey());
        c.setTimeout(600_000);
        return c;
    }

    @Test
    @DisplayName("in one view every validator leads exactly T of every n*T heights, in terms of T")
    void leadersRotateEveryTerm() {
        PBFTConsensus c = node(0);
        try {
            int t = Config.LEADER_TERM_BLOCKS, n = k.length;
            assertThat(t).isEqualTo(2);
            Map<String, Integer> led = new HashMap<>();
            List<String> schedule = new ArrayList<>();
            for (long h = 0; h < 10L * n * t; h++) {
                String l = c.selectLeader(0, h);
                schedule.add(l);
                led.merge(l, 1, Integer::sum);
            }
            assertThat(led).hasSize(n);
            assertThat(led.values()).allMatch(x -> x == 10 * t);
            for (int h = 0; h < schedule.size(); h++) {
                if (h % t != 0) assertThat(schedule.get(h)).as("same leader inside a term").isEqualTo(schedule.get(h - 1));
                else if (h > 0) assertThat(schedule.get(h)).as("new leader at a term boundary").isNotEqualTo(schedule.get(h - 1));
            }
        } finally {
            c.shutdown();
        }
    }

    @Test
    @DisplayName("a proposal is accepted only from the leader of its own height")
    void proposalCheckedAgainstTheLeaderOfItsHeight() {
        PBFTConsensus c = node(0);
        try {
            long h = Config.LEADER_TERM_BLOCKS;   // first height of the second term
            String leaderH = c.selectLeader(0, h), viewLeader = c.selectLeader(0, 0);
            assertThat(leaderH).isNotEqualTo(viewLeader);
            Block fromTermLeader = new Block((int) h, 1L, List.of(), "00", 0, "00");
            fromTermLeader.setValidatorId(leaderH);
            Block fromViewLeader = new Block((int) h, 1L, List.of(), "00", 0, "00");
            fromViewLeader.setValidatorId(viewLeader);
            assertThat(c.isFromCurrentLeader(fromTermLeader)).isTrue();
            assertThat(c.isFromCurrentLeader(fromViewLeader)).as("view-0 leader outside its term").isFalse();
        } finally {
            c.shutdown();
        }
    }

    @Test
    @DisplayName("a view change still moves the leader of a height on by one")
    void viewChangeShiftsTheSchedule() {
        PBFTConsensus c = node(0);
        try {
            List<String> sorted = new ArrayList<>();
            for (TestKeyPair t : k) sorted.add(t.getAddress());
            java.util.Collections.sort(sorted);
            for (long h = 0; h < 20; h++) {
                int i0 = sorted.indexOf(c.selectLeader(0, h)), i1 = sorted.indexOf(c.selectLeader(1, h));
                assertThat(i1).isEqualTo((i0 + 1) % sorted.size());
            }
        } finally {
            c.shutdown();
        }
    }
}
