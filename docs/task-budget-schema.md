# 事项费用：表结构与关系

2026-11-29，源码清理候选。字段基线来自API `c138908030` 的DDL及显式迁移；本轮保留表没有改列。**未查询或迁移生产库**。唯一维护入口与数据保全条件见[Schema操作说明](../ops/schema/README.md#budget-schema-retirement)。

## 范围与变化

- 原关联清单：44张主表＋9张兼容表＝53张物理表，另1个解析视图。
- 本候选从主程序、初始化DDL、Mapper和配置中移除6张废弃/派生表，保留 **47张物理表、485列**；不是47张费用预估新增表，也不是一次请求访问47张。
- 不改变报价、历史快照和资金原文，不把当前版本指针/不可变修订误作冗余。
- 纯离线近邻对照仍保留；旧在线估算器不再自动装配。一般用户原件的离线读取仍受原owner条件保护，不接入共享报价。
- 不新增替代表、不转存为另一套JSON表、不在正常启动自动DROP。历史安装DDL只在测试资源作为迁移输入保留，不打进应用主资源。

### 退役清单

| 表 | 原职责 | 当前替代/退役理由 |
|---|---|---|
| `economy_task_estimator_evidence` | 旧私有近邻校准原件 | 在线已由共享group revision/study承担；离线读冻结文件，不再读这张表 |
| `economy_task_estimator_current` | 旧私有校准头 | 现行在线只读group head |
| `economy_task_benchmark_use_grant` | 旧近邻基准用途许可 | 当前共享登记已有publish approval/group member，不重复维护旧在线授权链 |
| `economy_task_benchmark_use_stop` | 上述旧许可撤回 | 当前共享撤回仍由现行发布域/成员/头事务负责，不削弱撤回保护 |
| `economy_task_benchmark_use_projection` | 旧在线近邻基准投影 | 不再作为在线候选输入，原case/review/sample仍保留 |
| `economy_history_feature_projection` | 旧向量读取加速投影 | 当前报价不扫描历史向量；离线需要时读取原始quote |

**不是按表名包含history/revision就删除。** 存量非空旧表可能含唯一批准/校准原件；提供的退役脚本在任何DROP前拒绝全部删除，不能通过先清空表绕过。需另行迁移并核对原件后再退役，不能把本候选宣称全环境已经减表。

## 关系与权威来源

下表是业务关系，不表示全部都有数据库外键。物理PK/UK/FK在各表字段节完整列出；跨模块关系不增加反向私表查询。

| 上游 → 下游 | 基数/关联 | 一致性责任 |
|---|---|---|
| task → requirement snapshot → current requirement | 一事项多revision；current选择当前revision | Agent原需求事务；正文/scope不得成为两个独立写源 |
| skill product version ↔ capability quote spec | binding连接商品版本与能力版本/semantic SHA | Agent技能发布/撤回事务；已签引用原件保留 |
| runtime → pricing profiles → cost route | 登记中多个配置/资源引用；路由按reference SHA找head/revision | Runtime真实登记，Agent认证绑定，Economy路由版本 |
| model/tool current → price | 每个价格键至多一个当前版本；同键多个历史版本 | FK固定版本，旧报价不随指针变化 |
| quote batch → quote | 一批多个候选；batch/候选关系在报价snapshot绑定中，不虚构quote.batch_id外键 | Economy批次原子提交及业务幂等 |
| quote preparation → quote → resolved view | 一原件可被同作用域多个旧报价引用；视图校验SHA并还原原字节 | 不覆盖/删除旧原件；view不是新报价表 |
| quote → charge → escrow | 被确认的quote绑定事项charge及其托管 | 原事项锁、资金事务、一次预占/结算 |
| transaction → entry → account | 一事务多分录；分录记入相应账户 | 原资金平衡与幂等；不得用task_cost代替 |
| escrow → funding lot | 一托管多来源批次 | 原资金来源追溯与释放 |
| execution set → execution member | 一事项集合多执行/run | Agent权威应有成员；未知用量不是零 |
| execution set/member → membership receipt/received run | 跨模块送达一份闭合事实，多批成员 | Economy验证数量/摘要/版本齐全；接收进度不是执行事实 |
| execution/run → capture → record/receipt/origin/dispatch group | 一capture多记录/接收回执；origin约束唯一归属，配置投影有修订 | 原来源鉴权、去重、完整性；收件回执不等于供应商成本 |
| actual call → usage attempt → usage revision → task cost | 一调用多成本修订，再按事项汇总 | 实际人民币成本，不追改用户文报价 |
| task/quote或benchmark → sample → member/revision | 一整单样本，多成员/证据修订；返工不新建“另一单” | 整单验收、配置匹配与全部实际计量齐备才READY |
| benchmark case → closure/review/sponsorship | case事前原件、闭合进度、评审及可选独立资金授权 | 四种不同事实，不能把成员齐全当验收或把批准当支出 |
| publish approval/study → group member → build evidence → group revision → head | 获准来源组成组，构建固定证据/价本，成功后切当前头 | 原发布/撤回事务；domain epoch用于并发失效 |
| group head/revision → quote | 多个报价可使用同一已发布基准；报价冻结金额和依据修订 | 新价只影响新报价，不增加旧单收费 |

共同域键：`tenant_id/client_id`；私有事项还绑定`owner_jiacn/task_id`。共享成本组不以owner拆价，但共享样本必须来自真实获准发布的数据。

## 字段字典

JSON内部契约归原业务规格；下列计数只计物理SQL列。索引/约束按DDL如实列出，不将已有CHECK解释为本轮新增业务校验；本轮没有增加CHECK。

### 需求、能力及登记（5张）

#### `agent_task_requirement_snapshot`

Agent：不可变需求/用户确认范围版本，报价按revision绑定。

DDL：[agent-task-requirement-snapshot-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-task-requirement-snapshot-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `tenant_id` | `VARCHAR(50) COLLATE utf8mb4_0900_bin NOT NULL` |
| `client_id` | `VARCHAR(50) COLLATE utf8mb4_0900_bin NOT NULL` |
| `owner_jiacn` | `VARCHAR(50) COLLATE utf8mb4_0900_bin NOT NULL` |
| `task_id` | `VARCHAR(100) COLLATE utf8mb4_0900_bin NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `confirmation_id` | `VARCHAR(100) COLLATE utf8mb4_0900_bin NOT NULL` |
| `task_version_at_confirmation` | `BIGINT NOT NULL` |
| `title` | `MEDIUMTEXT COLLATE utf8mb4_0900_bin NOT NULL` |
| `description` | `MEDIUMTEXT COLLATE utf8mb4_0900_bin NULL` |
| `content_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `source` | `VARCHAR(20) COLLATE utf8mb4_0900_bin NOT NULL` |
| `created_at` | `BIGINT NOT NULL` |
| `scope_schema` | `VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_json` | `JSON NULL` |
| `scope_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_input_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_confirmed_at` | `BIGINT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_atrs_scope_revision (tenant_id,client_id,owner_jiacn,task_id,revision)`
- `UNIQUE KEY uk_atrs_confirmation (tenant_id,client_id,owner_jiacn,task_id,confirmation_id)`
- `KEY idx_atrs_task_latest (tenant_id,client_id,owner_jiacn,task_id,revision,id)`

#### `agent_task_current_requirement`

Agent：当前需求读取投影；由原需求事务同步，不是第二个确认来源。

DDL：[agent-task-current-requirement-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-task-current-requirement-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) COLLATE utf8mb4_0900_bin NOT NULL` |
| `client_id` | `VARCHAR(50) COLLATE utf8mb4_0900_bin NOT NULL` |
| `owner_jiacn` | `VARCHAR(50) COLLATE utf8mb4_0900_bin NOT NULL` |
| `task_id` | `VARCHAR(100) COLLATE utf8mb4_0900_bin NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `title` | `MEDIUMTEXT COLLATE utf8mb4_0900_bin NOT NULL` |
| `description` | `MEDIUMTEXT COLLATE utf8mb4_0900_bin NULL` |
| `content_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `source` | `VARCHAR(20) COLLATE utf8mb4_0900_bin NOT NULL` |
| `scope_schema` | `VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_json` | `JSON NULL` |
| `scope_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_input_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_confirmed_at` | `BIGINT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id)`

#### `agent_capability_quote_spec`

Agent：已发布能力成本语义版本。

DDL：[agent-capability-quote-spec-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-capability-quote-spec-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `capability_id` | `VARCHAR(128) NOT NULL` |
| `version` | `VARCHAR(64) NOT NULL` |
| `spec_sha` | `CHAR(64) NOT NULL` |
| `spec_json` | `JSON NOT NULL` |
| `status` | `VARCHAR(16) NOT NULL` |
| `published_at` | `TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,capability_id,version)`
- `UNIQUE KEY uk_capability_quote_semantic (tenant_id,client_id,capability_id,version,spec_sha)`
- `CONSTRAINT chk_capability_quote_status CHECK (status IN ('ACTIVE','WITHDRAWN'))`

#### `agent_skill_quote_spec_binding`

Agent：技能商品版本与能力语义的绑定，多对多关联。

DDL：[agent-capability-quote-spec-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-capability-quote-spec-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `product_version_id` | `VARCHAR(100) NOT NULL` |
| `capability_id` | `VARCHAR(128) NOT NULL` |
| `capability_version` | `VARCHAR(64) NOT NULL` |
| `semantic_sha` | `CHAR(64) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,product_version_id,capability_id,capability_version)`
- `CONSTRAINT fk_skill_quote_product_version FOREIGN KEY (tenant_id,client_id,product_version_id) REFERENCES agent_skill_product_version (tenant_id,client_id,product_version_id)`
- `CONSTRAINT fk_skill_quote_semantic FOREIGN KEY (tenant_id,client_id,capability_id,capability_version,semantic_sha) REFERENCES agent_capability_quote_spec (tenant_id,client_id,capability_id,version,spec_sha)`

#### `agent_runtime`

Agent：Runtime身份、会话及当前已登记配置；不是任务原始计量证据。

DDL：[schema.sql](../agent/jia-agent-mapper/src/main/resources/db/schema.sql)、[agent-runtime-session-fence-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-runtime-session-fence-v1.sql)、[agent-runtime-prepared-profile-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-runtime-prepared-profile-v1.sql)、[agent-runtime-pricing-profiles-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-runtime-pricing-profiles-v1.sql)、[agent-runtime-cost-profiles-v1.sql](../agent/jia-agent-mapper/src/main/resources/db/agent-runtime-cost-profiles-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID'` |
| `agent_id` | `VARCHAR(100) NOT NULL COMMENT 'Agent唯一标识'` |
| `name` | `VARCHAR(100) NOT NULL COMMENT 'Agent显示名称'` |
| `avatar` | `VARCHAR(500) DEFAULT NULL COMMENT '头像URL'` |
| `persona_name` | `VARCHAR(50) DEFAULT NULL COMMENT '关联人设名称'` |
| `abilities` | `TEXT COMMENT '能力列表(JSON数组)'` |
| `endpoint` | `VARCHAR(500) DEFAULT NULL COMMENT 'Agent回调或WebSocket地址'` |
| `execution_model` | `VARCHAR(200) DEFAULT NULL COMMENT 'Reported default execution model'` |
| `token_hash` | `VARCHAR(200) DEFAULT NULL COMMENT 'Agent token摘要'` |
| `status` | `VARCHAR(20) NOT NULL DEFAULT 'offline' COMMENT 'online/busy/offline/error'` |
| `current_task_id` | `VARCHAR(100) DEFAULT NULL COMMENT '当前任务ID'` |
| `current_task_title` | `VARCHAR(200) DEFAULT NULL COMMENT '当前任务标题'` |
| `last_seen_at` | `BIGINT DEFAULT NULL COMMENT '最后心跳时间'` |
| `error_message` | `VARCHAR(1000) DEFAULT NULL COMMENT '错误信息'` |
| `create_time` | `BIGINT DEFAULT NULL COMMENT '创建时间'` |
| `update_time` | `BIGINT DEFAULT NULL COMMENT '更新时间'` |
| `tenant_id` | `VARCHAR(50) DEFAULT '0' COMMENT '租户ID'` |
| `client_id` | `VARCHAR(50) DEFAULT NULL COMMENT '客户端ID'` |
| `owner_jiacn` | `VARCHAR(50) DEFAULT NULL COMMENT 'Bound user Jia account'` |
| `persona_code` | `VARCHAR(50) DEFAULT NULL COMMENT 'Bound persona code'` |
| `binding_id` | `BIGINT DEFAULT NULL COMMENT 'Persona binding ID'` |
| `runtime_installation_id` | `VARCHAR(100) NULL` |
| `runtime_host_id` | `VARCHAR(100) NULL` |
| `runtime_instance_id` | `VARCHAR(100) NULL` |
| `runtime_session_generation` | `BIGINT NULL` |
| `prepared_session_generation` | `BIGINT NULL` |
| `prepared_profile_sequence` | `BIGINT NULL` |
| `prepared_profile_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `pricing_installation_id` | `VARCHAR(100) NULL` |
| `pricing_binding_id` | `BIGINT NULL` |
| `pricing_generation` | `BIGINT NULL` |
| `pricing_sequence` | `BIGINT NULL` |
| `pricing_config_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `pricing_profiles_json` | `MEDIUMTEXT NULL` |
| `pricing_observed_at` | `TIMESTAMP(3) NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_agent_runtime_agent_id (agent_id)`
- `KEY idx_agent_runtime_status (status)`
- `KEY idx_agent_runtime_persona_name (persona_name)`
- `KEY idx_agent_runtime_last_seen_at (last_seen_at)`
- `KEY idx_agent_runtime_owner (client_id, owner_jiacn)`
- `KEY idx_agent_runtime_persona_code (persona_code)`

### 路由与价本（6张）

#### `economy_cost_route_revision`

Economy：不可变资源到计价路由的修订；原引用仍可解释。

DDL：[economy-cost-route-binding.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-cost-route-binding.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `reference_sha` | `CHAR(64) NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `reference_json` | `JSON NOT NULL` |
| `route_json` | `JSON NULL` |
| `binding_sha` | `CHAR(64) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,reference_sha,revision)`
- `CONSTRAINT ck_cost_route_revision_positive CHECK(revision>0)`

#### `economy_cost_route_head`

Economy：每个资源当前生效路由修订/CAS位置。

DDL：[economy-cost-route-binding.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-cost-route-binding.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `reference_sha` | `CHAR(64) NOT NULL` |
| `revision` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,reference_sha)`
- `CONSTRAINT fk_cost_route_head_revision FOREIGN KEY(tenant_id,client_id,reference_sha,revision) REFERENCES economy_cost_route_revision(tenant_id,client_id,reference_sha,revision)`

#### `economy_model_price`

Economy：模型价目版本原件。

DDL：[economy-price-catalog.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-price-catalog.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `channel` | `VARCHAR(100) NOT NULL` |
| `model` | `VARCHAR(200) NOT NULL` |
| `tier` | `VARCHAR(100) NOT NULL` |
| `price_version` | `VARCHAR(100) NOT NULL` |
| `price_data_json` | `LONGTEXT NOT NULL` |
| `created_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,channel,model,tier,price_version)`

#### `economy_model_price_current`

Economy：模型价格当前版本指针。

DDL：[economy-price-catalog.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-price-catalog.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `channel` | `VARCHAR(100) NOT NULL` |
| `model` | `VARCHAR(200) NOT NULL` |
| `tier` | `VARCHAR(100) NOT NULL` |
| `price_version` | `VARCHAR(100) NOT NULL` |
| `updated_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,channel,model,tier)`
- `CONSTRAINT fk_model_price_current_version FOREIGN KEY(tenant_id,client_id,channel,model,tier,price_version) REFERENCES economy_model_price(tenant_id,client_id,channel,model,tier,price_version)`

#### `economy_tool_price`

Economy：工具价目版本原件。

DDL：[economy-price-catalog.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-price-catalog.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `channel` | `VARCHAR(100) NOT NULL` |
| `tool` | `VARCHAR(100) NOT NULL` |
| `unit` | `VARCHAR(100) NOT NULL` |
| `price_version` | `VARCHAR(100) NOT NULL` |
| `price_data_json` | `LONGTEXT NOT NULL` |
| `created_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,channel,tool,unit,price_version)`

#### `economy_tool_price_current`

Economy：工具价格当前版本指针。

DDL：[economy-price-catalog.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-price-catalog.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `channel` | `VARCHAR(100) NOT NULL` |
| `tool` | `VARCHAR(100) NOT NULL` |
| `unit` | `VARCHAR(100) NOT NULL` |
| `price_version` | `VARCHAR(100) NOT NULL` |
| `updated_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,channel,tool,unit)`
- `CONSTRAINT fk_tool_price_current_version FOREIGN KEY(tenant_id,client_id,channel,tool,unit,price_version) REFERENCES economy_tool_price(tenant_id,client_id,channel,tool,unit,price_version)`

### 用户报价（2张）

#### `economy_task_quote_batch`

Economy：一次候选报价请求的输入与幂等批次。

DDL：[economy-task-quote-batch-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-quote-batch-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `payer_user_id` | `VARCHAR(100) NOT NULL` |
| `key_sha256` | `CHAR(64) NOT NULL` |
| `input_sha256` | `CHAR(64) NOT NULL` |
| `response_json` | `LONGTEXT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,payer_user_id,key_sha256)`

#### `economy_task_quote`

Economy：候选固定金额与不可变报价依据；不是实际成本。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `quote_id` | `VARCHAR(100) NOT NULL` |
| `binding_sha256` | `VARCHAR(64) NOT NULL` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `payer_user_id` | `VARCHAR(100) NOT NULL` |
| `amount_wen` | `BIGINT NOT NULL` |
| `snapshot_json` | `LONGTEXT NOT NULL` |
| `created_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_task_quote_id (tenant_id, client_id, quote_id)`
- `UNIQUE KEY uk_economy_task_quote_binding (tenant_id, client_id, owner_jiacn, task_id, binding_sha256)`

### 实际用量及成本（7张）

#### `economy_usage_capture`

Economy：一次执行/run采集状态及完整性投影。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `execution_id` | `VARCHAR(100) NOT NULL` |
| `run_id` | `VARCHAR(100) NOT NULL` |
| `capture_id` | `CHAR(64) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `agent_id` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) DEFAULT NULL` |
| `input_revision` | `BIGINT NOT NULL DEFAULT 0` |
| `projection_revision` | `BIGINT DEFAULT NULL` |
| `coverage_state` | `VARCHAR(24) NOT NULL DEFAULT 'WAITING_EVIDENCE'` |
| `conflict_reason` | `VARCHAR(100) DEFAULT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_capture_binding (tenant_id,client_id,execution_id,run_id,capture_id)`
- `KEY ix_capture_task (tenant_id,client_id,owner_jiacn,task_id)`

#### `economy_usage_capture_record`

Economy：逐响应采集原件及修订。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `capture_pk` | `BIGINT NOT NULL` |
| `record_id` | `CHAR(64) NOT NULL` |
| `revision_key` | `CHAR(64) NOT NULL` |
| `source_revision` | `LONGTEXT NOT NULL` |
| `kind` | `VARCHAR(24) NOT NULL` |
| `evidence_sha256` | `CHAR(64) NOT NULL` |
| `previous_evidence_sha256` | `CHAR(64) DEFAULT NULL` |
| `binding_sha256` | `CHAR(64) NOT NULL` |
| `evidence_json` | `LONGTEXT NOT NULL` |
| `is_associated_head` | `TINYINT NOT NULL DEFAULT 0` |
| `ledger_attempt_id` | `CHAR(64) DEFAULT NULL` |
| `applying_receipt` | `VARCHAR(100) DEFAULT NULL` |
| `association_state` | `VARCHAR(24) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (capture_pk,record_id,revision_key)`
- `KEY ix_capture_record_head (capture_pk,record_id,is_associated_head)`
- `KEY ix_capture_association (association_state,capture_pk)`
- `CONSTRAINT fk_usage_capture_record FOREIGN KEY (capture_pk) REFERENCES economy_usage_capture(id)`

#### `economy_usage_response_origin`

Economy：响应归属去重，防跨capture重复归属。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `source_attempt_id` | `CHAR(64) NOT NULL` |
| `capture_pk` | `BIGINT NOT NULL` |
| `record_id` | `CHAR(64) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,source_attempt_id)`
- `CONSTRAINT fk_usage_response_origin FOREIGN KEY (capture_pk) REFERENCES economy_usage_capture(id)`

#### `economy_usage_capture_receipt`

Economy：接收/处理/ACK回执及幂等；不是重复费用明细。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `capture_pk` | `BIGINT NOT NULL` |
| `receipt_id` | `VARCHAR(100) NOT NULL` |
| `record_id` | `CHAR(64) NOT NULL` |
| `revision_key` | `CHAR(64) NOT NULL` |
| `request_id` | `LONGTEXT NOT NULL` |
| `request_sha256` | `CHAR(64) NOT NULL` |
| `expected_revision` | `LONGTEXT DEFAULT NULL` |
| `processing_state` | `VARCHAR(24) NOT NULL` |
| `ack_json` | `LONGTEXT DEFAULT NULL` |

主键/索引/外键：

- `PRIMARY KEY (capture_pk,receipt_id)`
- `KEY ix_capture_pending_receipt (processing_state,capture_pk,receipt_id)`
- `CONSTRAINT fk_usage_capture_receipt_record FOREIGN KEY (capture_pk,record_id,revision_key) REFERENCES economy_usage_capture_record(capture_pk,record_id,revision_key)`

#### `economy_usage_attempt`

Economy：实际调用成本归属、当前核算状态。

DDL：[economy-usage-cost.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-cost.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `attempt_id` | `CHAR(64) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) DEFAULT NULL` |
| `task_id` | `VARCHAR(100) DEFAULT NULL` |
| `source` | `VARCHAR(100) NOT NULL` |
| `source_attempt_id` | `LONGTEXT NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `status` | `VARCHAR(24) DEFAULT NULL` |
| `cost_yuan` | `DECIMAL(30,6) DEFAULT NULL` |
| `created_at` | `BIGINT NOT NULL` |
| `updated_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id, client_id, attempt_id)`
- `KEY ix_usage_attempt_task (tenant_id, client_id, owner_jiacn, task_id)`

#### `economy_usage_revision`

Economy：调用成本核算修订；模型/工具价格版本固定。

DDL：[economy-usage-cost.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-cost.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `attempt_id` | `CHAR(64) NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `receipt_key` | `CHAR(64) NOT NULL` |
| `receipt_id` | `LONGTEXT NOT NULL` |
| `request_sha256` | `CHAR(64) NOT NULL` |
| `raw_usage_json` | `LONGTEXT NOT NULL` |
| `normalized_usage_json` | `LONGTEXT DEFAULT NULL` |
| `price_snapshot_json` | `LONGTEXT DEFAULT NULL` |
| `status` | `VARCHAR(24) NOT NULL` |
| `cost_yuan` | `DECIMAL(30,6) DEFAULT NULL` |
| `observed_at` | `BIGINT NOT NULL` |
| `recorded_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id, client_id, attempt_id, revision)`
- `UNIQUE KEY uk_usage_revision_receipt (tenant_id, client_id, attempt_id, receipt_key)`
- `CONSTRAINT fk_usage_revision_attempt FOREIGN KEY (tenant_id, client_id, attempt_id) REFERENCES economy_usage_attempt(tenant_id, client_id, attempt_id)`

#### `economy_task_cost`

Economy：事项实际成本汇总，不能替代用户报价或资金账。

DDL：[economy-usage-cost.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-cost.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `attempts` | `BIGINT NOT NULL` |
| `pending_usage` | `BIGINT NOT NULL` |
| `pending_price` | `BIGINT NOT NULL` |
| `cost_yuan` | `DECIMAL(30,6) NOT NULL` |
| `updated_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id, client_id, owner_jiacn, task_id)`

### 整单执行集合及样本（7张）

#### `agent_task_execution_set`

Agent：任务应有执行集合的权威版本、数量、闭合事实。

DDL：[agent-task-execution-members-v1.sql](../agent/jia-agent-service/src/main/resources/db/agent-task-execution-members-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(50) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `membership_revision` | `BIGINT NOT NULL` |
| `execution_count` | `BIGINT NOT NULL` |
| `execution_set_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `terminal_state` | `VARCHAR(16) NULL` |
| `terminal_fact_id` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `terminal_revision` | `BIGINT NULL` |
| `closed_at` | `BIGINT NULL` |
| `delivery_state` | `VARCHAR(16) NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id)`
- `KEY idx_task_execution_set_pending (tenant_id,delivery_state,terminal_fact_id,client_id)`
- `KEY idx_client_execution_set_pending (tenant_id,client_id,delivery_state,terminal_fact_id)`

#### `agent_task_execution_member`

Agent：执行集合成员，包括未计量/返工执行，不按收到用量反推。

DDL：[agent-task-execution-members-v1.sql](../agent/jia-agent-service/src/main/resources/db/agent-task-execution-members-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `membership_revision` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(50) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `execution_id` | `VARCHAR(100) NOT NULL` |
| `run_id` | `VARCHAR(100) NOT NULL` |
| `admission_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `capture_id` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |

主键/索引/外键：

- `PRIMARY KEY (membership_revision)`
- `UNIQUE KEY uk_task_exec_member (tenant_id,client_id,owner_jiacn,task_id,execution_id,run_id)`
- `KEY idx_task_member_page (tenant_id,client_id,owner_jiacn,task_id,membership_revision)`

#### `economy_task_membership_receipt`

Economy：接收Agent闭合事实的进度与核对结果。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `fact_id` | `CHAR(64) NOT NULL` |
| `outcome` | `VARCHAR(16) NOT NULL` |
| `terminal_revision` | `BIGINT NOT NULL` |
| `closed_at` | `BIGINT NOT NULL` |
| `membership_revision` | `BIGINT NOT NULL` |
| `member_count` | `BIGINT NOT NULL` |
| `set_digest` | `CHAR(64) NOT NULL` |
| `received_revision` | `BIGINT NOT NULL` |
| `received_count` | `BIGINT NOT NULL` |
| `received_digest` | `CHAR(64) NOT NULL` |
| `membership_verified` | `BOOLEAN NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id)`
- `UNIQUE KEY uk_membership_fact (tenant_id,client_id,fact_id)`

#### `economy_task_membership_received_run`

Economy：分批已收成员，用于对照权威数量/摘要，不重新定义应有集合。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `fact_id` | `CHAR(64) NOT NULL` |
| `membership_revision` | `BIGINT NOT NULL` |
| `execution_id` | `VARCHAR(100) NOT NULL` |
| `run_id` | `VARCHAR(100) NOT NULL` |
| `capture_id` | `CHAR(64) NULL` |
| `admission_sha256` | `CHAR(64) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,fact_id,membership_revision)`
- `UNIQUE KEY uk_membership_received_run (tenant_id,client_id,fact_id,execution_id,run_id)`
- `CONSTRAINT fk_task_membership_receipt FOREIGN KEY (tenant_id,client_id,fact_id) REFERENCES economy_task_membership_receipt(tenant_id,client_id,fact_id)`

#### `economy_task_cost_sample`

Economy：事项样本身份、生命周期及当前证据/投影修订。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)、[economy-task-scope-sample-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-scope-sample-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `sample_id` | `CHAR(64) NOT NULL` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `quote_id` | `VARCHAR(100) DEFAULT NULL` |
| `benchmark_case_id` | `VARCHAR(100) DEFAULT NULL` |
| `sample_definition_version` | `VARCHAR(64) NOT NULL` |
| `initial_requirement_sha256` | `CHAR(64) NOT NULL` |
| `initial_input_snapshot_sha256` | `CHAR(64) NOT NULL` |
| `initial_feature_sha256` | `CHAR(64) NOT NULL` |
| `lifecycle_state` | `VARCHAR(24) NOT NULL` |
| `evidence_revision` | `BIGINT NOT NULL` |
| `projection_revision` | `BIGINT DEFAULT NULL` |
| `sample_state` | `VARCHAR(24) NOT NULL` |
| `projection_pending` | `TINYINT GENERATED ALWAYS AS (benchmark_case_id IS NULL AND sample_definition_version='TASK_LIFECYCLE_V1' AND (projection_revision IS NULL OR projection_revision<>evidence_revision))` |
| `history_group_sha256` | `CHAR(64) DEFAULT NULL` |
| `scope_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scope_shape_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scoped_group_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `scoped_policy_sha256` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |

主键/索引/外键：

- `KEY ix_sample_pending (tenant_id,projection_pending,sample_id)`
- `KEY ix_sample_client_pending (tenant_id,client_id,projection_pending,sample_id)`
- `KEY ix_sample_history (tenant_id,client_id,owner_jiacn,history_group_sha256,sample_state,sample_id)`
- `PRIMARY KEY (sample_id)`
- `UNIQUE KEY uk_sample_quote (tenant_id,client_id,owner_jiacn,task_id,quote_id,sample_definition_version)`
- `UNIQUE KEY uk_sample_benchmark (tenant_id,client_id,owner_jiacn,task_id,benchmark_case_id,sample_definition_version)`

#### `economy_task_cost_sample_member`

Economy：该样本实际纳入核对的执行/run关联；不是新派发来源。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `sample_id` | `CHAR(64) NOT NULL` |
| `execution_id` | `VARCHAR(100) NOT NULL` |
| `run_id` | `VARCHAR(100) NOT NULL` |
| `capture_id` | `CHAR(64) DEFAULT NULL` |

主键/索引/外键：

- `PRIMARY KEY (sample_id,execution_id,run_id)`
- `KEY ix_sample_capture (capture_id,sample_id)`
- `CONSTRAINT fk_sample_member FOREIGN KEY (sample_id) REFERENCES economy_task_cost_sample(sample_id)`

#### `economy_task_cost_sample_revision`

Economy：不可变整单核算修订与实际operation引用。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `sample_id` | `CHAR(64) NOT NULL` |
| `sample_revision` | `BIGINT NOT NULL` |
| `terminal_fact_id` | `CHAR(64) DEFAULT NULL` |
| `sample_state` | `VARCHAR(24) NOT NULL` |
| `reason_code` | `VARCHAR(48) NOT NULL` |
| `member_count` | `BIGINT NOT NULL` |
| `operation_refs` | `LONGTEXT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(sample_id,sample_revision)`
- `CONSTRAINT fk_cost_sample_revision FOREIGN KEY(sample_id) REFERENCES economy_task_cost_sample(sample_id)`

### 基准原件与复核（4张）

#### `economy_task_benchmark_case`

Economy：运营基准任务事前授权原件，不是一般用户历史。

DDL：[economy-task-benchmark-case-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-benchmark-case-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `benchmark_case_id` | `VARCHAR(100) NOT NULL` |
| `manifest_json` | `LONGTEXT NOT NULL` |
| `manifest_sha` | `CHAR(64) NOT NULL` |
| `recorded_at` | `TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)` |
| `retired` | `BOOLEAN NOT NULL DEFAULT FALSE` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,benchmark_case_id)`
- `UNIQUE KEY uk_benchmark_task(tenant_id,client_id,owner_jiacn,task_id)`

#### `economy_task_benchmark_closure`

Economy：基准成员核对进度；不代表交付验收通过。

DDL：[economy-task-benchmark-closure-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-benchmark-closure-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `sample_id` | `CHAR(64) NOT NULL` |
| `terminal_fact_id` | `CHAR(64) NOT NULL` |
| `after_revision` | `BIGINT NOT NULL` |
| `attached_count` | `BIGINT NOT NULL` |
| `completed` | `BOOLEAN NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(sample_id)`
- `CONSTRAINT fk_benchmark_closure_sample FOREIGN KEY(sample_id) REFERENCES economy_task_cost_sample(sample_id)`

#### `economy_task_benchmark_review`

Economy：真实评审原件及撤回事实。

DDL：[economy-task-benchmark-review-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-benchmark-review-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `sample_id` | `CHAR(64) NOT NULL` |
| `review_sha` | `CHAR(64) NOT NULL` |
| `review_json` | `LONGTEXT NOT NULL` |
| `withdrawn` | `BOOLEAN NOT NULL DEFAULT FALSE` |

主键/索引/外键：

- `PRIMARY KEY(sample_id,review_sha)`
- `CONSTRAINT fk_benchmark_review_closure FOREIGN KEY(sample_id) REFERENCES economy_task_benchmark_closure(sample_id)`

#### `economy_task_benchmark_sponsorship`

Economy：可选独立赞助支出授权及状态；不伪造零元订单。

DDL：[economy-task-benchmark-sponsorship-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-benchmark-sponsorship-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `authority_json` | `LONGTEXT NOT NULL` |
| `authority_sha` | `CHAR(64) NOT NULL` |
| `state` | `VARCHAR(16) NOT NULL DEFAULT 'APPROVED'` |
| `withdrawn` | `BOOLEAN NOT NULL DEFAULT FALSE` |
| `recorded_at` | `TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)` |
| `updated_at` | `TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id)`
- `UNIQUE KEY uk_benchmark_sponsorship_sha(authority_sha)`

### 共享基准发布（7张）

#### `economy_budget_domain_epoch`

Economy：发布域失效/变更代次，用于并发一致性。

DDL：[economy-group-budget-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-budget-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `book_epoch` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id)`
- `CHECK (book_epoch > 0)`

#### `economy_budget_group_head`

Economy：成本组当前生效基准指针及后台构建状态。

DDL：[economy-group-budget-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-budget-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `group_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `generation` | `BIGINT NOT NULL` |
| `active_revision` | `BIGINT NULL` |
| `status` | `VARCHAR(12) NOT NULL` |
| `tariff_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |
| `book_epoch` | `BIGINT NOT NULL` |
| `attempt` | `INT NOT NULL` |
| `next_at` | `TIMESTAMP(3) NULL` |
| `claim_id` | `CHAR(36) NULL` |
| `lease_until` | `TIMESTAMP(3) NULL` |
| `policy_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `updated_at` | `TIMESTAMP(3) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,group_sha)`
- `KEY due_groups(status,next_at,updated_at)`
- `KEY expired_leases(status,lease_until)`
- `CHECK (generation > 0 AND book_epoch > 0 AND attempt >= 0)`
- `CHECK (status IN ('DIRTY','BUILDING','RETRY','ACTIVE','WAIT_INPUT','RETIRED'))`
- `CHECK ((status='ACTIVE' AND active_revision IS NOT NULL AND active_revision=generation AND tariff_sha IS NOT NULL) OR (status<>'ACTIVE' AND active_revision IS NULL AND tariff_sha IS NULL))`

#### `economy_budget_group_revision`

Economy：不可变发布均价/价本/依据修订。

DDL：[economy-group-budget-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-budget-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `group_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `book_epoch` | `BIGINT NOT NULL` |
| `tariff_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `policy_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `sample_count` | `INT NOT NULL` |
| `sum_cost_yuan` | `DECIMAL(65,30) NOT NULL` |
| `evidence_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `built_at` | `TIMESTAMP(3) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,group_sha,revision)`
- `CHECK (sample_count>0 AND sum_cost_yuan>=0 AND revision>0 AND book_epoch>0)`

#### `economy_budget_group_member`

Economy：获准共享的基准成员与组的关联。

DDL：[economy-group-budget-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-budget-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `group_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `sample_id` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `source_owner` | `VARCHAR(100) NOT NULL` |
| `source_task_id` | `VARCHAR(100) NOT NULL` |
| `evidence_revision` | `BIGINT NOT NULL` |
| `manifest_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `review_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `publish_approval_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `enabled` | `BOOLEAN NOT NULL` |
| `updated_at` | `TIMESTAMP(3) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,group_sha,sample_id)`
- `UNIQUE KEY one_task(tenant_id,client_id,group_sha,source_owner,source_task_id)`
- `KEY sample_groups(tenant_id,client_id,sample_id,group_sha)`

#### `economy_budget_group_build_evidence`

Economy：特定构建的样本/证据修订绑定，支持重核与撤回。

DDL：[economy-group-budget-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-budget-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `group_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `revision` | `BIGINT NOT NULL` |
| `roster_json` | `LONGTEXT NOT NULL` |
| `evidence_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,group_sha,revision)`

#### `economy_budget_publish_approval`

Economy：共享训练与发布用途批准原件，不等于用户确认执行。

DDL：[economy-group-budget-approval-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-budget-approval-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `approval_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `authority_json` | `LONGTEXT NOT NULL` |
| `withdrawn` | `BOOLEAN NOT NULL DEFAULT FALSE` |
| `recorded_at` | `TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)` |

主键/索引/外键：

- `PRIMARY KEY(approval_sha)`

#### `economy_budget_group_study`

Economy：固定输入、独立留出研究的原件与选择。

DDL：[economy-group-study-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-study-v1.sql)、[economy-group-study-scope-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-group-study-scope-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `group_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `approval_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL` |
| `scope_input_sha` | `CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,group_sha)`
- `KEY study_by_approval(approval_sha)`
- `FOREIGN KEY(approval_sha) REFERENCES economy_budget_publish_approval(approval_sha)`
- `ADD UNIQUE KEY study_by_scope_input(tenant_id,client_id,scope_input_sha)`

### 资金结算（6张）

#### `economy_task_charge`

Economy：事项报价确认后预占/结算状态及账务绑定。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `quote_id` | `VARCHAR(100) DEFAULT NULL` |
| `payer_user_id` | `VARCHAR(100) DEFAULT NULL` |
| `amount_wen` | `BIGINT NOT NULL` |
| `state` | `VARCHAR(24) NOT NULL` |
| `reserve_transaction_id` | `VARCHAR(100) DEFAULT NULL` |
| `escrow_version` | `BIGINT DEFAULT NULL` |
| `terminal_transaction_id` | `VARCHAR(100) DEFAULT NULL` |
| `created_at` | `BIGINT NOT NULL` |
| `updated_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_task_charge (tenant_id, client_id, owner_jiacn, task_id)`

#### `economy_account`

Economy：用户/系统资金账户。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `account_id` | `VARCHAR(100) NOT NULL` |
| `owner_type` | `VARCHAR(20) NOT NULL` |
| `owner_id` | `VARCHAR(100) NOT NULL` |
| `purpose` | `VARCHAR(32) NOT NULL` |
| `currency` | `VARCHAR(16) NOT NULL` |
| `balance_wen` | `BIGINT NOT NULL DEFAULT 0` |
| `allow_negative` | `TINYINT NOT NULL DEFAULT 0` |
| `status` | `VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'` |
| `version` | `BIGINT NOT NULL DEFAULT 0` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `create_time` | `BIGINT NOT NULL` |
| `update_time` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_account_id (tenant_id, client_id, account_id)`
- `UNIQUE KEY uk_economy_account_key (tenant_id, client_id, currency, owner_type, owner_id, purpose)`
- `KEY idx_economy_account_owner (tenant_id, client_id, owner_type, owner_id, currency, purpose)`

#### `economy_transaction`

Economy：一次资金业务事务及幂等。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `transaction_id` | `VARCHAR(100) NOT NULL` |
| `principal_type` | `VARCHAR(20) NOT NULL` |
| `principal_id` | `VARCHAR(100) NOT NULL` |
| `idempotency_key` | `VARBINARY(36) NOT NULL` |
| `request_hash` | `BINARY(32) NOT NULL` |
| `business_type` | `VARCHAR(32) NOT NULL` |
| `business_id` | `VARCHAR(100) NOT NULL` |
| `currency` | `VARCHAR(16) NOT NULL` |
| `status` | `VARCHAR(16) NOT NULL DEFAULT 'POSTING'` |
| `entry_count` | `INT NOT NULL DEFAULT 0` |
| `debit_total_wen` | `BIGINT NOT NULL DEFAULT 0` |
| `credit_total_wen` | `BIGINT NOT NULL DEFAULT 0` |
| `posted_at` | `BIGINT DEFAULT NULL` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `create_time` | `BIGINT NOT NULL` |
| `update_time` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_transaction_id (tenant_id, client_id, transaction_id)`
- `UNIQUE KEY uk_economy_transaction_idempotency (tenant_id, client_id, principal_type, principal_id, idempotency_key)`
- `KEY idx_economy_transaction_business (tenant_id, client_id, business_type, business_id, posted_at, id)`

#### `economy_entry`

Economy：资金事务下的账目分录。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `entry_id` | `VARCHAR(140) NOT NULL` |
| `transaction_id` | `VARCHAR(100) NOT NULL` |
| `account_id` | `VARCHAR(100) NOT NULL` |
| `entry_sequence` | `INT NOT NULL` |
| `signed_amount_wen` | `BIGINT NOT NULL` |
| `balance_after_wen` | `BIGINT NOT NULL` |
| `currency` | `VARCHAR(16) NOT NULL` |
| `status` | `VARCHAR(16) NOT NULL DEFAULT 'POSTED'` |
| `posted_at` | `BIGINT NOT NULL` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `create_time` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_entry_id (tenant_id, client_id, entry_id)`
- `UNIQUE KEY uk_economy_entry_sequence (tenant_id, client_id, transaction_id, entry_sequence)`
- `KEY idx_economy_entry_account (tenant_id, client_id, account_id, posted_at, id)`
- `KEY idx_economy_entry_transaction (tenant_id, client_id, transaction_id, id)`

#### `economy_escrow`

Economy：资金托管/预占及终态。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `escrow_id` | `VARCHAR(100) NOT NULL` |
| `business_type` | `VARCHAR(32) NOT NULL` |
| `business_id` | `VARCHAR(100) NOT NULL` |
| `payer_account_id` | `VARCHAR(100) NOT NULL` |
| `escrow_account_id` | `VARCHAR(100) NOT NULL` |
| `currency` | `VARCHAR(16) NOT NULL` |
| `gross_wen` | `BIGINT NOT NULL` |
| `captured_wen` | `BIGINT NOT NULL DEFAULT 0` |
| `refunded_wen` | `BIGINT NOT NULL DEFAULT 0` |
| `status` | `VARCHAR(24) NOT NULL DEFAULT 'ACTIVE'` |
| `version` | `BIGINT NOT NULL DEFAULT 1` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `create_time` | `BIGINT NOT NULL` |
| `update_time` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_escrow_id (tenant_id, client_id, escrow_id)`
- `UNIQUE KEY uk_economy_escrow_business (tenant_id, client_id, business_type, business_id)`
- `UNIQUE KEY uk_economy_escrow_account (tenant_id, client_id, escrow_account_id)`
- `KEY idx_economy_escrow_payer (tenant_id, client_id, payer_account_id, status, id)`

#### `economy_escrow_funding_lot`

Economy：托管资金来源批次，支持按来源释放/结算。

DDL：[economy-v0-foundation.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-v0-foundation.sql)。

| 字段 | 类型与约束 |
|---|---|
| `id` | `BIGINT NOT NULL AUTO_INCREMENT` |
| `escrow_id` | `VARCHAR(100) NOT NULL` |
| `funding_sequence` | `INT NOT NULL` |
| `reserve_transaction_id` | `VARCHAR(100) NOT NULL` |
| `payer_account_id` | `VARCHAR(100) NOT NULL` |
| `amount_wen` | `BIGINT NOT NULL` |
| `escrow_gross_after_wen` | `BIGINT NOT NULL` |
| `escrow_version_after` | `BIGINT NOT NULL` |
| `currency` | `VARCHAR(16) NOT NULL` |
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `created_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (id)`
- `UNIQUE KEY uk_economy_funding_sequence (tenant_id, client_id, escrow_id, funding_sequence)`
- `UNIQUE KEY uk_economy_funding_transaction (tenant_id, client_id, reserve_transaction_id)`
- `KEY idx_economy_funding_escrow (tenant_id, client_id, escrow_id, id)`

### 仍有真实消费者的兼容存储（3张）

#### `economy_task_quote_preparation`

仍保留：旧压缩报价引用的不可变原件；在旧报价逐字节展开及消费者切换前不能删。

DDL：[economy-task-quote-preparation-v1.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-task-quote-preparation-v1.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `owner_jiacn` | `VARCHAR(100) NOT NULL` |
| `task_id` | `VARCHAR(100) NOT NULL` |
| `payer_user_id` | `VARCHAR(100) NOT NULL` |
| `recommendation_id` | `VARCHAR(100) NOT NULL` |
| `preparation_sha` | `CHAR(64) NOT NULL` |
| `preparation_json` | `LONGTEXT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,payer_user_id,recommendation_id,preparation_sha)`

#### `economy_usage_capture_dispatch_group`

仍保留：已投影的实际执行配置身份；ConfirmedSampleEvidenceReader仍通过它核对成员配置。

DDL：[economy-usage-capture.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-usage-capture.sql)。

| 字段 | 类型与约束 |
|---|---|
| `capture_pk` | `BIGINT NOT NULL` |
| `projection_revision` | `BIGINT NOT NULL` |
| `group_version` | `VARCHAR(64) NOT NULL` |
| `execution_config_sha256` | `CHAR(64) NOT NULL` |
| `route_sha256` | `CHAR(64) NOT NULL` |
| `tool_config_sha256` | `CHAR(64) NOT NULL` |
| `capture_policy_version` | `VARCHAR(100) NOT NULL` |
| `plan_evidence_sha256` | `CHAR(64) NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(capture_pk)`
- `CONSTRAINT fk_dispatch_group_capture FOREIGN KEY(capture_pk) REFERENCES economy_usage_capture(id)`

#### `economy_task_model_tariff`

仍保留：TaskBillingService.quote旧工作量报价仍调用DatabaseTaskPricingService.prepare；没有退役这条公共服务前不能删。

DDL：[economy-price-catalog.sql](../economy/jia-economy-mapper/src/main/resources/db/economy-price-catalog.sql)。

| 字段 | 类型与约束 |
|---|---|
| `tenant_id` | `VARCHAR(50) NOT NULL` |
| `client_id` | `VARCHAR(50) NOT NULL` |
| `model` | `VARCHAR(200) NOT NULL` |
| `channel` | `VARCHAR(100) NOT NULL` |
| `tier` | `VARCHAR(100) NOT NULL` |
| `tools_json` | `LONGTEXT NOT NULL` |
| `updated_at` | `BIGINT NOT NULL` |

主键/索引/外键：

- `PRIMARY KEY(tenant_id,client_id,model)`

