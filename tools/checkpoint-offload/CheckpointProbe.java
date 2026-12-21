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

import org.apache.doris.DorisFE;
import org.apache.doris.catalog.Env;
import org.apache.doris.common.ClientPool;
import org.apache.doris.common.Config;
import org.apache.doris.common.FeConstants;
import org.apache.doris.common.GenericPool;
import org.apache.doris.common.ThriftServer;
import org.apache.doris.thrift.FrontendService;
import org.apache.doris.thrift.TNetworkAddress;

import org.apache.commons.pool2.impl.GenericKeyedObjectPoolConfig;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.lang.management.ManagementFactory;
import java.util.List;

public class CheckpointProbe {
    // The test pair shares one IP. Route only the heartbeat socket, leaving ping and its reply intact.
    private static void routeHeartbeat() {
        ClientPool.frontendHeartbeatPool = new GenericPool<FrontendService.Client>("FrontendService",
                new GenericKeyedObjectPoolConfig(), 2000,
                Config.thrift_server_type.equalsIgnoreCase(ThriftServer.THREADED_SELECTOR)) {
            @Override
            public FrontendService.Client borrowObject(TNetworkAddress address) throws Exception {
                address.setPort(19120);
                return super.borrowObject(address);
            }
        };
    }

    public static void main(String[] args) {
        FeConstants.checkpoint_interval_second = 1;
        // Two loopback FEs use distinct ports. Route only the leader's checkpoint requests.
        if (args.length == 0) {
            ProxySelector original = ProxySelector.getDefault();
            ProxySelector.setDefault(new ProxySelector() {
                public List<Proxy> select(URI uri) {
                    if ("/checkpoint".equals(uri.getPath())) {
                        return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 18130)));
                    }
                    return original.select(uri);
                }
                public void connectFailed(URI uri, SocketAddress address, IOException e) {
                    original.connectFailed(uri, address, e);
                }
            });
        }
        Thread monitor = new Thread(() -> {
            var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            var mem = ManagementFactory.getMemoryMXBean();
            try (var out = new PrintWriter(new FileWriter("samples.csv"), true)) {
                while (!Files.exists(Path.of("monitor"))) Thread.sleep(100);
                Env env = Env.getServingEnv();
                if (Boolean.getBoolean("test.routeHeartbeat")) routeHeartbeat();
                var worker = env.getCheckpointWorker();
                long target = -1;
                boolean promoted = false;
                if (worker != null) Files.writeString(Path.of("worker"), "" + worker.getId());
                while (true) {
                    if (!promoted && worker != null && env.isMaster() && env.isReady()) {
                        if (env.getCheckpointWorker() != worker || !worker.isAlive()) throw new AssertionError();
                        Files.writeString(Path.of("master"), worker.getId() + "," + env.getEpoch());
                        promoted = true;
                    }
                    out.println(System.currentTimeMillis()+","+mem.getHeapMemoryUsage().getUsed()+","
                            +os.getProcessCpuTime()+","+env.getReplayedJournalId());
                    if (Files.deleteIfExists(Path.of("roll"))) {
                        env.getEditLog().rollEditLog();
                        target = env.getEditLog().getFinalizedJournalId();
                        Files.writeString(Path.of("target"), "" + target);
                    }
                    if (target > 0 && worker != null) {
                        for (var fe : env.getFrontends(null)) {
                            var hb = fe.getCheckpointHeartbeat();
                            if (hb != null && hb.getRpcPort() == 19120 && hb.getReplayedJournalId() >= target) {
                                var sample = hb.getCheckpointResources();
                                Files.writeString(Path.of("heartbeat-" + target),
                                        hb.getName() + "," + sample.getHeapUsedPercent()
                                                + "," + sample.getUsableBytes() + "," + sample.isAvailable());
                                target = -1;
                                break;
                            }
                        }
                    }
                    if (Files.deleteIfExists(Path.of("recover"))) Config.checkpoint_offload_min_free_mb = 100;
                    if (Files.deleteIfExists(Path.of("gc"))) System.gc();
                    if (Files.deleteIfExists(Path.of("baseline"))) Config.enable_checkpoint = true;
                    Thread.sleep(10);
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        monitor.setDaemon(true);
        monitor.start();
        DorisFE.main(args);
    }
}
