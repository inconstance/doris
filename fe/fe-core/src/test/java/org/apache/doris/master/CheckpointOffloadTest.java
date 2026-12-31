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
import org.apache.doris.common.ConfigBase;
import org.apache.doris.common.FeConstants;
import org.apache.doris.common.GenericPool;
import org.apache.doris.common.Pair;
import org.apache.doris.common.jmockit.Deencapsulation;
import org.apache.doris.common.lock.MonitoredReentrantLock;
import org.apache.doris.common.util.HttpURLUtil;
import org.apache.doris.ha.BDBHA;
import org.apache.doris.ha.FrontendNodeType;
import org.apache.doris.httpv2.entity.ResponseBody;
import org.apache.doris.httpv2.meta.MetaService;
import org.apache.doris.journal.JournalCursor;
import org.apache.doris.journal.JournalEntity;
import org.apache.doris.journal.bdbje.BDBEnvironment;
import org.apache.doris.journal.bdbje.BDBJournalCursor;
import org.apache.doris.meta.MetaContext;
import org.apache.doris.persist.EditLog;
import org.apache.doris.persist.OperationType;
import org.apache.doris.persist.Storage;
import org.apache.doris.persist.meta.MetaFooter;
import org.apache.doris.persist.meta.MetaHeader;
import org.apache.doris.persist.meta.MetaReader;
import org.apache.doris.qe.VariableMgr;
import org.apache.doris.service.FrontendServiceImpl;
import org.apache.doris.system.Frontend;
import org.apache.doris.system.FrontendHbResponse;
import org.apache.doris.thrift.FrontendService;
import org.apache.doris.thrift.TCheckpointProgress;
import org.apache.doris.thrift.TCheckpointStage;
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
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.thrift.TDeserializer;
import org.apache.thrift.TSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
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
        Assertions.assertFalse(attempt.acceptResult(result));
        result.epoch++;
        result.taskId++;
        Assertions.assertFalse(attempt.acceptResult(result));
        result.taskId--;
        result.worker = "other";
        Assertions.assertFalse(attempt.acceptResult(result));
        Assertions.assertFalse(attempt.acceptResult(result(100)));
        Assertions.assertFalse(attempt.acceptResult(result(301)));
        Assertions.assertTrue(attempt.acceptResult(result(200)));
        Assertions.assertFalse(attempt.acceptResult(result(200)));
        task.deadlineMs = 1;
        Assertions.assertFalse(new CheckpointController.Attempt(task).acceptResult(result(200)));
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
    void onlyOffloadEnablementRequiresRestart() throws NoSuchFieldException {
        Assertions.assertFalse(Config.class.getField("enable_checkpoint_offload")
                .getAnnotation(ConfigBase.ConfField.class).mutable());
        for (String name : Arrays.asList("checkpoint_offload_min_free_mb", "checkpoint_offload_stop_heap_percent",
                "checkpoint_offload_timeout_seconds", "checkpoint_offload_progress_timeout_seconds")) {
            Assertions.assertTrue(Config.class.getField(name).getAnnotation(ConfigBase.ConfField.class).mutable(), name);
        }
    }

    @Test
    void checkpointMemoryAdmissionAndEarlyStop() {
        Assertions.assertTrue(CheckpointWorker.canStart(70));
        Assertions.assertFalse(CheckpointWorker.canStart(71));
        Assertions.assertFalse(CheckpointWorker.shouldStop(75));
        Assertions.assertTrue(CheckpointWorker.shouldStop(85));
        int saved = Config.checkpoint_offload_stop_heap_percent;
        try {
            Config.checkpoint_offload_stop_heap_percent = 0;
            Assertions.assertFalse(CheckpointWorker.shouldStop(98));
        } finally {
            Config.checkpoint_offload_stop_heap_percent = saved;
        }
    }

    @Test
    void replicaReclaimsMemoryBeforeGcAndLeaderSkipsRecovery() {
        Env env = Mockito.mock(Env.class);
        CheckpointWorker worker = new CheckpointWorker();
        try (MockedStatic<Checkpoint> stats = Mockito.mockStatic(Checkpoint.class)) {
            stats.when(Checkpoint::getMemoryUsedPercent).thenReturn(78L, 74L, 77L, 68L);
            worker.recoverMemory(env);
            Assertions.assertEquals(1, (int) Deencapsulation.getField(worker, "memoryNotEnoughCount"));
            worker.recoverMemory(env);
            Assertions.assertEquals(0, (int) Deencapsulation.getField(worker, "memoryNotEnoughCount"));
            Mockito.when(env.isMaster()).thenReturn(true);
            worker.recoverMemory(env);
            Mockito.verify(env, Mockito.times(2)).releaseMemoryForCheckpoint();
        }
    }

    @Test
    void rejectsOldLeaderAndPromotedWorker(@TempDir Path dir) throws Exception {
        Env serving = Mockito.mock(Env.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        Frontend peer = Mockito.mock(Frontend.class);
        Frontend leader = Mockito.mock(Frontend.class);
        Mockito.when(serving.getMaxJournalId()).thenReturn(300L);
        Mockito.when(serving.getImageDir()).thenReturn(dir.toString());
        Mockito.when(serving.isReady()).thenReturn(true);
        Mockito.when(serving.getClusterId()).thenReturn(1);
        Mockito.when(serving.getNodeName()).thenReturn("peer");
        Mockito.when(serving.getFeByName("peer")).thenReturn(peer);
        Mockito.when(serving.getFeByName("leader")).thenReturn(leader);
        Mockito.when(serving.getHaProtocol()).thenReturn(ha);
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        try (MockedStatic<Env> statics = Mockito.mockStatic(Env.class)) {
            statics.when(Env::getServingEnv).thenReturn(serving);
            BDBHA.checkCheckpointEpoch(serving, 5, "leader");
            Assertions.assertThrows(IOException.class, () -> BDBHA.checkCheckpointEpoch(serving, 4, "leader"));
            CheckpointWorker worker = new CheckpointWorker();
            Assertions.assertEquals(TStatusCode.CANCELLED,
                    worker.setNextCheckpoint(task().setLeader(null)).getStatusCode());
            Assertions.assertEquals(TStatusCode.CANCELLED,
                    worker.setNextCheckpoint(task().setLeader("")).getStatusCode());
            Assertions.assertEquals(TStatusCode.CANCELLED,
                    worker.setNextCheckpoint(task().setWorker(null)).getStatusCode());
            try (MockedStatic<Checkpoint> stats = Mockito.mockStatic(Checkpoint.class)) {
                stats.when(Checkpoint::getMemoryUsedPercent).thenReturn(80L);
                TStartCheckpointRequest rejected = task();
                Assertions.assertEquals(TStatusCode.CANCELLED, worker.setNextCheckpoint(rejected).getStatusCode());
                Mockito.verify(serving, Mockito.never()).releaseMemoryForCheckpoint();
                worker.runAfterCatalogReady();
                Mockito.verify(serving).releaseMemoryForCheckpoint();
                Assertions.assertTrue(worker.isIdle());
            }
            Assertions.assertEquals(TStatusCode.OK, worker.setNextCheckpoint(task().setTaskId(2)).getStatusCode());
            Assertions.assertEquals(new TCheckpointProgress(5, 2, TCheckpointStage.QUEUED, 0), worker.getProgress());
            Assertions.assertEquals(TStatusCode.CANCELLED, worker.setNextCheckpoint(task()).getStatusCode());
            Mockito.when(serving.isMaster()).thenReturn(true);
            Assertions.assertThrows(IOException.class, () -> BDBHA.checkCheckpointEpoch(serving, 5, "leader"));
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
        new CheckpointController().orderWorkers(candidates, "l");
        Assertions.assertEquals(Arrays.asList(follower, observer, leader), candidates);

        observer.handleHbResponse(heartbeat("o", 10), false);
        new CheckpointController().orderWorkers(candidates, "l");
        Assertions.assertEquals(Arrays.asList(observer, follower, leader), candidates);

        observer.setIsAlive(false);
        new CheckpointController().orderWorkers(candidates, "l");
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
        Assertions.assertFalse(decoded.isSetCheckpointProgress());
        ping.setCheckpointProgress(new TCheckpointProgress(5, 1, TCheckpointStage.REPLAYING, 120));
        ping.setHeapUsedPercent(42.5);
        deserializer.deserialize(decoded, serializer.serialize(ping));
        Assertions.assertEquals(ping.getHeapUsedPercent(), decoded.getHeapUsedPercent());
        Assertions.assertEquals(300, decoded.getReplayedJournalId());
        Assertions.assertEquals(ping.getCheckpointProgress(), decoded.getCheckpointProgress());
        Frontend peer = new Frontend(FrontendNodeType.FOLLOWER, "peer", "localhost", 10);
        FrontendHbResponse live = heartbeat("peer", 30);
        live.setCheckpointProgress(decoded.getCheckpointProgress());
        peer.handleHbResponse(live, true);
        Assertions.assertNull(peer.getCheckpointProgress());
        peer.handleHbResponse(live, false);
        Assertions.assertEquals(ping.getCheckpointProgress(), peer.getCheckpointProgress());
        peer.handleHbResponse(heartbeat("peer", 30), false);
        Assertions.assertNull(peer.getCheckpointProgress());
    }

    @Test
    void progressTimeoutResetsOnStageOrAdvanceOnly() throws IOException {
        CheckpointController.Attempt attempt = new CheckpointController.Attempt(task());
        long timeout = java.util.concurrent.TimeUnit.SECONDS.toNanos(Config.checkpoint_offload_progress_timeout_seconds);
        TCheckpointProgress load = new TCheckpointProgress(5, 1, TCheckpointStage.LOADING, 100);
        attempt.checkProgress(load, 0);
        attempt.checkProgress(load, timeout - 1);
        attempt.checkProgress(load.deepCopy().setPosition(200), timeout);
        attempt.checkProgress(load, timeout * 2 - 1);
        Assertions.assertThrows(IOException.class, () -> attempt.checkProgress(load, timeout * 2));
        TCheckpointProgress save = new TCheckpointProgress(5, 1, TCheckpointStage.SAVING, 0);
        attempt.checkProgress(save, timeout * 2);
        attempt.checkProgress(save, timeout * 3 - 1);
        attempt.checkProgress(save.deepCopy().setStage(TCheckpointStage.POST_PROCESSING), timeout * 3);
        attempt.checkProgress(save.deepCopy().setStage(TCheckpointStage.POST_PROCESSING), timeout * 5);
    }

    @Test
    void lostTaskRequiresPersistentAbsenceAndMatchingEpoch() throws IOException {
        CheckpointController.Attempt attempt = new CheckpointController.Attempt(task());
        long grace = java.util.concurrent.TimeUnit.SECONDS.toNanos(3L * Config.heartbeat_interval_second);
        TCheckpointProgress current = new TCheckpointProgress(5, 1, TCheckpointStage.QUEUED, 0);
        attempt.checkProgress(null, 0);
        attempt.checkProgress(current, grace - 1);
        attempt.checkProgress(current.deepCopy().setEpoch(4), grace);
        attempt.checkProgress(current.deepCopy().setTaskId(2), grace * 2 - 1);
        Assertions.assertThrows(IOException.class, () -> attempt.checkProgress(null, grace * 2));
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
        Assertions.assertThrows(IOException.class, () -> Storage.publishImage(file, 11, 0, () -> { }));
        Assertions.assertThrows(IOException.class, () -> Storage.publishImage(file, 10, 1, () -> { }));
        Assertions.assertThrows(IOException.class, () -> Storage.publishImage(file, 10, 0, () -> {
            throw new IOException("lost leadership");
        }));
        Assertions.assertFalse(Files.exists(dir.resolve("image.10")));
        Storage.publishImage(file, 10, 0, () -> { });
        Assertions.assertTrue(Files.exists(dir.resolve("image.10")));
    }

    private ByteArrayInputStream installationResponse(int code, long version) {
        String body = String.format("{\"code\":%d,\"data\":\"%d\"}", code, version);
        return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void failedDirectorySyncRequiresConfirmationOnRetry(@TempDir Path dir) throws Exception {
        Path file = Files.createTempDirectory(dir, "stage").resolve("image.10");
        writeImage(file);
        Env env = Mockito.mock(Env.class);
        Mockito.when(env.getImageDir()).thenReturn(dir.toString());
        FileChannel directory = Mockito.mock(FileChannel.class);
        Mockito.doThrow(new IOException("directory sync failed")).when(directory).force(true);
        try (MockedStatic<FileChannel> channels = Mockito.mockStatic(FileChannel.class, Mockito.CALLS_REAL_METHODS)) {
            channels.when(() -> FileChannel.open(dir, StandardOpenOption.READ)).thenReturn(directory);
            Assertions.assertThrows(IOException.class, () -> Storage.publishImage(file, 10, 0, () -> { }));
            Assertions.assertTrue(Files.exists(dir.resolve("image.10")));
            Assertions.assertThrows(IOException.class, () -> new Storage(dir.toString()).getDurableImageSeq());
            Assertions.assertThrows(IOException.class, () -> MetaHelper.downloadImage(env, null, 10, null, () -> { }));
        }
        Assertions.assertEquals(10, new Storage(dir.toString()).getDurableImageSeq());
        Assertions.assertFalse(MetaHelper.downloadImage(env, null, 10, null, () -> { }));
    }

    @Test
    void httpInstallationUsesServingProgressWithoutOpeningJe(@TempDir Path dir) throws Exception {
        Path image = Files.createFile(dir.resolve("image.10"));
        Env env = Mockito.mock(Env.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        Mockito.when(env.getImageDir()).thenReturn(dir.toString());
        Mockito.when(env.getToken()).thenReturn("test");
        Mockito.when(env.getNodeName()).thenReturn("peer");
        Mockito.when(env.getHaProtocol()).thenReturn(ha);
        Mockito.when(env.isReady()).thenReturn(true);
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        Frontend leader = new Frontend(FrontendNodeType.FOLLOWER, "leader", "localhost", 10);
        Mockito.when(env.checkFeExist("localhost", 10)).thenReturn(leader);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        HttpServletResponse response = Mockito.mock(HttpServletResponse.class);
        Mockito.when(request.getHeader(Env.CLIENT_NODE_HOST_KEY)).thenReturn("localhost");
        Mockito.when(request.getHeader(Env.CLIENT_NODE_PORT_KEY)).thenReturn("10");
        Mockito.when(request.getParameter("port")).thenReturn("8030");
        Mockito.when(request.getParameter("version")).thenReturn("10");
        Mockito.when(request.getParameter("checksum")).thenReturn("sha256");
        String digest = DigestUtils.sha256Hex("image");
        Mockito.when(request.getHeader(MetaHelper.IMAGE_SHA256)).thenReturn(digest);
        Mockito.when(request.getHeader(MetaHelper.CHECKPOINT_EPOCH)).thenReturn("5");
        String signature = MetaHelper.signImagePush(env, "leader", "peer", 5, 10, digest);
        Mockito.when(request.getHeader(MetaHelper.PUT_SIGNATURE)).thenReturn("invalid", signature);
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class)) {
            serving.when(Env::getServingEnv).thenReturn(env);
            serving.when(Env::getCurrentEnv).thenReturn(env);
            MetaService service = Mockito.spy(new MetaService());
            Mockito.doNothing().when(service).getFile(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
            service.image(request, response);
            Mockito.verify(response).setHeader(MetaHelper.X_IMAGE_MD5, DigestUtils.md5Hex(""));
            CheckpointWorker worker = Mockito.mock(CheckpointWorker.class);
            Mockito.when(env.getCheckpointWorker()).thenReturn(worker);
            Mockito.when(worker.isIdle()).thenReturn(true);
            Mockito.when(env.getReplayedJournalId()).thenReturn(9L);
            Mockito.when(env.getJournalLimitForImageInstall()).thenCallRealMethod();
            Assertions.assertNotEquals(0, putResponse(service, request, response).getCode());
            Assertions.assertNotEquals(0, putResponse(service, request, response).getCode());
            Deencapsulation.setField(env, "activeReplayTarget", 10L);
            Assertions.assertEquals("10", putResponse(service, request, response).getData());
            Assertions.assertEquals(9L, env.getReplayedJournalId());
            Mockito.verify(env, Mockito.never()).getMaxJournalId();
            Assertions.assertTrue(Files.exists(image));
        }
    }

    private ResponseBody<?> putResponse(MetaService service, HttpServletRequest request, HttpServletResponse response)
            throws Exception {
        return (ResponseBody<?>) ((ResponseEntity<?>) service.put(request, response)).getBody();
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
    void workerTracksImageIoAndResetsPositionBetweenStages(@TempDir Path dir) throws Exception {
        Path image = dir.resolve("image.10");
        writeImage(image);
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[1]);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Assertions.assertSame(input, CheckpointWorker.trackRead(input));
        Assertions.assertSame(output, CheckpointWorker.trackWrite(output));

        CheckpointWorker worker = new CheckpointWorker();
        FutureTask<Void> probe = new FutureTask<>(() -> {
            Deencapsulation.invoke(worker, "setStage", TCheckpointStage.LOADING);
            MetaReader.read(image.toFile(), Mockito.mock(Env.class));
            Assertions.assertEquals(Files.size(image), worker.getProgress().position);

            Deencapsulation.invoke(worker, "setStage", TCheckpointStage.SAVING);
            Assertions.assertEquals(0, worker.getProgress().position);
            try (OutputStream out = CheckpointWorker.trackWrite(output)) {
                out.write(new byte[13]);
                Assertions.assertEquals(13, worker.getProgress().position);
                out.write(1);
                Assertions.assertEquals(14, worker.getProgress().position);
            }
            return null;
        });
        // Run on the real worker thread before the daemon waits for a live catalog.
        worker.setMetaContext(new MetaContext() {
            @Override
            public void setThreadLocalInfo() {
                super.setThreadLocalInfo();
                worker.exit();
                probe.run();
            }
        });
        worker.start();
        probe.get(10, TimeUnit.SECONDS);
    }

    @Test
    void cleanupFailurePreservesDownloadOutcome(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("source");
        writeImage(source);
        byte[] bytes = Files.readAllBytes(source);
        String digest = DigestUtils.sha256Hex(bytes);
        Env env = Mockito.mock(Env.class);
        Mockito.when(env.getImageDir()).thenReturn(dir.toString());
        Frontend peer = new Frontend(FrontendNodeType.OBSERVER, "peer", "localhost", 10);
        HttpURLConnection conn = Mockito.mock(HttpURLConnection.class);
        Mockito.when(conn.getHeaderField(MetaHelper.X_IMAGE_SIZE)).thenReturn(String.valueOf(bytes.length));
        Mockito.when(conn.getInputStream()).thenAnswer(call -> new ByteArrayInputStream(bytes));
        try (MockedStatic<HttpURLUtil> http = Mockito.mockStatic(HttpURLUtil.class);
                MockedStatic<FileUtils> files = Mockito.mockStatic(FileUtils.class)) {
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent(Mockito.anyString())).thenReturn(conn);
            files.when(() -> FileUtils.deleteDirectory(Mockito.any(File.class)))
                    .thenThrow(new IOException("cleanup"));
            IOException rejected = new IOException("rejected publication");
            Assertions.assertSame(rejected, Assertions.assertThrows(IOException.class,
                    () -> MetaHelper.downloadImage(env, peer, 10, digest, () -> {
                        throw rejected;
                    })));
            Assertions.assertTrue(MetaHelper.downloadImage(env, peer, 10, digest, () -> {}));
            Assertions.assertArrayEquals(bytes, Files.readAllBytes(dir.resolve("image.10")));
            files.verify(() -> FileUtils.deleteDirectory(Mockito.any(File.class)), Mockito.times(2));
        }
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
        Frontend backup = new Frontend(FrontendNodeType.OBSERVER, "backup", "localhost", 11);
        backup.setIsAlive(true);
        backup.handleHbResponse(heartbeat("backup", 50), false);
        Mockito.when(env.getFeByName("backup")).thenReturn(backup);
        Mockito.when(env.getFrontends(null)).thenAnswer(call -> new ArrayList<>(Arrays.asList(peer, backup)));
        List<String> attempts = new ArrayList<>();
        CheckpointController controller = new CheckpointController();
        FrontendService.Client client = Mockito.mock(FrontendService.Client.class);
        Mockito.when(client.startCheckpoint(Mockito.any())).thenAnswer(call -> {
            TStartCheckpointRequest task = call.getArgument(0);
            Assertions.assertEquals(20, task.target);
            TFinishCheckpointRequest finish = result(10);
            attempts.add(task.worker);
            Assertions.assertEquals(attempts.size(), task.taskId);
            if (task.taskId == 1) {
                task.deadlineMs = 1;
                throw new org.apache.thrift.TException("lost response without callback");
            }
            if (task.worker.equals("backup")) {
                return new TStatus(TStatusCode.CANCELLED);
            }
            finish.setTaskId(task.taskId);
            if (task.taskId == 3) {
                finish.setStatus(new TStatus(TStatusCode.INTERNAL_ERROR));
            }
            finish.setSha256(DigestUtils.sha256Hex(bytes));
            Assertions.assertEquals(TStatusCode.OK, controller.finishCheckpoint(finish).getStatusCode());
            // The worker can finish even before the start RPC loses its response.
            throw new org.apache.thrift.TException("lost start response");
        });
        HttpURLConnection conn = Mockito.mock(HttpURLConnection.class);
        Mockito.when(conn.getHeaderField(MetaHelper.X_IMAGE_SIZE)).thenReturn(String.valueOf(bytes.length));
        Mockito.when(conn.getInputStream()).thenReturn(new ByteArrayInputStream(bytes));
        Mockito.when(conn.getResponseCode()).thenReturn(200);
        HttpURLConnection push = Mockito.mock(HttpURLConnection.class);
        Mockito.when(push.getResponseCode()).thenReturn(200);
        Mockito.when(push.getInputStream()).thenAnswer(call -> installationResponse(0, 10));
        Mockito.when(conn.getHeaderFieldLong("id", -1)).thenReturn(20L);
        GenericPool<FrontendService.Client> original = ClientPool.frontendPool;
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class);
                MockedStatic<HttpURLUtil> http = Mockito.mockStatic(HttpURLUtil.class)) {
            ClientPool.frontendPool = Mockito.mock(GenericPool.class);
            Mockito.when(ClientPool.frontendPool.borrowObject(Mockito.any())).thenReturn(client);
            serving.when(Env::getServingEnv).thenReturn(env);
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent(Mockito.anyString())).thenReturn(conn);
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent(Mockito.contains("/put?"))).thenReturn(push);
            controller.runCheckpoint(new ReentrantReadWriteLock());
            Assertions.assertEquals(Collections.singletonList("peer"), attempts);
            Assertions.assertFalse(Files.exists(dir.resolve("image.10")));
            controller.runCheckpoint(new ReentrantReadWriteLock());
            Assertions.assertEquals(Arrays.asList("peer", "backup", "peer"), attempts);
            Assertions.assertFalse(Files.exists(dir.resolve("image.10")));
            controller.runCheckpoint(new ReentrantReadWriteLock());
            Assertions.assertEquals(Arrays.asList("peer", "backup", "peer", "backup", "peer"), attempts);
            List<Frontend> ordered = env.getFrontends(null);
            controller.orderWorkers(ordered, "leader");
            Assertions.assertSame(peer, ordered.get(0));
            Assertions.assertArrayEquals(bytes, Files.readAllBytes(dir.resolve("image.10")));
            Assertions.assertFalse(Files.exists(dir.resolve("image.20")));
            Assertions.assertEquals(TStatusCode.CANCELLED, controller.finishCheckpoint(result(10)).getStatusCode());
            Mockito.verify(env, Mockito.never()).loadImage(Mockito.anyString());
            Mockito.verify(push, Mockito.times(2)).setRequestProperty(MetaHelper.IMAGE_SHA256,
                    DigestUtils.sha256Hex(bytes));
        } finally {
            ClientPool.frontendPool = original;
        }
    }

    @Test
    void imageInstallUsesOnlyActiveLocalReplayTarget() {
        Env env = Mockito.mock(Env.class, Mockito.CALLS_REAL_METHODS);
        EditLog log = Mockito.mock(EditLog.class);
        JournalCursor cursor = Mockito.mock(JournalCursor.class);
        Deencapsulation.setField(env, "replayedJournalId", new AtomicLong(10500));
        env.setEditLog(log);
        Mockito.when(log.getMaxJournalId()).thenReturn(11048L);
        Mockito.when(log.read(10501, 11048)).thenReturn(cursor);
        Mockito.when(cursor.next()).thenAnswer(call -> {
            Assertions.assertEquals(11048L, env.getJournalLimitForImageInstall());
            Assertions.assertEquals(10500L, env.getReplayedJournalId());
            throw new IllegalStateException("replay interrupted");
        });
        Assertions.assertThrows(IllegalStateException.class, () -> env.replayJournal(-1));
        Assertions.assertEquals(10500L, env.getJournalLimitForImageInstall());
        Mockito.verify(cursor).next();
        JournalCursor explicit = Mockito.mock(JournalCursor.class);
        Mockito.when(log.read(10501, 12000)).thenReturn(explicit);
        Mockito.when(explicit.next()).thenAnswer(call -> {
            Assertions.assertEquals(10500L, env.getJournalLimitForImageInstall());
            return null;
        });
        Assertions.assertFalse(env.replayJournal(12000));
        Assertions.assertEquals(10500L, env.getJournalLimitForImageInstall());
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
            Mockito.verify(cursor).close();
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
        Mockito.when(conn.getInputStream()).thenReturn(installationResponse(1, 200), installationResponse(0, 100),
                installationResponse(0, 200), installationResponse(0, 200), installationResponse(0, 200));
        Mockito.when(env.getToken()).thenReturn("test");
        Mockito.when(conn.getHeaderFieldLong("id", -1)).thenReturn(-1L, 60L, 220L);
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class);
                MockedStatic<HttpURLUtil> http = Mockito.mockStatic(HttpURLUtil.class)) {
            serving.when(Env::getServingEnv).thenReturn(env);
            http.when(() -> HttpURLUtil.getConnectionWithNodeIdent(Mockito.anyString())).thenReturn(conn);
            CheckpointController controller = new CheckpointController();
            ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
            controller.runCheckpoint(lock);
            controller.runCheckpoint(lock);
            Mockito.verify(conn, Mockito.never()).getHeaderFieldLong("id", -1);
            controller.runCheckpoint(lock);
            Mockito.verify(env, Mockito.never()).cleanCheckpointJournals(Mockito.anyList(),
                    Mockito.anyLong(), Mockito.anyLong());
            controller.runCheckpoint(lock);
            Mockito.verify(env).cleanCheckpointJournals(members, 5, 60);
            controller.runCheckpoint(lock);
            Mockito.verify(env).cleanCheckpointJournals(members, 5, 100);
        }
    }

    @Test
    void rpcRequiresClusterTokenAndCorrectRole() {
        Env env = Mockito.mock(Env.class);
        CheckpointWorker worker = Mockito.mock(CheckpointWorker.class);
        FrontendServiceImpl rpc = Mockito.mock(FrontendServiceImpl.class, Mockito.CALLS_REAL_METHODS);
        Mockito.when(env.isReady()).thenReturn(true);
        Mockito.when(env.getCheckpointWorker()).thenReturn(worker);
        Mockito.when(env.getToken()).thenReturn("test");
        TStartCheckpointRequest task = task();
        Mockito.when(worker.setNextCheckpoint(task)).thenReturn(new TStatus(TStatusCode.OK));
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class)) {
            serving.when(Env::getServingEnv).thenReturn(env);
            task.setToken("wrong");
            Assertions.assertEquals(TStatusCode.CANCELLED, rpc.startCheckpoint(task).getStatusCode());
            task.setToken("test");
            Assertions.assertEquals(TStatusCode.OK, rpc.startCheckpoint(task).getStatusCode());
            Assertions.assertEquals(TStatusCode.CANCELLED, rpc.finishCheckpoint(result(200)).getStatusCode());
            Mockito.when(env.isMaster()).thenReturn(true);
            Assertions.assertEquals(TStatusCode.CANCELLED, rpc.startCheckpoint(task).getStatusCode());
            Mockito.verify(worker).setNextCheckpoint(task);
        }
    }

    @Test
    void disabledAndCloudUseLegacyCheckpoint(@TempDir Path dir) throws Exception {
        Env env = Mockito.mock(Env.class);
        EditLog log = Mockito.mock(EditLog.class);
        Mockito.when(env.getImageDir()).thenReturn(dir.toString());
        Mockito.when(env.isHttpReady()).thenReturn(true);
        boolean enabled = Config.enable_checkpoint_offload;
        String mode = Config.deploy_mode;
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class)) {
            serving.when(Env::getServingEnv).thenReturn(env);
            Config.enable_checkpoint_offload = false;
            Config.deploy_mode = "local";
            new Checkpoint(log).doCheckpoint();
            Config.enable_checkpoint_offload = true;
            Config.deploy_mode = "cloud";
            new Checkpoint(log).doCheckpoint();
            Mockito.verify(log, Mockito.times(2)).getFinalizedJournalId();
            Mockito.verify(env, Mockito.never()).getEpoch();
        } finally {
            Config.enable_checkpoint_offload = enabled;
            Config.deploy_mode = mode;
        }
    }

    @Test
    void removesOnlyStaleCheckpointFiles(@TempDir Path dir) throws IOException {
        Path stage = Files.createTempDirectory(dir, "checkpoint-");
        Files.createFile(stage.resolve("VERSION"));
        Files.createFile(stage.resolve("image.42"));
        Path download = Files.createTempDirectory(dir, "download-");
        Files.createFile(download.resolve("image.43"));
        Path empty = Files.createTempDirectory(dir, "checkpoint-");
        Path image = Files.createFile(dir.resolve("image.41"));
        Path backup = Files.createDirectory(dir.resolve("checkpoint-backup"));
        Path saved = Files.createFile(backup.resolve("image.40"));
        Path unknown = Files.createDirectory(dir.resolve("checkpoint-789"));
        Files.createFile(unknown.resolve("notes"));
        Path version = Files.createFile(unknown.resolve("VERSION"));
        Path link = Files.createSymbolicLink(dir.resolve("download-123"), backup);
        Path nested = Files.createDirectory(dir.resolve("checkpoint-456"));
        Path linkedImage = Files.createSymbolicLink(nested.resolve("image.42"), image);

        MetaHelper.cleanStaleCheckpointDirectories(dir.toString());

        Assertions.assertFalse(Files.exists(stage));
        Assertions.assertFalse(Files.exists(download));
        Assertions.assertFalse(Files.exists(empty));
        Assertions.assertTrue(Files.exists(image));
        Assertions.assertTrue(Files.exists(saved));
        Assertions.assertTrue(Files.exists(version));
        Assertions.assertTrue(Files.isSymbolicLink(link));
        Assertions.assertTrue(Files.isSymbolicLink(linkedImage));
    }

    @Test
    void startupPreservesWorkerIdentityAndSkipsCloud(@TempDir Path dir) throws Exception {
        Path stale = Files.createDirectory(dir.resolve("checkpoint-123"));
        Files.createFile(stale.resolve("VERSION"));
        Env env = Mockito.mock(Env.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(dir.toString()).when(env).getImageDir();
        boolean enabled = Config.enable_checkpoint_offload;
        String deployMode = Config.deploy_mode;
        String cloudId = Config.cloud_unique_id;
        Field workerId = Env.class.getDeclaredField("checkpointThreadId");
        workerId.setAccessible(true);
        long originalId = workerId.getLong(null);
        try (MockedConstruction<CheckpointWorker> workers = Mockito.mockConstruction(CheckpointWorker.class,
                (worker, context) -> Mockito.when(worker.getId()).thenReturn(321L))) {
            Config.enable_checkpoint_offload = false;
            Config.cloud_unique_id = "";
            Config.deploy_mode = "local";
            Deencapsulation.invoke(env, "startCheckpointWorker");
            Assertions.assertNull(env.getCheckpointWorker());
            Config.enable_checkpoint_offload = true;
            Config.deploy_mode = "cloud";
            Deencapsulation.invoke(env, "startCheckpointWorker");
            Assertions.assertNull(env.getCheckpointWorker());
            Assertions.assertTrue(Files.exists(stale));
            Config.deploy_mode = "local";
            Deencapsulation.invoke(env, "startCheckpointWorker");
            Assertions.assertFalse(Files.exists(stale));
            Path active = Files.createDirectory(dir.resolve("checkpoint-456"));
            CheckpointWorker original = env.getCheckpointWorker();
            Deencapsulation.setField(env, "feType", FrontendNodeType.MASTER);
            Deencapsulation.invoke(env, "startCheckpointWorker");
            Assertions.assertSame(original, env.getCheckpointWorker());
            Assertions.assertTrue(Files.exists(active));
            Assertions.assertEquals(1, workers.constructed().size());
            Mockito.verify(original).start();
            long id = workerId.getLong(null);
            Assertions.assertEquals(321, id);
        } finally {
            Config.enable_checkpoint_offload = enabled;
            Config.deploy_mode = deployMode;
            Config.cloud_unique_id = cloudId;
            workerId.setLong(null, originalId);
        }
    }

    @Test
    void localWorkerReplaysFromOlderBaseVerifiesAndReusesInstalledImage(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("VERSION"), Collections.singletonList("clusterId=1"));
        Env env = Mockito.mock(Env.class);
        Env copy = Mockito.mock(Env.class);
        Env verifier = Mockito.mock(Env.class);
        EditLog log = Mockito.mock(EditLog.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        Checkpoint checkpointer = Mockito.mock(Checkpoint.class);
        Frontend leader = new Frontend(FrontendNodeType.FOLLOWER, "leader", "localhost", 10);
        Mockito.when(env.getNodeName()).thenReturn("leader");
        Mockito.when(env.getFeByName("leader")).thenReturn(leader);
        Mockito.when(env.getClusterId()).thenReturn(1);
        Mockito.when(env.getImageDir()).thenReturn(dir.toString());
        Mockito.when(env.getEpoch()).thenReturn(5L);
        Mockito.when(env.isMaster()).thenReturn(true);
        Mockito.when(env.isReady()).thenReturn(true);
        Mockito.when(env.getHaProtocol()).thenReturn(ha);
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        Mockito.when(env.getCheckpointer()).thenReturn(checkpointer);
        Mockito.when(env.getEditLog()).thenReturn(log);
        Mockito.when(log.getMinJournalId()).thenReturn(1L);
        Mockito.when(log.getFinalizedJournalId()).thenReturn(10L);
        Mockito.when(copy.getReplayedJournalId()).thenReturn(0L, 10L);
        Mockito.when(verifier.getReplayedJournalId()).thenReturn(10L);
        Mockito.doAnswer(call -> {
            File file = call.getArgument(0);
            writeImage(file.toPath());
            return null;
        }).when(copy).saveImage(Mockito.any(), Mockito.eq(10L));

        MetaContext previous = MetaContext.get();
        new MetaContext().setThreadLocalInfo();
        try (MockedStatic<Env> serving = Mockito.mockStatic(Env.class);
                MockedStatic<VariableMgr> variables = Mockito.mockStatic(VariableMgr.class)) {
            serving.when(Env::getServingEnv).thenReturn(env);
            serving.when(Env::isOffloadReplay).thenReturn(true);
            serving.when(Env::getCurrentEnv).thenReturn(copy, verifier);
            CheckpointWorker worker = new CheckpointWorker();
            TStartCheckpointRequest task = new TStartCheckpointRequest(5, 1, "leader", "leader", 5, 10,
                    System.currentTimeMillis() + 60000, 1, FeConstants.meta_version, "test");
            Assertions.assertEquals(TStatusCode.OK, worker.setNextCheckpoint(task).getStatusCode());
            Assertions.assertFalse(worker.isIdle());
            Mockito.doAnswer(call -> {
                Assertions.assertEquals(TCheckpointStage.REPLAYING, worker.getProgress().stage);
                java.util.function.BooleanSupplier stop = call.getArgument(1);
                Assertions.assertTrue(stop.getAsBoolean());
                return true;
            }).when(copy).replayJournal(Mockito.eq(10L), Mockito.any());
            try (MockedStatic<Checkpoint> stats = Mockito.mockStatic(Checkpoint.class);
                    MockedStatic<FileUtils> files = Mockito.mockStatic(FileUtils.class)) {
                files.when(() -> FileUtils.deleteDirectory(Mockito.any(File.class)))
                        .thenThrow(new IOException("cleanup"));
                stats.when(Checkpoint::getMemoryUsedPercent).thenReturn(69L, 75L, 85L);
                worker.runAfterCatalogReady();
            }
            worker.runAfterCatalogReady();
            Assertions.assertTrue(worker.isIdle());
            Assertions.assertTrue(Files.exists(dir.resolve("image.10")));
            Assertions.assertNull(worker.getProgress());
            Mockito.verify(copy).replayJournal(Mockito.eq(10L), Mockito.any());
            Mockito.verify(checkpointer).finishCheckpoint(Mockito.argThat(r -> r.taskId == 1
                    && r.status.getStatusCode() == TStatusCode.OK && r.imageVersion == 10 && !r.isSetSha256()));
            Assertions.assertEquals(TStatusCode.CANCELLED, worker.setNextCheckpoint(task).getStatusCode());

            task.setTaskId(2);
            Assertions.assertEquals(TStatusCode.OK, worker.setNextCheckpoint(task).getStatusCode());
            worker.runAfterCatalogReady();
            Mockito.verify(verifier, Mockito.times(2)).loadImage(Mockito.anyString());
            Mockito.verify(checkpointer).finishCheckpoint(Mockito.argThat(r -> r.taskId == 2
                    && r.status.getStatusCode() == TStatusCode.OK));
            task.setTaskId(3);
            task.setTarget(9);
            Assertions.assertEquals(TStatusCode.OK, worker.setNextCheckpoint(task).getStatusCode());
            worker.runAfterCatalogReady();
            Mockito.verify(checkpointer).finishCheckpoint(Mockito.argThat(r -> r.taskId == 3
                    && r.status.getStatusCode() != TStatusCode.OK));
            Mockito.verify(copy).saveImage(Mockito.any(), Mockito.anyLong());
            serving.verify(Env::destroyCheckpoint, Mockito.times(3));
            variables.verify(VariableMgr::destroyDefaultSessionVariableForCkpt, Mockito.times(3));

            task.setTaskId(4);
            task.setTarget(10);
            Assertions.assertEquals(TStatusCode.OK, worker.setNextCheckpoint(task).getStatusCode());
            Mockito.when(env.getEpoch()).thenReturn(6L);
            worker.runAfterCatalogReady();
            Mockito.verify(checkpointer, Mockito.times(3)).finishCheckpoint(Mockito.any());
        } finally {
            MetaContext.remove();
            if (previous != null) {
                previous.setThreadLocalInfo();
            }
        }
    }

    @Test
    void membershipChangeOrBusyWorkerPreventsDeletion() throws Exception {
        Env env = Mockito.mock(Env.class, Mockito.CALLS_REAL_METHODS);
        CheckpointWorker worker = Mockito.mock(CheckpointWorker.class);
        BDBHA ha = Mockito.mock(BDBHA.class);
        EditLog log = Mockito.mock(EditLog.class);
        Frontend peer = new Frontend(FrontendNodeType.FOLLOWER, "peer", "localhost", 10);
        ConcurrentHashMap<String, Frontend> members = new ConcurrentHashMap<>();
        members.put("peer", peer);
        Deencapsulation.setField(env, "lock", new MonitoredReentrantLock(true));
        Deencapsulation.setField(env, "nodeName", "leader");
        Deencapsulation.setField(env, "epoch", 5L);
        Deencapsulation.setField(env, "checkpointWorker", worker);
        Deencapsulation.setField(env, "haProtocol", ha);
        Deencapsulation.setField(env, "frontends", members);
        env.setEditLog(log);
        Mockito.doReturn(true).when(env).isMaster();
        Mockito.when(ha.matchesCheckpointTerm(5, "leader")).thenReturn(true);
        List<Frontend> snapshot = Collections.singletonList(peer);
        Assertions.assertThrows(IOException.class, () -> env.cleanCheckpointJournals(snapshot, 5, 100));
        Mockito.when(worker.isIdle()).thenReturn(true);
        members.put("peer", new Frontend(FrontendNodeType.FOLLOWER, "peer", "localhost", 10));
        Assertions.assertThrows(IOException.class, () -> env.cleanCheckpointJournals(snapshot, 5, 100));
        members.put("peer", peer);
        Assertions.assertThrows(IOException.class, () -> env.cleanCheckpointJournals(snapshot, 4, 100));
        Mockito.verify(log, Mockito.never()).deleteJournals(Mockito.anyLong());
        env.cleanCheckpointJournals(snapshot, 5, 100);
        Mockito.verify(log).deleteJournals(101);
    }

    @Test
    void constraintReplayErrorsCannotBePublished() {
        Env copy = Mockito.mock(Env.class);
        JournalEntity entry = new JournalEntity();
        try (MockedStatic<Env> env = Mockito.mockStatic(Env.class)) {
            env.when(Env::isOffloadReplay).thenReturn(true);
            for (short operation : new short[] {OperationType.OP_ADD_CONSTRAINT, OperationType.OP_DROP_CONSTRAINT}) {
                entry.setOpCode(operation);
                Assertions.assertThrows(IllegalStateException.class, () -> EditLog.loadJournal(copy, 1L, entry));
            }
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
