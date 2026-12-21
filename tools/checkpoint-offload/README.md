# Doris 4.1.2 Checkpoint 备机卸载

基线为 Apache Doris 4.1.2（aec169d20256a788de448f46737b5fb53ee3b4e3）。适用范围为同版本、非 Cloud、使用 BDB JE 的 FE 集群。保留完整 Image 格式和 Journal 格式。FE 心跳 Thrift 返回值新增可选字段。测试结果见 [验证报告](REPORT.md)。

## 开关和部署

所有 FE 使用相同配置，重启生效。默认关闭。Cloud 继续走 Checkpoint 原流程，保留其 Tablet 统计处理。仅在所有 FE 都升级到同版本、时钟同步、集群 token 非空并且 HTTP 端口相同时启用。确认节点间能通过受信任内网访问 HTTP，且允许 POST 和 PUT。签名保护任务与摘要，HTTP 不提供机密性。以下数值为默认值。

```ini
enable_checkpoint_offload = false
checkpoint_offload_max_entries = 0
checkpoint_offload_timeout_seconds = 600
checkpoint_offload_min_free_mb = 512
checkpoint_offload_stop_heap_percent = 55
checkpoint_offload_transfer_mb_per_second = 0
```

- 保留原启停开关 enable_checkpoint。max_entries 为每份 Image 允许新增的 Journal 条数，0 表示不限制。软阈值按 JVM 已用堆除以最大堆计算，应低于 metadata_checkpoint_memory_threshold（默认 70）。硬阈值拒绝任务，避免依赖主动 GC。磁盘保留量使用 MiB，接收端同时检查声明长度。带宽为每条接收流 MiB/s，0 不限速。
- 当前采用整群开关。启用后拒绝原 /put 写入，避免旧链路绕过任期校验。混合配置会阻止分发或者清理。回退时先暂停 Leader 调度并等任务结束，再统一关闭重启，检查最新 Image 与余下日志能衔接，再恢复调度。原接口 /image 仍用于引导。
- 观察日志 Published checkpoint 与 Distributed checkpoint。前者表示 Leader 已落盘，后者表示所有成员均确认，水位只允许删除完整 BDB 段。反复看到 peer rejected checkpoint 时检查对端配置、磁盘、任期和日志，禁止手动跳过离线 FE 或删除 Journal。

## 源码映射

参考 [StarRocks #52103](https://github.com/StarRocks/starrocks/pull/52103/files) 和下表的后续变更。Doris 路径均相对 fe/fe-core/src/main/java/org/apache/doris。

| 参考实现 | Doris 入口和取舍 |
| --- | --- |
| CheckpointController.runAfterCatalogReady / createImage / selectWorker | master/Checkpoint.doCheckpoint 保留原 Leader 定时器和备份锁，开关启用后进入 master/CheckpointController.run。沿用 #52103 的排序。从 FE 心跳缓存判断堆、磁盘、基线、进度和忙闲状态，通过过滤的非 Leader FE 统一按堆使用率升序排列，OBSERVER 和 FOLLOWER 同等参与，Leader 始终兜底。实际执行前再次检查封口范围和最早日志。 |
| CheckpointWorker.setNextCheckpoint / GlobalStateCheckpointWorker.checkEpoch | catalog/Env.startCheckpointWorker 在两种启动入口做一次注册。master/CheckpointWorker.submit 只投递一个任务，固定线程持有独立 MetaContext，初始化和释放 Env、VariableMgr 均在受保护区。升主不更换 Worker。原版 MASTER 降级退出语义不变。 |
| doCheckpoint、finishCheckpoint、cancelCheckpoint、downloadImage | SR 使用 RPC 下发、结果队列和 HTTP 下载。这里复用 httpv2/meta/MetaService 和已有 FE HTTP 端口，以一次 POST 返回签名结果及文件，省去回调队列与临时文件下载地址。超时由 CompletableFuture 和阶段检查协作处理。相应代价是占用请求线程，连接中断不保证立即停止执行。 |
| [#58507](https://github.com/StarRocks/starrocks/pull/58507/files) 的 AtomicReference、getAndSet 和 preCheckParamValid | Worker 在同一监视器下认领任务和 future，忙时拒绝。按 epoch、sequence 过滤重复与乱序。相同位点的分发允许摘要一致的幂等确认。生成必须严格推进。 |
| [#84450](https://github.com/StarRocks/starrocks/pull/84450/files) 的 MetaHelper.downloadImageFile 及损坏文件测试 | Worker 在私有目录校验头部 journal ID，再用新 Env 走 MetaReader 完整加载及 footer checksum。Doris loadImage 会按文件名设位点，不能只比较加载后 ID。Leader 和接收 FE 对临时文件检查精确长度、签名及 SHA-256，强制刷盘、同目录原子改名、同步目录。无忽略摘要的开关。 |
| [#85117](https://github.com/StarRocks/starrocks/pull/85117/files) 的 copyBytes、downloadSpeedLimit | master/CheckpointTransfer.receive 对回收和分发统一分块、检查时限、按需限速。未改动其他启动下载。 |
| pushImage / getMinReplayedJournalId / deleteOldJournals | PUT 返回签名回放 ID。Controller.distribute 在全员成功后才取上份 Image、Storage 最新已验证版本和其他 FE 回放进度的最小值。Env.cleanCheckpointJournals 在成员锁内复查任期、成员和本机 Worker，再用 watermark + 1 调用 BDBJEJournal.deleteJournals。 |

## 心跳与调度

沿用现有 HeartbeatMgr 周期性 Thrift ping。FrontendServiceImpl.ping 在校验集群、部署模式和 token 后，通过 TFrontendPingFrontendResult 第 11 个可选字段 checkpointResources 返回堆使用率、Image 目录可用字节、Worker 可用状态（空闲且满足本机内存和磁盘阈值）和最新 Image 位点。回放进度沿用 replayedJournalId。关闭卸载或没有采样时不设置此字段。升级时需重新生成 Thrift 代码。

- Worker 空闲时按心跳周期采样本地磁盘与 Image 位点，避免在 RPC 线程扫描目录。堆与忙闲在响应时获取。磁盘样本和心跳可能滞后，Worker 接单后仍复查真实资源、日志覆盖和基线。
- HeartbeatMgr 将响应交给 Frontend.handleHbResponse。Leader 用 volatile 一次发布整份心跳，资源字段不写入 Journal 和 Image。心跳失败、缺字段或回放旧心跳时清空缓存。新 Leader 需要等到亲自收到心跳后才能选择远端。
- 每轮 Controller 固定一份排序数据，忽略超过三个心跳周期、时间在未来或回放落后的样本。没有合格备机时走 Leader Worker。刚滚动日志或发布新 Image 后，心跳尚未赶上也会触发本机兜底。调度不再发送 HTTP HEAD。POST 和 PUT 仍用于生成与分发。

## 一轮执行与故障边界

1. Leader 读取最新 Image 位点 B 和已封口位点 F，指定上界 T。每次尝试带协议版本、元数据版本、集群 ID、epoch、递增序号、B、T、双方节点名与截止时间。HMAC-SHA256 分别绑定生成、结果、安装和确认。Worker 通过 ha/BDBStateChangeListener 的 JE 主节点名和 BDBHA.fencing 使用的 epochDB.count() 校验任期。Leader 还检查自身 Env.epoch。
2. Worker 确认本地基线与任务一致，要求最早日志覆盖 B+1。每次最多推进 1024 条，在完整回放后检查软阈值。必须满足 B < 实际位点 <= T。硬压力、超时、缺失记录或任期变化使任务失败。保存前执行 postProcessAfterMetadataReplayed，验证后释放副本。后续从新 Image 开始，不保留跨轮可变 Env。
3. BDBJournalCursor 打开失败、解码失败、非连续记录与 EditLog 通用回放异常终止卸载任务，历史 OP_REMOVE_FRONTEND 在副本删除元数据时跳过进程退出。Serving 路径保留原异常语义。确定的回放失败通过签名 422 结束本轮，节点不可用可尝试下一个候选。未承诺 JVM 在真实 OOM 后可恢复。
4. Leader 仅接纳当前请求绑定的返回值，重新检查任期和基线再发布。生成节点也必须接收正式分发。PUT 先检查没有旧任务占用，并推进序号以拦截迟到请求。任何缺员、落盘错误或签名失败均保留日志，下轮优先重试分发。待分发状态存在内存中，Leader 重启后依赖后续新检查点再推进清理。
5. 目录同步失败时允许已改名文件留存，本轮不清理 Journal。磁盘正常时 finally 清理临时目录。异常停机可能遗留 offload-*，其中任务目录可能含 VERSION，按元数据保护，只能在停机确认无任务后处理。严禁上传这些目录。

## 复现

使用 JDK 17，按 Doris 4.1.2 标准流程生成 gensrc 并打包 FE。JUnit 入口为 org.apache.doris.master.CheckpointOffloadTest。集群脚本依赖 Python 3 和 PyMySQL，运行目录为仓库根，要求测试端口空闲。仅限隔离主机，FE HTTP 可能监听全部网卡。每次必须指定不存在的目录。不要并行启动多组。

```sh
cd fe
mvn -pl fe-core -am test -Dtest=CheckpointOffloadTest -Dsurefire.failIfNoSpecifiedTests=false -Dskip.doc=true
cd ..
lab=$(mktemp -d)
export CHECKPOINT_CP="$lab:$PWD/fe/fe-core/target/doris-fe.jar:$PWD/fe/fe-core/target/lib/*"
javac -proc:none -cp "$CHECKPOINT_CP" -d "$lab" tools/checkpoint-offload/CheckpointProbe.java
for mode in step pressure early follower election stock remote
do
    python3 tools/checkpoint-offload/cluster.py "$lab/$mode" 2000 "$mode" || exit 1
done
```

脚本只创建合成视图。启动器将检查间隔改为一秒，用文件信号触发滚动、GC、恢复磁盘阈值和启动调度。同机双 FE 用测试启动器把心跳 RPC 端口转到 19120，HTTP 端口转到 18130。脚本在开启调度前验证来自备机的真实心跳及回放位点。任务、Image 和确认全部通过生产实现传输。保留运行目录供本地复查，发布时仅使用脱敏统计数据。
