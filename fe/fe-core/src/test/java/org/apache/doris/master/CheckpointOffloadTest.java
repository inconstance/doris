// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package org.apache.doris.master;

import org.apache.doris.catalog.Env;
import org.apache.doris.ha.BDBHA;
import org.apache.doris.ha.FrontendNodeType;
import org.apache.doris.journal.JournalEntity;
import org.apache.doris.journal.bdbje.BDBEnvironment;
import org.apache.doris.journal.bdbje.BDBJournalCursor;
import org.apache.doris.persist.EditLog;
import org.apache.doris.persist.OperationType;
import org.apache.doris.system.Frontend;
import org.apache.doris.system.FrontendHbResponse;
import org.apache.doris.thrift.TCheckpointResources;
import org.apache.doris.thrift.TFrontendPingFrontendResult;
import org.apache.doris.thrift.TFrontendPingFrontendStatusCode;

import com.sleepycat.bind.tuple.LongBinding;
import com.sleepycat.je.Database;
import com.sleepycat.je.DatabaseConfig;
import com.sleepycat.je.DatabaseEntry;
import com.sleepycat.je.Environment;
import com.sleepycat.je.EnvironmentConfig;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.thrift.TDeserializer;
import org.apache.thrift.TSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheckpointOffloadTest {
    private CheckpointTask task(long epoch, long sequence) {
        return new CheckpointTask(1, epoch, sequence, 100, 300, "leader", "peer", System.currentTimeMillis() + 60000);
    }

    @Test
    void rejectsReplayedAndOutOfOrderAttempts() throws Exception {
        CheckpointWorker worker = new CheckpointWorker();
        worker.reserve(task(1, 4));
        assertThrows(IOException.class, () -> worker.reserve(task(1, 4)));
        assertThrows(IOException.class, () -> worker.reserve(task(1, 3)));
        worker.reserve(task(2, 1));
        assertThrows(IOException.class, () -> worker.reserve(task(1, 5)));
    }

    @Test
    void bindsTermAttemptAndEndpoints() throws Exception {
        String wire = task(5, 7).wire();
        String mac = CheckpointTask.sign("secret", wire);
        CheckpointTask.authenticate("secret", CheckpointTask.parse(wire).wire(), mac);
        for (String changed : new String[] {wire.replace(":5:7:", ":6:7:"), wire.replace(":5:7:", ":5:8:"),
                wire.replace("peer", "other"), wire.replace("300", "301"), "ack/" + wire}) {
            assertThrows(IOException.class, () -> CheckpointTask.authenticate("secret", changed, mac));
        }
        assertThrows(IOException.class, () -> CheckpointTask.authenticate("wrong", wire, mac));
        assertThrows(IOException.class, () -> CheckpointTask.parse(wire + ":unexpected"));
    }

    @Test
    void validatesProgressAndDeadline() throws Exception {
        CheckpointTask task = task(5, 7);
        assertEquals(210, task.completed(210).target);
        assertThrows(IOException.class, () -> task.completed(100));
        assertThrows(IOException.class, () -> task.completed(301));
        CheckpointTask expired = new CheckpointTask(1, 1, 2, 0, 100, "a", "b", 1);
        assertThrows(IOException.class, expired::remaining);
        assertEquals(300, CheckpointController.target(100, 300, 0));
        assertEquals(110, CheckpointController.target(100, 300, 10));
        assertEquals(300, CheckpointController.target(100, 300, Long.MAX_VALUE));
    }

    @Test
    void rejectsOldLeaderAndPromotedWorker() throws Exception {
        Env serving = mock(Env.class);
        BDBHA ha = mock(BDBHA.class);
        Frontend peer = mock(Frontend.class);
        Frontend leader = mock(Frontend.class);
        when(serving.isReady()).thenReturn(true);
        when(serving.getClusterId()).thenReturn(1);
        when(serving.getNodeName()).thenReturn("peer");
        when(serving.getFeByName("peer")).thenReturn(peer);
        when(serving.getFeByName("leader")).thenReturn(leader);
        when(serving.getHaProtocol()).thenReturn(ha);
        when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        CheckpointTask task = task(5, 1);
        try (MockedStatic<Env> statics = mockStatic(Env.class)) {
            statics.when(Env::getServingEnv).thenReturn(serving);
            task.check(false);
            assertThrows(IOException.class, () -> task(4, 1).check(false));
            assertThrows(IOException.class, () -> task.check(true));
            when(serving.isMaster()).thenReturn(true);
            assertThrows(IOException.class, () -> task.check(false));
        }
    }

    @Test
    void ranksReplicasByHeapAcrossRolesAndKeepsLeaderLast() {
        Frontend observer = new Frontend(FrontendNodeType.OBSERVER, "o", "localhost", 10);
        Frontend follower = new Frontend(FrontendNodeType.FOLLOWER, "f", "localhost", 11);
        Frontend leader = new Frontend(FrontendNodeType.FOLLOWER, "l", "localhost", 12);
        observer.setIsAlive(true);
        follower.setIsAlive(true);
        List<Frontend> candidates = new ArrayList<>(Arrays.asList(leader, observer, follower));
        observer.handleHbResponse(heartbeat("o", 65), false);
        follower.handleHbResponse(heartbeat("f", 25), false);
        CheckpointController.orderWorkers(candidates, "l", 100, 300, 1000);
        assertEquals(Arrays.asList(follower, observer, leader), candidates);

        observer.handleHbResponse(heartbeat("o", 10), false);
        CheckpointController.orderWorkers(candidates, "l", 100, 300, 1000);
        assertEquals(Arrays.asList(observer, follower, leader), candidates);

        observer.setIsAlive(false);
        FrontendHbResponse legacy = heartbeat("f", 0);
        legacy.setCheckpointResources(null);
        follower.handleHbResponse(legacy, false);
        CheckpointController.orderWorkers(candidates, "l", 100, 300, 1000);
        assertEquals(Collections.singletonList(leader), candidates);
    }

    private FrontendHbResponse heartbeat(String name, int heap) {
        FrontendHbResponse response = new FrontendHbResponse(name, 0, 0, 0, 300, 1000, "test", 0, null, 0);
        response.setCheckpointResources(new TCheckpointResources(heap, Long.MAX_VALUE, true, 100));
        return response;
    }

    @Test
    void optionalResourceFieldSurvivesThriftRoundTrip() throws Exception {
        TFrontendPingFrontendResult ping = new TFrontendPingFrontendResult(
                TFrontendPingFrontendStatusCode.OK, "success", 9030, 9020, 300, "test");
        TFrontendPingFrontendResult decoded = new TFrontendPingFrontendResult();
        TSerializer serializer = new TSerializer();
        TDeserializer deserializer = new TDeserializer();
        deserializer.deserialize(decoded, serializer.serialize(ping));
        assertNull(decoded.getCheckpointResources());
        ping.setCheckpointResources(heartbeat("f", 42).getCheckpointResources());
        deserializer.deserialize(decoded, serializer.serialize(ping));
        assertEquals(ping.getCheckpointResources(), decoded.getCheckpointResources());
        assertEquals(300, decoded.getReplayedJournalId());
    }

    @Test
    void excludesStaleReplayedAndIneligibleHeartbeats() {
        Frontend peer = new Frontend(FrontendNodeType.FOLLOWER, "f", "localhost", 11);
        peer.setIsAlive(true);
        FrontendHbResponse hb = heartbeat("f", 15);
        peer.handleHbResponse(hb, false);
        assertExcluded(peer, 100, 300, Long.MAX_VALUE);
        assertExcluded(peer, 100, 301, 1000);
        assertExcluded(peer, 101, 300, 1000);
        peer.handleHbResponse(hb, true);
        assertExcluded(peer, 100, 300, 1000);
        peer.handleHbResponse(heartbeat("f", 99), false);
        assertExcluded(peer, 100, 300, 1000);
        FrontendHbResponse busy = heartbeat("f", 15);
        busy.getCheckpointResources().setAvailable(false);
        peer.handleHbResponse(busy, false);
        assertExcluded(peer, 100, 300, 1000);
        FrontendHbResponse full = heartbeat("f", 15);
        full.getCheckpointResources().setUsableBytes(0);
        peer.handleHbResponse(full, false);
        assertExcluded(peer, 100, 300, 1000);
    }

    private void assertExcluded(Frontend peer, long base, long target, long now) {
        List<Frontend> candidates = new ArrayList<>(Collections.singletonList(peer));
        CheckpointController.orderWorkers(candidates, "l", base, target, now);
        assertTrue(candidates.isEmpty());
    }

    @Test
    void rejectsTruncationExtraBytesAndCorruption(@TempDir Path dir) throws Exception {
        byte[] bytes = {1, 2, 3};
        String digest = DigestUtils.sha256Hex(bytes);
        Path file = Files.createTempFile(dir, "staged", ".part");
        CheckpointTransfer.receive(new ByteArrayInputStream(bytes), file, 3, digest, task(1, 1));
        assertArrayEquals(bytes, Files.readAllBytes(file));
        for (int size : new int[] {0, 2, 4}) {
            assertThrows(IOException.class, () -> CheckpointTransfer.receive(
                    new ByteArrayInputStream(bytes), file, size, digest, task(1, 1)));
        }
        bytes[0] = 4;
        assertThrows(IOException.class, () -> CheckpointTransfer.receive(
                new ByteArrayInputStream(bytes), file, 3, digest, task(1, 1)));
    }

    @Test
    void historicalRemovalUpdatesOnlyCopy() {
        Env copy = mock(Env.class);
        Frontend fe = new Frontend(FrontendNodeType.FOLLOWER, "old", "localhost", 11);
        JournalEntity entity = new JournalEntity();
        entity.setOpCode(OperationType.OP_REMOVE_FRONTEND);
        entity.setData(fe);
        try (MockedStatic<Env> statics = mockStatic(Env.class)) {
            statics.when(Env::isOffloadReplay).thenReturn(true);
            statics.when(Env::getCurrentEnv).thenReturn(copy);
            when(copy.getNodeName()).thenReturn("old");
            EditLog.loadJournal(copy, 1L, entity);
            verify(copy).replayDropFrontend(fe);
        }
    }

    @Test
    void realJeCursorRejectsBrokenRecord(@TempDir Path dir) {
        EnvironmentConfig config = new EnvironmentConfig().setAllowCreate(true).setTransactional(true);
        DatabaseConfig dbConfig = new DatabaseConfig().setAllowCreate(true).setTransactional(true);
        try (Environment je = new Environment(dir.toFile(), config);
                Database db = je.openDatabase(null, "1", dbConfig);
                MockedStatic<Env> statics = mockStatic(Env.class)) {
            Env copy = mock(Env.class);
            statics.when(Env::isOffloadReplay).thenReturn(true);
            statics.when(Env::getCurrentEnv).thenReturn(copy);
            BDBEnvironment wrapper = mock(BDBEnvironment.class);
            when(wrapper.getDatabaseNames()).thenReturn(Collections.singletonList(1L));
            when(wrapper.openDatabase("1")).thenReturn(db);
            DatabaseEntry key = new DatabaseEntry();
            LongBinding.longToEntry(1L, key);
            db.put(null, key, new DatabaseEntry(new byte[] {0}));
            assertThrows(IllegalStateException.class, () -> BDBJournalCursor.getJournalCursor(wrapper, 0, 1, false));
            BDBJournalCursor cursor = BDBJournalCursor.getJournalCursor(wrapper, 1, 1);
            IllegalStateException error = assertThrows(IllegalStateException.class, cursor::next);
            assertTrue(error.getCause() instanceof java.io.EOFException);
        }
    }
}
