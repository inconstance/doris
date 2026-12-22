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
import org.apache.doris.common.ClientPool;
import org.apache.doris.common.Config;
import org.apache.doris.common.FeConstants;
import org.apache.doris.common.GenericPool;
import org.apache.doris.common.Pair;
import org.apache.doris.common.jmockit.Deencapsulation;
import org.apache.doris.common.util.HttpURLUtil;
import org.apache.doris.ha.BDBHA;
import org.apache.doris.ha.FrontendNodeType;
import org.apache.doris.journal.JournalCursor;
import org.apache.doris.journal.JournalEntity;
import org.apache.doris.journal.bdbje.BDBEnvironment;
import org.apache.doris.journal.bdbje.BDBJournalCursor;
import org.apache.doris.persist.EditLog;
import org.apache.doris.persist.OperationType;
import org.apache.doris.persist.meta.MetaFooter;
import org.apache.doris.persist.meta.MetaHeader;
import org.apache.doris.system.Frontend;
import org.apache.doris.system.FrontendHbResponse;
import org.apache.doris.thrift.FrontendService;
import org.apache.doris.thrift.TFinishCheckpointRequest;
import org.apache.doris.thrift.TFrontendPingFrontendResult;
import org.apache.doris.thrift.TFrontendPingFrontendStatusCode;
import org.apache.doris.thrift.TStartCheckpointRequest;
import org.apache.doris.thrift.TStatus;
import org.apache.doris.thrift.TStatusCode;

import com.sleepycat.bind.tuple.LongBinding;
import com.sleepycat.je.Database;
import com.sleepycat.je.DatabaseConfig;
import com.sleepycat.je.DatabaseEntry;
import com.sleepycat.je.Environment;
import com.sleepycat.je.EnvironmentConfig;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.thrift.TDeserializer;
import org.apache.thrift.TSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

class CheckpointOffloadTest {
    private TStartCheckpointRequest task() {
        return new TStartCheckpointRequest(5, 1, "leader", "peer", 100, 300,
                System.currentTimeMillis() + 60000, 1, FeConstants.meta_version, "test");
    }

    private TFinishCheckpointRequest result(long version) {
        TFinishCheckpointRequest result = new TFinishCheckpointRequest(5, 1, "peer",
                new TStatus(TStatusCode.OK), "test");
        result.setImageVersion(version);
        result.setSha256(DigestUtils.sha256Hex("image"));
        return result;
    }

    @Test
    void rejectsLateDuplicateAndMismatchedResults() {
        TStartCheckpointRequest task = task();
        CheckpointController.Attempt attempt = new CheckpointController.Attempt(task);
        TFinishCheckpointRequest result = result(200);
        result.epoch--;
        Assertions.assertFalse(attempt.complete(result));
        result.epoch++;
        result.taskId++;
        Assertions.assertFalse(attempt.complete(result));
        result.taskId--;
        result.worker = "other";
        Assertions.assertFalse(attempt.complete(result));
        Assertions.assertFalse(attempt.complete(result(100)));
        Assertions.assertFalse(attempt.complete(result(301)));
        Assertions.assertTrue(attempt.complete(result(200)));
        Assertions.assertFalse(attempt.complete(result(200)));
        task.deadlineMs = 1;
        Assertions.assertFalse(new CheckpointController.Attempt(task).complete(result(200)));
    }

    @Test
    void taskAndResultSurviveThriftRoundTrip() throws Exception {
        TSerializer serializer = new TSerializer();
        TDeserializer decoder = new TDeserializer();
        TStartCheckpointRequest task = task();
        TStartCheckpointRequest start = new TStartCheckpointRequest();
        decoder.deserialize(start, serializer.serialize(task));
        Assertions.assertEquals(task, start);
        TFinishCheckpointRequest finish = new TFinishCheckpointRequest();
        decoder.deserialize(finish, serializer.serialize(result(250)));
        Assertions.assertEquals(result(250), finish);
    }

    @Test
    void progressiveTargetAndHeapLimits() throws Exception {
        Assertions.assertEquals(300, CheckpointController.target(100, 300, 0));
        Assertions.assertEquals(110, CheckpointController.target(100, 300, 10));
        Assertions.assertEquals(300, CheckpointController.target(100, 300, Long.MAX_VALUE));
        int soft = Config.checkpoint_offload_stop_heap_percent;
        Assertions.assertFalse(CheckpointWorker.shouldStop(soft - 1));
        Assertions.assertTrue(CheckpointWorker.shouldStop(soft));
        CheckpointWorker.checkHeap(soft);
        Assertions.assertThrows(IOException.class, () -> CheckpointWorker.checkHeap(Config.metadata_checkpoint_memory_threshold));
    }

    @Test
    void rejectsOldLeaderAndPromotedWorker() throws Exception {
        Env serving = Mockito.mock(Env.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        Frontend peer = Mockito.mock(Frontend.class);
        Frontend leader = Mockito.mock(Frontend.class);
        Mockito.when(serving.isReady()).thenReturn(true);
        Mockito.when(serving.getClusterId()).thenReturn(1);
        Mockito.when(serving.getNodeName()).thenReturn("peer");
        Mockito.when(serving.getFeByName("peer")).thenReturn(peer);
        Mockito.when(serving.getFeByName("leader")).thenReturn(leader);
        Mockito.when(serving.getHaProtocol()).thenReturn(ha);
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        try (MockedStatic<Env> statics = Mockito.mockStatic(Env.class)) {
            statics.when(Env::getServingEnv).thenReturn(serving);
            CheckpointImage.validateTerm(serving, 5, "leader");
            Assertions.assertThrows(IOException.class, () -> CheckpointImage.validateTerm(serving, 4, "leader"));
            CheckpointWorker worker = new CheckpointWorker();
            Assertions.assertEquals(TStatusCode.OK, worker.submit(task()).getStatusCode());
            Assertions.assertEquals(TStatusCode.CANCELLED, worker.submit(task()).getStatusCode());
            Mockito.when(serving.isMaster()).thenReturn(true);
            Assertions.assertThrows(IOException.class, () -> CheckpointImage.validateTerm(serving, 5, "leader"));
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
        CheckpointController.orderWorkers(candidates, "l");
        Assertions.assertEquals(Arrays.asList(follower, observer, leader), candidates);

        observer.handleHbResponse(heartbeat("o", 10), false);
        CheckpointController.orderWorkers(candidates, "l");
        Assertions.assertEquals(Arrays.asList(observer, follower, leader), candidates);

        observer.setIsAlive(false);
        CheckpointController.orderWorkers(candidates, "l");
        Assertions.assertEquals(Arrays.asList(follower, leader), candidates);
    }

    private FrontendHbResponse heartbeat(String name, int heap) {
        FrontendHbResponse response = new FrontendHbResponse(name, 0, 0, 0, 300, 1000, "test", 0, null, 0);
        response.setHeapUsedPercent(heap);
        return response;
    }

    @Test
    void optionalHeapFieldSurvivesThriftRoundTrip() throws Exception {
        TFrontendPingFrontendResult ping = new TFrontendPingFrontendResult(
                TFrontendPingFrontendStatusCode.OK, "success", 9030, 9020, 300, "test");
        TFrontendPingFrontendResult decoded = new TFrontendPingFrontendResult();
        TSerializer serializer = new TSerializer();
        TDeserializer deserializer = new TDeserializer();
        deserializer.deserialize(decoded, serializer.serialize(ping));
        Assertions.assertFalse(decoded.isSetHeapUsedPercent());
        ping.setHeapUsedPercent(42.5);
        deserializer.deserialize(decoded, serializer.serialize(ping));
        Assertions.assertEquals(ping.getHeapUsedPercent(), decoded.getHeapUsedPercent());
        Assertions.assertEquals(300, decoded.getReplayedJournalId());
    }

    @Test
    void rejectsTruncationExtraBytesAndCorruption(@TempDir Path dir) throws Exception {
        byte[] bytes = {1, 2, 3};
        String digest = DigestUtils.sha256Hex(bytes);
        Path file = dir.resolve("image.10");
        HttpURLConnection conn = Mockito.mock(HttpURLConnection.class);
        try (MockedStatic<HttpURLUtil> http = Mockito.mockStatic(HttpURLUtil.class)) {
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent("url")).thenReturn(conn);
            Mockito.when(conn.getInputStream()).thenAnswer(call -> new ByteArrayInputStream(bytes));
            Mockito.when(conn.getHeaderField(MetaHelper.X_IMAGE_SIZE)).thenReturn("3", "0", "2", "4", "3");
            MetaHelper.getRemoteFile("url", 10, file.toFile(), digest);
            Assertions.assertArrayEquals(bytes, Files.readAllBytes(file));
            for (int i = 0; i < 3; i++) {
                Assertions.assertThrows(IOException.class, () -> MetaHelper.getRemoteFile("url", 10, file.toFile(), digest));
            }
            bytes[0] = 4;
            Assertions.assertThrows(IOException.class, () -> MetaHelper.getRemoteFile("url", 10, file.toFile(), digest));
        }
    }

    @Test
    void publicationChecksVersionBaseAndTermBeforeRename(@TempDir Path dir) throws Exception {
        Path file = Files.createTempDirectory(dir, "stage").resolve("image.10");
        writeImage(file);
        Assertions.assertThrows(IOException.class, () -> CheckpointImage.publish(file, 11, 0, () -> { }));
        Assertions.assertThrows(IOException.class, () -> CheckpointImage.publish(file, 10, 1, () -> { }));
        Assertions.assertThrows(IOException.class, () -> CheckpointImage.publish(file, 10, 0, () -> {
            throw new IOException("lost leadership");
        }));
        Assertions.assertFalse(Files.exists(dir.resolve("image.10")));
        CheckpointImage.publish(file, 10, 0, () -> { });
        Assertions.assertTrue(Files.exists(dir.resolve("image.10")));
    }

    private void writeImage(Path file) throws IOException {
        MetaHeader.write(file.toFile());
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file, StandardOpenOption.APPEND))) {
            out.writeInt(FeConstants.meta_version);
            out.writeLong(10);
        }
        MetaFooter.write(file.toFile(), Collections.emptyList(), 0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void immediateRemoteCallbackPublishesOnlyActualVersion(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("source");
        writeImage(source);
        byte[] bytes = Files.readAllBytes(source);
        Env env = Mockito.mock(Env.class);
        EditLog log = Mockito.mock(EditLog.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        Frontend peer = new Frontend(FrontendNodeType.FOLLOWER, "peer", "localhost", 10);
        peer.setIsAlive(true);
        Mockito.when(env.getNodeName()).thenReturn("leader");
        Mockito.when(env.getToken()).thenReturn("test");
        Mockito.when(env.getEpoch()).thenReturn(5L);
        Mockito.when(env.isMaster()).thenReturn(true);
        Mockito.when(env.isReady()).thenReturn(true);
        Mockito.when(env.getHaProtocol()).thenReturn(ha);
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        Mockito.when(env.getImageDir()).thenReturn(dir.resolve(".").toString());
        Mockito.when(env.getEditLog()).thenReturn(log);
        Mockito.when(log.getFinalizedJournalId()).thenReturn(20L);
        Mockito.when(env.getFeByName("peer")).thenReturn(peer);
        Mockito.when(env.getFrontends(null)).thenAnswer(call -> new ArrayList<>(Collections.singletonList(peer)));
        CheckpointController controller = new CheckpointController();
        FrontendService.Client client = Mockito.mock(FrontendService.Client.class);
        Mockito.when(client.startCheckpoint(Mockito.any())).thenAnswer(call -> {
            TStartCheckpointRequest task = call.getArgument(0);
            Assertions.assertEquals(20, task.target);
            TFinishCheckpointRequest finish = result(10);
            finish.setSha256(DigestUtils.sha256Hex(bytes));
            Assertions.assertEquals(TStatusCode.OK, controller.finishCheckpoint(finish).getStatusCode());
            return new TStatus(TStatusCode.OK);
        });
        HttpURLConnection conn = Mockito.mock(HttpURLConnection.class);
        Mockito.when(conn.getHeaderField(MetaHelper.X_IMAGE_SIZE)).thenReturn(String.valueOf(bytes.length));
        Mockito.when(conn.getInputStream()).thenReturn(new ByteArrayInputStream(bytes));
        Mockito.when(conn.getResponseCode()).thenReturn(200);
        Mockito.when(conn.getHeaderFieldLong("X-Checkpoint-Version", -1)).thenReturn(10L);
        Mockito.when(conn.getHeaderFieldLong("id", -1)).thenReturn(20L);
        GenericPool<FrontendService.Client> original = ClientPool.frontendPool;
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class);
                MockedStatic<HttpURLUtil> http = Mockito.mockStatic(HttpURLUtil.class)) {
            ClientPool.frontendPool = Mockito.mock(GenericPool.class);
            Mockito.when(ClientPool.frontendPool.borrowObject(Mockito.any())).thenReturn(client);
            serving.when(Env::getServingEnv).thenReturn(env);
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent(Mockito.anyString())).thenReturn(conn);
            controller.run(new ReentrantReadWriteLock());
            Assertions.assertArrayEquals(bytes, Files.readAllBytes(dir.resolve("image.10")));
            Assertions.assertFalse(Files.exists(dir.resolve("image.20")));
            Assertions.assertEquals(TStatusCode.CANCELLED, controller.finishCheckpoint(result(10)).getStatusCode());
            Mockito.verify(env, Mockito.never()).loadImage(Mockito.anyString());
        } finally {
            ClientPool.frontendPool = original;
        }
    }

    @Test
    void singleCursorStopsAtBatchAndRejectsEarlyEof() {
        Env copy = Mockito.mock(Env.class, Mockito.CALLS_REAL_METHODS);
        EditLog log = Mockito.mock(EditLog.class);
        JournalCursor cursor = Mockito.mock(JournalCursor.class);
        Deencapsulation.setField(copy, "feType", FrontendNodeType.MASTER);
        Deencapsulation.setField(copy, "replayedJournalId", new AtomicLong());
        copy.setEditLog(log);
        Mockito.when(log.read(1, 1500)).thenReturn(cursor);
        Mockito.when(log.read(1025, 1500)).thenReturn(cursor);
        AtomicLong id = new AtomicLong();
        Mockito.when(cursor.next()).thenAnswer(call -> Pair.of(id.incrementAndGet(), new JournalEntity()));
        try (MockedStatic<Env> env = Mockito.mockStatic(Env.class);
                MockedStatic<EditLog> ignored = Mockito.mockStatic(EditLog.class)) {
            env.when(Env::isOffloadReplay).thenReturn(true);
            copy.replayJournal(1500, () -> true);
            Assertions.assertEquals(1024, copy.getReplayedJournalId());
            Mockito.verify(log).read(1, 1500);
            Mockito.when(cursor.next()).thenReturn(null);
            Assertions.assertThrows(IllegalStateException.class, () -> copy.replayJournal(1500, () -> false));
            Mockito.when(cursor.next()).thenReturn(Pair.of(1026L, new JournalEntity()));
            Assertions.assertThrows(IllegalStateException.class, () -> copy.replayJournal(1500, () -> false));
            Assertions.assertEquals(1024, copy.getReplayedJournalId());
        }
    }

    @Test
    void checkpointCannotWriteServingJournal() {
        EditLog log = Mockito.mock(EditLog.class, Mockito.CALLS_REAL_METHODS);
        try (MockedStatic<Env> env = Mockito.mockStatic(Env.class)) {
            env.when(Env::isOffloadReplay).thenReturn(true);
            Assertions.assertThrows(IllegalStateException.class, () -> log.logSaveNextId(123));
        }
    }

    @Test
    void cleanupRetriesWithoutNewImageAndRequiresLiveProgress(@TempDir Path dir) throws Exception {
        Files.createFile(dir.resolve("image.100"));
        Files.createFile(dir.resolve("image.200"));
        Env env = Mockito.mock(Env.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        EditLog log = Mockito.mock(EditLog.class);
        Frontend peer = new Frontend(FrontendNodeType.OBSERVER, "peer", "localhost", 10);
        List<Frontend> members = Collections.singletonList(peer);
        Mockito.when(env.getNodeName()).thenReturn("leader");
        Mockito.when(env.getEpoch()).thenReturn(5L);
        Mockito.when(env.isMaster()).thenReturn(true);
        Mockito.when(env.isReady()).thenReturn(true);
        Mockito.when(env.getHaProtocol()).thenReturn(ha);
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        Mockito.when(env.getImageDir()).thenReturn(dir.toString());
        Mockito.when(env.getEditLog()).thenReturn(log);
        Mockito.when(log.getFinalizedJournalId()).thenReturn(200L);
        Mockito.when(env.getFrontends(null)).thenReturn(members);
        HttpURLConnection conn = Mockito.mock(HttpURLConnection.class);
        Mockito.when(conn.getResponseCode()).thenReturn(200);
        Mockito.when(conn.getHeaderFieldLong("X-Checkpoint-Version", -1)).thenReturn(-1L, 200L, 200L);
        Mockito.when(conn.getHeaderFieldLong("id", -1)).thenReturn(200L, 60L, 220L);
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class);
                MockedStatic<HttpURLUtil> http = Mockito.mockStatic(HttpURLUtil.class)) {
            serving.when(Env::getServingEnv).thenReturn(env);
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent(Mockito.anyString())).thenReturn(conn);
            CheckpointController controller = new CheckpointController();
            ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
            controller.run(lock);
            Mockito.verify(env, Mockito.never()).cleanCheckpointJournals(Mockito.anyList(),
                    Mockito.anyLong(), Mockito.anyLong());
            controller.run(lock);
            Mockito.verify(env).cleanCheckpointJournals(members, 5, 60);
            controller.run(lock);
            Mockito.verify(env).cleanCheckpointJournals(members, 5, 100);
        }
    }

    @Test
    void historicalRemovalUpdatesOnlyCopy() {
        Env copy = Mockito.mock(Env.class);
        Frontend fe = new Frontend(FrontendNodeType.FOLLOWER, "old", "localhost", 11);
        JournalEntity entity = new JournalEntity();
        entity.setOpCode(OperationType.OP_REMOVE_FRONTEND);
        entity.setData(fe);
        try (MockedStatic<Env> statics = Mockito.mockStatic(Env.class)) {
            statics.when(Env::isOffloadReplay).thenReturn(true);
            statics.when(Env::getCurrentEnv).thenReturn(copy);
            Mockito.when(copy.getNodeName()).thenReturn("old");
            EditLog.loadJournal(copy, 1L, entity);
            Mockito.verify(copy).replayDropFrontend(fe);
        }
    }

    @Test
    void realJeCursorRejectsBrokenRecord(@TempDir Path dir) {
        EnvironmentConfig config = new EnvironmentConfig().setAllowCreate(true).setTransactional(true);
        DatabaseConfig dbConfig = new DatabaseConfig().setAllowCreate(true).setTransactional(true);
        try (Environment je = new Environment(dir.toFile(), config);
                Database db = je.openDatabase(null, "1", dbConfig);
                MockedStatic<Env> statics = Mockito.mockStatic(Env.class)) {
            Env copy = Mockito.mock(Env.class);
            statics.when(Env::isOffloadReplay).thenReturn(true);
            statics.when(Env::getCurrentEnv).thenReturn(copy);
            BDBEnvironment wrapper = Mockito.mock(BDBEnvironment.class);
            Mockito.when(wrapper.getDatabaseNames()).thenReturn(Collections.singletonList(1L));
            Mockito.when(wrapper.openDatabase("1")).thenReturn(db);
            DatabaseEntry key = new DatabaseEntry();
            LongBinding.longToEntry(1L, key);
            db.put(null, key, new DatabaseEntry(new byte[] {0}));
            Assertions.assertThrows(IllegalStateException.class, () -> BDBJournalCursor.getJournalCursor(wrapper, 0, 1, false));
            BDBJournalCursor cursor = BDBJournalCursor.getJournalCursor(wrapper, 1, 1);
            IllegalStateException error = Assertions.assertThrows(IllegalStateException.class, cursor::next);
            Assertions.assertTrue(error.getCause() instanceof java.io.EOFException);
        }
    }
}
