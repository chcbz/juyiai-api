# 待承办事项当前需求编辑（2026-11-04）

公共接口遵循 `docs/interface-standard.md`（现行1.4，公共protocolVersion=1；旧1.2核对仅属2026-11-04历史）。本功能不授予承办/资金/执行权限。

## 当前态、业务快照、审计分离
- 每事项一条 `agent_task_current_requirement`，标题、描述原地更新；资料沿用固定版本link。`revision`为并发/输入标识，不表示每次新增历史记录。详情/推荐/current读取当前表，不扫描历史。
- 普通编辑不调用reconfirm、不追加完整快照。仅真实内容或资料集合变化更新当前revision及taskVersion；同值保存保持两版本，不更新摘要或资料，不重新推荐。
- 创建保留一条CREATE业务快照，服务现有原子创建回执；承办授权事务将当前revision冻结到原快照表，与grant输入固定资料同事务，重试不重复。执行精确revision读取、已有快照与摘要不改写。显式历史owner reconfirm恢复路径保留，不是普通编辑入口。
- 审计系统不是本次交付内容；业务读取/保存/推荐不依赖审计。新增最小编辑操作表仅保存key、请求/结果摘要及结果版本，不保存全文历史，用于幂等与丢失响应核对。

## HTTP（保持现有路由，不为命名单独扩建接口）
- GET `/agent/tasks/{taskId}/requirements/edit`：owner读取当前可编辑需求，返回 `taskId,taskVersion,requirementRevision,title,description,attachments:[{fileId,version}]`。
- PUT 同路由：Q.data为 `expectedTaskVersion,expectedRequirementRevision,title,description,attachments`，`Idempotency-Key`必填（1–80位字母数字下划线连字符，非CREATE）；返回相同View。
- 两个版本为Long十进制字符串；资料版本正int number。沿用标题200、描述20000、资料32/fileId100输入限制，不新增性能阈值。
- 有变化保存两版本各+1；无变化返回原版本。Web收到权威回执后有变化才清空旧承办选择并调用原recommend，失败不回滚保存。
- GET携带原`Idempotency-Key`只核对该已提交操作：不存在404；当前状态/版本/资料已变409；不能用文本相同推断另一个操作成功。查询无写入，不重放。PUT同key同输入只恢复仍匹配当前事实的结果，同key异参或后续变更409，不覆盖新事实。此接口未提供历史操作详情展示。

## 2026-11-14 纯资料需求编辑兼容
- 标题仍为非空字符串；description提交字符串，可为空/空白，但空描述必须保留至少一份固定版本资料。不能因纯资料创建的空描述拒绝标题/资料编辑；描述与资料同时为空拒绝400，避免保存没有实际需求内容的事项。null描述不新增支持，历史读取可为空，Web编辑按空字符串提交。
- Web同一条件用于提交前提示；API业务服务是最终规则责任层。保留资料版本/ACL、Owner、并发、资金状态、原子性、幂等和摘要规则；不改DTO字段或Runtime授权。追加/移除部分资料不要求编造描述；清空最后一份资料前须提供描述。
- 回归：RequirementEditService真实事务覆盖空描述改资料/幂等、拒绝空输入；Controller覆盖空字符串传输；Web编辑器同样覆盖。线上需用自有纯资料事项实际加/移除资料，源码测试通过不等于业务验收。

## 2026-11-29 显式交付范围确认（沿原保存事务，非自动澄清）

- PUT原data增加可选`scopeConfirmation`：`{schemaVersion:"CONFIRMED_SCOPE_V1",workItems:[{itemId,capabilityId,capabilityVersion,parameters,deliverables,inputRefs,dependsOn}],acceptanceText}`。它是用户明确提交的业务内容，不是已授权/已确认的布尔标志。省略表示普通编辑，显式null拒绝；不接受调用方的时间戳、摘要、价格、基准或身份字段。字段结构严格，Scalar为`{type,unit,value}`且value为字符串；数字/布尔不隐式强转。范围由原发布规格复核必填、单位、数值与类型，不从正文、关键字或模型猜值。
- GET/PUT View增加可空`confirmedScope`，仅返回已保存的上述业务Payload；taskVersion/requirementRevision保持规范十进制字符串。没有确认范围的旧记录返回null，不回填；客户端可以忽略此新增字段，但不能将提交范围的成功响应缺字段当作确认成功。
- 新确认先沿原owner/task根锁验证版本/未指派/未资金化，再修改固定版本资料，随后调用原`confirmScope`。确认身份另由真实JWT与请求上下文核对；目录摘要、确认时间、需求摘要均由后端产生。规格及引用失败使资料变更一并回滚。snapshot/current/任务版本、短摘要及原操作回执属于一个事务；版本只增加一次，不先做普通updateCurrent再确认导致两次增加。
- 无变化且范围相同不追加快照或加版本；省略范围的无变化保存保留原确认。正文/资料实际改变且未重新提交范围时撤销当前确认，历史原件不改。显式确认只追加必要业务快照，不增加历史表/审计表。
- 原操作摘要仍兼容无范围的`MATTER_EDIT_V1`；带范围使用`MATTER_EDIT_SCOPE_V1`，摘要覆盖全部规范业务范围。业务意图摘要不代替服务端scope摘要；结果摘要绑定实际保存范围。同key异范围409，GET原key仍需当前版本/资料/范围一致；不得凭文字相同认定范围已经保存。该编辑入口在已资金化/指派后仍拒绝写和恢复读取，不扩展资金权限。
- 规格字段错误400；不存在/已撤回规格409；存储/规格损坏503，不能降成1文或成功。确认本身不报价、不预占、不派发，也不自动把任务批准为共享基准。
- 回归入口：`AgentTaskRequirementEditControllerTest`、`ConfirmedScopeMySqlTest`的actualEditHttp/scopedEdit用例、原RequirementEditService及ConfirmedScope事务测试。MySQL验证含真实控制器/确认存储/发布规格，资料link和短摘要端口是明确隔离夹具，不声称生产上传/真实供应商成本已经验收。页面结构化输入生产者及真实基准另行交付。

## 责任及必要校验
API根锁统一owner/待承办权限、并发与事务；普通open且无指派/开工/funding事实才可编辑。资料ACL及固定版本由link服务执行；更新短摘要不调用会重建计划条目的TaskService.update。保留输入Unicode/摘要完整性。请求错误400、非owner404、不可编辑/冲突409、存储故障503；no-store。

## 数据切换
先按固定候选执行受控备份及停写迁移：新建current/edit-operation两表（无CHECK），从既有完整快照的最高revision精确复制当前输入及原摘要；不从TaskPlan补全文，不覆盖已有current，不修改历史。资源见mapper `db/agent-task-current-requirement-v1.sql`、`agent-task-requirement-edit-operation-v1.sql`、`agent-task-current-requirement-backfill-v1.sql`。正常应用启动不执行DDL/回填。新旧API不可同时写；回退旧API前须把未冻结current按原摘要补成业务兼容快照，不能直接回退后读取陈旧历史。

回归：CurrentRequirementTransaction、RequirementEditService/Controller、SnapshotService、ExecutionGrant、CreationOperation及推荐消费者；新表迁移尚须真实MySQL及生产独立验证。源码/Flow/安装状态以根handoff为准。

## 2026-11-30 同一路由的已发布范围选项

GET原路由可带`includeScopeOptions=true`，仍先验证当前owner/未承办/未资金化，并在同一task根锁内读取当前需求与同tenant/client已批准版本绑定的ACTIVE规格。View的`scopeOptions`为数组，元素为`{capabilityId,capabilityVersion,fields}`；fields原样投影声明的`parameters.*`/`deliverables.*`及type/unit/required/min/max/values/maxLength，不返回成本分桶、价格、样本或设备配置。无有效声明返回空数组，不按Agent名称补造；普通GET/PUT和携带原Idempotency-Key的恢复查询不额外发现，scopeOptions为null。选项只是业务表单来源，不代表已安装、可执行或已有价格依据。

选项读取复核语义摘要与行身份，损坏503；撤回、不批准、不同client不列出。保存仍独立锁读发布规格及固定资料，读取成功不替代提交时校验。前端在原需求编辑弹层按声明构造多工作项、资料/前项引用、验收要求，并由用户明确勾选确认后才传scopeConfirmation；不默认确认、不从正文推断数量或能力。字段显示沿声明标识/单位，不使用猜测的业务名称映射。新旧客户端忽略无关新增字段；缺少scopeOptions的旧服务不显示伪造选项。

共同报文`agent/jia-agent-service/src/test/resources/contracts/matter-requirement-scope-v1.json`与Web `tests/fixtures/matter-requirement-scope-v1.json`逐字一致；Controller与真实Vue编辑器均消费。增加`ConfirmedScopeMySqlTest.actualEditDiscoveryUsesPublishedDomainSpecificationsAndDoesNotGrantExecution`；费用算法和完整真成本的验收仍需另外取得，不把该夹具当生产基准。
