# Runtime work notifications v1 (native conversation and workspace file)

2026-11-02 candidate; interface standard baseline API 2723bdc37576eed2cb490c6b240638d1159d8445. This document describes the candidate, not a deployed contract. Responsibility: RB-1 API owns durable work/authorization; Runtime owns local recovery/execution; Web unchanged.

- Runtime offers `nativeWorkNotifications: 1` in `agent.register`. Only a correlated successful `agent_registered` ACK containing exactly `1` enables event-driven discovery. API acknowledges only when conversation execution is enabled. Old API or missing acknowledgement retains existing 3s discovery. Old Runtime is not subscribed.
- `runtime.work.available` uses the standard protocolVersion=1 envelope. `data`: notificationVersion=1, lane=NATIVE_CONVERSATION, tenantId, clientId, agentId, runtimeInstallationId, hostId, runtimeInstanceId, sessionGeneration (decimal string). Exact shared synthetic fixture: `chat/jia-chat-service/src/mmdRegressionTest/resources/contracts/native-work-hint-v1.json`, mirrored into Runtime `conf/cyf-agent-runtime-v1/test/fixtures/`.
- Hint is lossy and coalescible, never command, authorization, completion or durable ACK. No task contents or skill package. Consumer requires confirmed current session and complete matching proof, then invokes existing authoritative HTTP discovery/claim. Additional harmless fields are ignored; unknown lane/version does not execute anything.
- Producer registers its hint only after v5 work and its paired skill row are inserted in the existing transaction. Rollback sends nothing. Post-commit listener queues locally, never performs socket I/O in the transaction. Listener failure must not fail a committed create.
- One 30s compensation scan per WebSocket node discovers queued v5 targets among that node's local subscriptions. No subscriptions means no SQL; no queued work means no hint/Runtime inbox request. SQL partitions before selection; send checks current persistent session fence. Cross-node enqueue or lost hint can wait 30s plus processing/network; no immediate global-delivery guarantee. Database outage never authorizes execution; recovery resumes on availability.
- Runtime performs startup/reconnect discovery. In-flight hints become one trailing discovery; full pages continue while making progress. Local unresolved records/UNKNOWN due times remain recoverable without inbox requests. No idle native discovery timer after negotiation. Workspace-file and heartbeats are unchanged.

## Compensation query cost / installation

Existing owner-state index does not bound a target-based discovery scan. New explicit migration `db/agent-personal-workspace-native-work-index-v1.sql` adds a nonunique covering index over partition, target and queued predicates; does not add CHECK, change facts or claim ownership. It is **not startup DDL** or a correctness admission gate. Fresh catalogs apply it after native-v5; upgrades apply once through authorized snapshot-backed migration, inspect existing index first, and record exact schema/source. No production migration performed by this task. Rollback can leave this additive index; dropping it requires separate maintenance, not state rollback.

Owned MySQL fixture tests real mapper SQL/record mapping, case-exact partition, and EXPLAIN before/after 10,000 synthetic terminal rows. Those results do not establish production latency or query-plan stability at every subscription count. Before release, inspect installed index and representative multi-target plan under the target database statistics; no claim of already improved production CPU.

## Regression responsibility

- `NativeConversationWorkDiscoveryTest`: transaction hint timing, rollback, local partition restriction.
- `NativeConversationWorkDiscoveryMySqlTest`: actual SQL projection, isolation and covering index plan.
- `SkillExecutionServiceTest`: actual v5 producer registration ordering after paired inserts.
- `AgentWebSocketNativeBountyExecutionTest`: current negotiated session only, exact shared wire fixture, never command dispatch.
- `ChatBountyBootstrapRelayRecoveryTest.NativeWorkNotifications`: burst coalescing, trailing wake, empty/no-local subscriptions, missed/remote commit recovery and lifecycle.
- Runtime `native-conversation-wakeup`, `skill-conversation`, `runtime-host`, native poller tests: scheduler, local uncertainty, negotiation/session rejection, old server fallback and payload import closure.

## Workspace-file discovery prerequisite (2026-11-02)

Code review baseline API `604e8d15a65144183adf3839d0fa5569ad8a4f70` found file pickup's
`listQueuedByTarget` selected a mixed-lane page before service-side exclusion of CONVERSATION.
Sixteen older conversation rows could therefore hide all file commands indefinitely. File-lane
membership (`PRIVATE`, `TASK`, historical NULL-as-PRIVATE) now applies in the existing mapper
before ordering/LIMIT. Unknown modes are not interpreted as file commands. This is selection,
not authorization: runtime scope, task lease, business state and command validation stay in their
existing responsibility layers. The only production caller is `runtimeQueuedCommands`; native
conversation discovery uses its separate query and is unchanged. No HTTP/wire/DDL change.

`WorkspaceFileQueueMySqlTest` reproduces the old empty-after-filter page on real owned MySQL,
then checks mixed lanes, historical NULL mode, unsupported/terminal rows, exact partition,
ordering/limit and subsequent pickup after completion. Verification status is recorded in the
root JUYITING-POLLING-20261102 handoff, not implied by this documentation.

This prerequisite does **not** enable workspace-file notifications or remove its 3s poll.
The processor's durable inbox resume/UNKNOWN handling stays untouched. In particular file
pickup is not a claim: already-admitted rows can remain QUEUED until execution progresses.
A future notification consumer must not spin on a full page of duplicates, and must negotiate
file-lane support independently of `nativeWorkNotifications:1`. Expired TASK lease candidates
are still service-filtered after SQL selection; that separate readiness/pagination dependency
must be resolved before declaring the file lane's event-discovery closure complete.

## Workspace-file event discovery candidate (2026-11-02)

This extension supersedes the prerequisite section's pending implementation notes; it is
not deployment evidence. Interface baseline API `189da86d622a37254f31fd5828bf96b7bc01bbbe`.

- Independent offer/ACK `workspaceFileWorkNotifications:1`. Only the current correlated
  successful registration enables file event discovery; `nativeWorkNotifications:1` alone
  never does. File support does not require enabling conversation execution. Old peers keep
  file 3-second discovery. WS subscriptions activate after receipt delivery and retire on
  disconnect/re-registration; hints still check the current persistent session fence.
- Shared `runtime.work.available` envelope, version 1, lane `WORKSPACE_FILE`; all proof fields
  unchanged. Exact fixture `contracts/workspace-file-work-hint-v1.json` is mirrored in Runtime.
  Unknown/unnegotiated lanes, wrong version or session proof never enter command ingress.
- PRIVATE/TASK create registers the target-only event after execution and all input rows;
  actual send is after commit on the existing worker. The historical `NativeConversationWork*`
  classes now carry an explicit lane; no duplicate scheduler or second broker. One 30-second
  compensation pass queries both subscribed lanes together in the process partition. Empty
  subscriptions skip SQL. Hints are not authorization or a durable command queue.
- The authoritative file GET still returns `{items:[...]}` (up to 16), unchanged wire. Inside
  that transaction the existing service checks leases and command eligibility; if a candidate
  page cannot fill the response, it continues by `(created_at, binary execution_id)` keyset
  until full or exhausted. No offsets, row deletion, fabricated lease or duplicate authorization
  logic in SQL/Runtime. Only one candidate page plus the bounded response is retained.
- Runtime reuses the existing coalescing one-shot scheduler. Startup/reconnect always reads;
  idle negotiated file discovery has no periodic timer. HTTP/network failures retain 3s retry.
  Local processor resume/ACK/UNKNOWN recovery remains independent and unchanged. A non-empty
  page is not a claim: duplicates may remain QUEUED during execution. Observe the existing
  drain promise once, wake on completion; only a full page with newly admitted commands and
  already-finished drain can immediately continue. Duplicate-only pages do not spin. In-flight
  hints coalesce; stopped/old-session callbacks cannot wake a replacement loop.
- Compensation intentionally reads candidate state, not business lease authorization. Stale or
  non-dispatchable QUEUED candidates can still cause a 30s hint/read, and a large invalid backlog
  can require multiple bounded pages per GET. This change fixes starvation, not stale-work
  lifecycle cleanup or a bound on total scan duration. Cross-node/lost-hint delay remains about
  30s plus processing. No production CPU/latency savings asserted.
- No new migration in this extension: compensation uses the previous explicit target index;
  its production installation/EXPLAIN still require authorized snapshot-backed verification.
  No startup DDL, CHECK or mandatory size/time cutoff.

Added regressions cover real SQL keyset/lanes, business eligibility traversal, create hint
ordering, transaction publication, shared notifier, WS independent negotiation/fence, mirrored
wire, old-server fallback, full/duplicate pages, real persistent inbox/dedupe, in-flight ownership
and reconnect. Heavy Java results and exact integrated commits belong in the root handoff.

## Unified polling follow-up (2026-11-03, source candidate; not deployment evidence)

Interface baseline: API192a590b2c8b690337818606a6180fca6f99a600,
`docs/interface-standard.md`. Scope is chat outbox scheduling and archive service
availability, not a second queue or a replacement authorization layer.

- `agent.registered.data.archiveJobDiscovery` is a server-declared integer 0/1,
  derived from the same `agent.position-skills.enabled` property as
  ArchiveMaintenanceRuntimeController. A client cannot override it. This property
  does NOT disable the unconditional PositionSkillRuntimeController.
- A correlated, authenticated successful registration with 0 suppresses archive
  job discovery only. 1 enables the existing path; absent field preserves older
  API behavior. Re-registration replaces the capability. Invalid values reject
  registration. A prior in-flight positions query cannot start archive discovery
  after registration/session replacement. No permanent 404 negative cache.
- Shared complete envelope fixture:
  `chat/jia-chat-service/src/mmdRegressionTest/resources/contracts/archive-discovery-registration-v1.json`,
  mirrored in Runtime `conf/cyf-agent-runtime-v1/test/fixtures/`.
- ChatDeliberationOutboxWakeup is an in-process after-commit scheduling hint.
  Dispatch/final/cancel/action/revision/submission producers and retry/ACK
  settlements publish it; rollback publishes nothing. Claims still use the
  authoritative SQL transaction, fencing and existing ACK/lease rules.
- Relay uses one coalesced one-shot discovery timer, existing four delivery slots,
  and a 5-second compensation ceiling (not an application request deadline).
  Successful delivery/slot release wakes the next batch; future retry/ACK/lease
  deadlines are read in the configured tenant/client partition, including those
  crossed during discovery. Restart/lost or cross-process hints recover from DB.
  Idle scans do two bounded-result queries per pass; this reduces frequency,
  not the number of rows a query could examine. Existing status index is reused;
  no DDL. Heartbeats and business cancellation checks remain necessary timers.
- Stop invalidates timer ownership, prevents executor resurrection and releases
  slots for never-started queued deliveries; durable claims recover by lease.
  Notification failure cannot roll back a committed business transaction.

Runtime1.3.37/bridge1.1.27 also reuses existing 15s-to-5min jittered recovery
scheduling for command-local transport/unconfirmed-response/environment errors.
This is no timeout, terminal state or grant to replay UNKNOWN. Persisted state is
unchanged; retained native mapping mismatch has an explicit environment-changed
code, while unsafe marker structure retains its original failure. Rejected HTTP
bodies are canceled; numeric HTTP status is reported without payload/credentials.
Tests cover commit/rollback, coalescing, deadline crossing, restart, failure,
real partitioned SQL, capability negotiation and no second model invocation.
Historical recovery records and one unreproduced wire rejection remain separate
operational findings; backoff does not mean those executions are repaired.


## 成果投影即时提示（2026-11-03候选，未发布）

此节为API内部实现，不改变Runtime/Web协议。原生结果commitResult、明确失败failLocked/recordEffect收口及撤销revoke在原事务提交后发布WorkspaceExecutionProjectionHint（scope和executionId，不含成果正文）。Chat现有asset relay单worker合并同执行提示，按精确执行查询持久候选，再独立调用原投影事务；原任务根→会话锁顺序、授权、摘要与幂等不变。提示失败不改变已提交结果，不自动重新执行模型。PRIVATE/TASK及旧protocol4不加入本提示链。

正常结果不等下一次5秒扫描；遗漏/跨实例/启动恢复沿原分页补偿，周期收敛为30秒（与原生发现补偿同量级）。这一取舍允许漏通知后额外等待约30秒加处理，不承诺实时上限；不新增表/MQ/数据库deadline查询，不把内存提示当完成事实。停止/重启丢弃本地提示，持久扫描恢复；实例内不并行扫描/投影，无新增线程池。

回归入口：ChatBountyAssetRelayTest、WorkspaceProjectionHintTest、WorkspaceProjectionQueryMySqlTest、SkillExecutionServiceTest。覆盖提交/回滚、失败不影响已提交结果、重复及在途提示、停启代次、精确scope/终态/旧协议排除和无通知补偿；正式Flow与上线状态见根handoff JUYITING-POLLING-20261102。不能据本候选声称纯文字模型回复或端到端响应已提速。

## 定时成果消息领取（协议 1，可选）

`agent.register` 提议、`agent.registered` 回显 `messageWorkNotifications: 1`，独立于岗位技能和密议。
仅当文本成果首次成功绑定或视频进入 PUBLIC，提交后向当前匹配租户、客户端、所有者和 Agent 的健康会话提示。
复用 `runtime.work.available`、`notificationVersion: 1` 和原会话字段，`lane: RESULT_MESSAGE`；
不传所有者、内容、订单、收件人或凭证。旧端未协商继续每次心跳探测。

提示不是投递指令。Runtime 校验会话并合并在途提示，仍经 `/messages/take`（operation=null）鉴权、锁内重查并领取；
成功领取后连续排空最多八次，空队列从探测开始 90 秒后随心跳补查。断连换代、安装变化和失败不继承空闲期。
提示丢失或跨实例时可能延迟到补查，超过订单截止时间不补发。显式发送、未知送达处理不变。
回归：NativeMessageMySqlTest、AgentWebSocketNativeBountyExecutionTest、runtime-host.test.mjs、native-message.test.mjs。

## 已授权成果动作（候选；独立于消息投递）

注册协商 `resultWorkNotifications: 1`。后端只向匹配主体、所有者、健康实例与会话的订阅者发送 `runtime.work.available`，`notificationVersion: 1`，`lane: RESULT_ACTION`；沿用原身份字段，不携带正文、账号或写授权。原成果绑定事务提交后首次提示，漏送或重连由原订单复查在未领取或 CHECK 到期时再次提示。未到期 CHECK、已领取 RENDER、终态不会因此重新执行。不是新队列，不处理浏览器登录。

设备适配器在注册后通过 v1 POST `/internal/agent/executions/videos/bind`，data 为 `{selection,until}`，selection 同 take，until 为本机授权截止时间（毫秒），返回 data=true。只登记配置，不领取任务。失败仅借现有恢复入口有限重试，修改配置需重新注册。旧空闲摘要字段退役。新 Runtime 收到提示后才请求 `/internal/agent/executions/videos/jobs`（v1 POST，data 为 selection），必须重新核对设备、技能与订单，seal 后只允许查原稿。API 先升级，旧 Runtime 不能登记新绑定；未协商不回退心跳领取。此适配器仍调用原有授权宿主，不把普通直连技能升级为投稿权限。回归：NativeMessageMySqlTest、AgentWebSocketSkillExecutionRegistrationTest、native-video.test.mjs、runtime-host.test.mjs。

**授权动作的长作业**：`jobs` 返回 [] 或一条与 take 同结构的工作。首领 `QUEUED` 只发一次正文，持久化 PREPARING；15 秒后可重新领取只读 `PREPARING`（无正文，换 claim，旧 claim 不能 seal）。宿主通过同一 `/v1/jobs/submit` 和 `/v1/jobs/lookup` 返回 PENDING、SUCCEEDED 或 FAILED。制片完成后仍须先验权和 seal，只有成功 seal 的调用方可以提交一次；CHECK 首次 30 秒后、后续 60 秒后可查原稿，不再提交。上述时间是最早可领取时间，不是承诺送达时间。旧 take 不接 PREPARING；历史 RENDER 不猜测、不重放。宿主独立安装，无需新增表。仅共享作业传输和回执语义，成果授权仍归原订单，不从普通直连授予投稿权限。

## Protocol 6：已受理外部作业的延时恢复（候选，非视频专用）

沿用 `POST /internal/agent/executions/{executionId}/runs/{runId}/effects/{effectId}/result`，不增加消息类型。可信适配器返回 PENDING 时，Runtime 先把原作业 ID、效果摘要和延时写入当前执行的本地存储，再发送以下 data（公共信封遵循接口规范 1.4）：

```json
{"executionId":"exec","snapshotSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","fence":{"version":"1","token":"00000000-0000-0000-0000-000000000001"},"effectSha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","providerBindingRevision":null,"status":"ACCEPTED","providerRequestId":"job","resultSha256":null,"resumeAfterSeconds":60}
```

- 延时为可选整数秒，1 至 86400。仅用于包含原作业 ID、无最终结果摘要的 ACCEPTED。省略时沿用原报告语义。外部作业 ID 是不透明索引，不是 URL、访问凭据或用户输入的命令。不得把通用接口用作个人浏览器状态探测。
- 首次确认异步受理时，原事务记录外部执行已开始和对应租约版本，避免补偿索引反复发现同一笔工作。后端在同一事务登记 `agent.effect-resume` 并保存 `resumeAt`；复查通过后走原 `runtime.work.available`。该通知无执行权，不能触发重新提交。终态回报取消登记。未收到确认不能将挂起当作成功完成。
- Runtime 停止本次续租，退出执行槽位。`resume` 返回的 `effects` 必须与本地记录、授权及绑定吻合；只调用 `lookup`。断线恢复仍依赖原执行检查点；不支持无检查点的跨机迁移。错过通知时沿用本地恢复调度，不另建周期任务。此版本不提供公网回调入口。
- 仅在可信适配器实现 `asyncDirect` 后启用。既有同步适配器、离线脚本和模型返回的 JSON 不自动取得该权限。尚未迁移 `resultSkill`，未授权发布、发信或操作浏览器。
- 验证：SkillExecutionServiceTest、SkillEffectWakeMySqlTest、skill-conversation.test.mjs、skill-execution-store.test.mjs、native-image-tool.test.mjs（测试替身，不实发）。
