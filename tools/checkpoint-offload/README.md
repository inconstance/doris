# FE checkpoint offload on Doris 4.1.2

The feature is disabled by default. Upgrade all FEs, then set
`enable_checkpoint_offload=true` at startup on every FE. Cloud retains the existing path.
Use matching FE metadata versions, a shared cluster token, synchronized clocks and a trusted
FE network. The existing FE RPC and HTTP transports do not add encryption here.

## Follow one round

1. The leader's existing Checkpoint daemon runs CheckpointController. It snapshots the
   finalized journal position. Candidates with no failures go first, followed by
   older failures before newer ones. Ties use ascending checkpoint memory usage from ping.
   Follower and observer have equal priority. The leader ranks last within a tie.
   Only explicit rejection allows another candidate. A lost start reply
   leaves the attempt waiting for its callback until the original deadline. A failed
   attempt is retried next round. Success clears the failure history.
2. startCheckpoint admits a single attempt and returns immediately. The same worker
   thread owns the checkpoint Env across role changes. It checks the JE epoch and master,
   replays one cursor, saves to a private directory and reloads in a fresh Env.
3. After local publication, finishCheckpoint reports epoch, task ID, worker, actual
   position and, for remote work, SHA-256. The controller registers the attempt before sending the RPC.
   An expired or mismatched result cannot satisfy the current wait.
4. The leader pulls the verified version via /image. Receivers check size, digest,
   header and footer structure, force the file, recheck authority and base, rename
   atomically and force the directory. Only the generating worker deserializes the image.
   A node already at that version need not reproduce identical bytes.
   Offload transfers verify SHA-256 while writing, using the same copy and rate policy as regular image downloads.
   The signed /put request binds the leader, recipient, epoch, version and digest.
5. Every round, /put confirms the requested version in the Doris response body.
   A peer can install up to the local JE target of its active replay even while
   applying earlier entries. Outside replay it uses its applied position. It downloads only
   missing images and syncs the directory before confirming an existing image,
   including after a failed sync following rename. The leader reuses only the digest
   of its immutable file. Once all peers confirm, it reads live progress through
   /journal_id. An unavailable or busy member defers journal deletion. The leader
   rechecks term and membership under the backup and membership locks before
   deleting complete segments through
   the minimum of the leader's previous image and the members' replay positions.
   No peer acknowledgement survives the round. A failed distribution does not roll back
   the image or block the next generation.

## Controls and limits

| Setting | Default | Effect |
| --- | ---: | --- |
| checkpoint_offload_stop_heap_percent | 85 | Reject after loading if already at the limit, otherwise stop after a batch of 1024 records. Zero disables soft stops. |
| metadata_checkpoint_memory_threshold | 70 | Admission only. Uses old generation usage, falling back to heap usage, like legacy checkpoint. |
| checkpoint_offload_min_free_mb | 512 | Local free-space guard. |
| checkpoint_offload_timeout_seconds | 86400 | Absolute deadline set when each attempt starts. |
| checkpoint_offload_progress_timeout_seconds | 600 | Maximum time without measurable progress while awaiting completion. Zero disables this check. |

All four `checkpoint_offload_*` settings are mutable. The worker reads the stop threshold before replay and every 1024 entries.
The free-space reserve applies at the next disk check, including before saving or receiving an image.
Update each participating FE. Only `enable_checkpoint_offload` requires a restart.

A successful live heartbeat reports only the active epoch,
task ID, phase and position. Load, save, verification and hashing count bytes, replay
reports the last applied journal ID. Post-processing has no work counter and uses
the overall deadline. The controller reads local progress directly for leader fallback.
An offline member or three heartbeat intervals without the matching task end the wait.
The worker is not forcibly stopped and cannot accept another task until it finishes.
Image download and distribution retain the existing HTTP socket timeout settings.

A replica rejecting admission for memory pressure schedules recovery on its worker.
The serving Env can evict cold tables before requesting GC at the configured consecutive
failure count (`checkpoint_manual_gc_threshold`, zero disables GC). The leader skips both.
Admission is retried on the next request.

Soft stops must advance the leader's base. Missing records and premature EOF fail the attempt.
A single large record, image serialization or reload can exhaust memory between checks.
Deadlines are cooperative. An interrupted transfer can leave a valid newer image on the worker.
There is no automatic fallback from corrupt images. An unavailable peer can cause journal growth.

Reserve `checkpoint-<digits>` and `download-<digits>` under the image directory for offload.
Before starting the worker, each FE removes abandoned directories matching these names
if empty or containing only regular `VERSION` and `image.<digits>` files. Cleanup skips
links and unexpected contents. Role changes do not repeat this scan.

## Source references and tests

The control flow follows StarRocks PR 52103 and its task handoff and timeout fixes in
58507. The integrity and durability concerns from 84450 and 85117 map to the existing
Doris MetaHelper transfer path plus SHA-256 and forced publication. Doris retains its
own image format, replay isolation and incremental stop policy.

Regenerate Thrift before building. From fe, select CheckpointOffloadTest, MetaHelperTest
and StorageTest with Maven Surefire. The tests use temporary files, local JE and mocked
FE transports. They do not establish cluster failover, live throughput or memory savings.
