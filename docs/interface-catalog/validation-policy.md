# 校验必要性与兼容规格（2026-10-24）

## 现行适用边界（2026-11-07）

本政策的风险/条件/失败域/回归要求继续有效。业务tenant由环境配置及公共持久化隔离承担，不层层透传重验；资金、身份和幂等保护不删。旧表中2026-10-24保留CHECK、旧runner、Provider专用通道及Flow-only描述只证明当时裁定，同范围分别由根2026-11-02数据库规则、RB-1原生执行和2026-11-06本地规则替代；既有历史表达式和测试记录不重标。具体开发仍按[统一约束](../../../specs/architecture-convergence/development-principles.md)。

本规格属于统一接口规范v1.4，适用于CYF API/Web/Runtime及本项目发布工具。不是新校验器、框架或审批阶段，也不代表所有存量校验已经逐条核实。

## 1. 判定规则

用户要求：未写清必要性的校验，不得默认认定必要。已有代码、旧测试和“安全起见”都不是充分依据。每项保留的业务拒绝至少说明：保护的具体事实、输入/条件、失败范围和行为、实现及回归入口。没有依据的性能数字、字段数量、应用版本一致性或重复检查应移除；尚未完成核实的项明确记为待核实，不能借补一句“安全检查”转成已批准。

同一事实只在实际信任/事务边界核验，不在同一个可信调用链机械重复。客户端可做用户提示，服务端授权和事务校验不能因前端已检查而移除。已缓存不可变制品可复用其验证结果，但不能跨内容、主体、版本或会话复用。

## 2. 本轮取消的限制（明确实现范围）

| 范围/代码入口 | 删除什么 | 保留及输出行为 |
| --- | --- | --- |
| HTTP Q/R：API `ApiJsonInput`/`JsonRequest`；Web `apiEnvelope.js`；Runtime engine/host `api-envelope.mjs` | 外层多一个字段即拒绝 | 仍必须有现行必需字段/类型、支持的语义版本、请求关联；扩展元数据忽略，不作为身份/授权；API保留原data字节；嵌套业务写DTO仍按其合同 |
| 异步M：API `ProtocolMessage.decode`，Web/engine/host `message-envelope` | 外层字段总数精确相等 | 已知事件/回复字段投影；扩展type/channel不能替代messageType，不下传为权限；回复三字段必须完整 |
| Web `hallAssigneeCandidates` | 候选/分页多字段导致无法点将 | 只输出已知展示字段；保留Agent ID、必需字段、去重、游标前进/尾项关联 |
| Web `hallSkillCapabilities`/`useHallAgentProfileCapabilities` | 目录/技能/费用说明多字段导致隐藏技能 | 仅投影已知字段；Agent绑定、就绪状态、费用类型不放宽；未知费用不是免费，目录不是执行授权 |
| Web `commandObservabilityPolicy`/`economyPreviewCapability` | 能力只读响应多字段导致整页不可用 | 保留明确可用/只读/身份范围；新增字段不授予写操作；不改变更深层资金操作合同 |
| Web `silverAmount.isSilverMoney` | Money展示多元数据就拒绝 | 只读取amountMinor/currency；Long精度、非负、币种保留；amountMicro不是amountMinor的替代字段 |
| Runtime `skill-conversation`及native/controlled-image/v3、`pollWorkspaceFileCommands` | 服务端已返回批次超过16条或多分页元数据就拒绝 | 仍检查items为数组、逐命令验证、租约/去重/主体隔离；服务端分页策略不变，不取消文件体积或Provider输入合同 |
| Runtime `skill-conversation`租约/副作用ACK/提交ACK | 多个无害回执字段即判未确认 | 保留executionId/token/version/expiry及结果摘要/状态关联，ACK只投影已知字段 |
| Runtime `conversation-text-file.test` | 测试将应用版本写死为1.2.0 | 保留执行器/安装包文件闭合检查；应用版本追溯由制品清单负责，不在功能测试固定旧发行号 |
| Runtime历史扫描（前轮b77f7d0） | 已完成历史记录被新执行DTO拒绝；单坏记录阻塞新任务 | 只读历史身份/摘要/提交事实；未决缺授权仅隔离对应execution，不重放UNKNOWN，不改原字节 |

上述兼容是允许扩展字段，不是兼容未知执行语义、大小写猜测、字段别名或自动填充授权。生产者仍输出最小现行字段；不主动制造扩展字段。

## 3. 已核实需要保留的规则

| 必要规则及原因 | 精确失败条件/失败行为 | 实现与回归入口 |
| --- | --- | --- |
| 外部JSON不应在不同消费者变成不同指令 | 重复key（含转义后同名）、尾随JSON、必需字段缺失/类型错误拒绝；不把损坏结果当成功 | `ApiJsonInput`、`ApiEnvelopeJsonConfig`、各端`parseStrictJson`；`ApiEnvelopeBoundaryTest`、`interface-envelope.test.mjs` |
| 请求和回复必须属于同一次请求 | requestId与请求/响应头不一致，或HTTP非成功却code=E0，拒绝；401/403仍作为实际失败 | `decodeHttpResponse`、`ApiJsonInput.bind`；上述测试及`interface-runtime-http.test.mjs` |
| 当前不理解的协议不能猜测执行副作用 | protocolVersion不等于已实现1、执行命令不等于4，拒绝该消息；不以Runtime/app发布版本号为门禁 | `ProtocolMessage`、`parseSkillCommand`；`ProtocolMessageTest`、`skill-executor.test.mjs`。新增无害字段不升级协议版本 |
| 不得跨用户/Agent/租户读取或执行 | 认证无效、资源主体不符、grant已撤销/代际变化，401/403或该领域明确拒绝；旧UI请求在主体切换后失效 | `nativeSessionHeaders`、`SkillConversationLane`、`PersonalWorkspaceExecutionServiceImpl`、Web身份epoch；`interface-agent-ws`、`skill-conversation`、`juyiting-agent-profile-capabilities`及后端权限专项 |
| 防止用旧授权、旧包或旧租约执行新动作 | TaskSkillBinding执行ID/包/manifest/批准权限不一致，lease token/version/expiry无效拒绝；绑定封闭字段用于明确批准权限，不接受未知授权语义 | `skill-executor`、`skill-registry`、`SkillConversationLane`；`skill-executor`/`skill-conversation`原负例 |
| 防重复调用模型/扣费和重复提交 | 已记录START但结果UNKNOWN，不再发起新效果；同execution换commandDigest为冲突；保持原key/副作用记录，只读核对 | `SkillEffects`、`SkillExecutionStore`、安装/报价事务；`skill-execution-store`、`skill-conversation`及购买幂等回归 |
| 防止读取错误资料或把未提交结果当交付 | inputRef/sha/byteLength/授权版本或提交摘要不匹配拒绝；真实bytes/回执不能由模型文字自证 | `validateSkillInputReceipts`、`parseSkillInputSnapshot`、`validateCommittedSkillResult`；`skill-executor`/`skill-execution-store`，资料授权专项 |
| 防路径逃逸和篡改本地恢复事实 | 非归属用户/过宽权限/软硬链接/读取中变更/identity摘要冲突拒绝共享扫描；单记录格式坏仅隔离并报告 | `readPrivate`、`privateDirectory`、`readSkillRecoveryCheckpoint`；`skill-conversation`、`skill-execution-store` |
| 防资金精度和购买意图改变 | 金额为规范非负十进制字符串且≤Java Long；币种正确；报价/批准权限/CAS/原key不可被新字段覆盖；失败不能默认0或再扣一次 | `silverAmount`、`skillManagementContract`写DTO、API技能报价/创建事务；`interface-money`、`ApiEnvelopeJsonConfigTest`及管理交易专项 |
| 防分页死循环与旧请求覆盖新UI | 游标不前进/重复ID/错误尾项，停止该分页并提示；主体或epoch变化丢弃旧响应 | `assigneePage`、`normalizeDlqPage`、各read composable；`juyiting-external-commission`、`command-observability` |
| 预览/Provider必须真实支持数据 | 不能展示不等于禁止存储；解码或Provider输入不支持应只拒绝该处理路径，不新增存储扩展名白名单 | 资料存储与预览分工沿用资料/多媒体规格；本轮未重写存储/Provider适配器 |
| 防错误安装、并发覆盖和无恢复发布 | 实际源码/同Run制品摘要不符、身份/发布锁冲突、恢复条件不足，不安装；不拿历史Run冒充 | 根AGENTS本地来源规则及现有安装器；保留完整性/锁/备份。完整本地批次600秒是目标，不是强杀/请求deadline；仅另获授权Flow才使用其Run规则 |

其中业务封闭DTO仅保护已明确的动作/授权/签名语义，不能把本表当成“所有Object.keys长度限制都有必要”的豁免。语义版本检查不等于应用升级必须同版本；CAS revision不是程序版本。

## 4. 存量五类逐项裁定（2026-10-24续核）

本节覆盖本次库存检索命中的五类，不用“历史有测试”作为必要性理由。下表“删除”指候选源码；正式Flow、合并和安装状态另见handoff，不能把静态审计当作全业务线上验收。

| 类别 | 删除的非必要拒绝 | 保留的边界、依据及失败范围 | 实现/回归 |
| --- | --- | --- | --- |
| CHAT上下文 | 深度8、256字段/数组项、128字节键、256KiB快照、64KiB正文及派生envelope重复总量 | JSON类型/安全整数、循环对象、原contextHash和dispatch身份仍验证；完整事实不截断。数据嵌套迭代检查，不按嵌套层数判业务失败 | Runtime `chat-runtime.mjs`；`chat-runtime.test.mjs`含300字段/长键/40层/300KB中文及错摘要负例 |
| CHAT调度/持久记录 | 默认256排队、默认512绑定、1024条停止索引扫描；默认inbox1024/64MiB、dedupe100000/128MiB业务硬门槛；配置上限10GB/100000等无来源数值 | 并发lane仍串行；持久ACK、原指纹、归属/锁保留。已明确配置的正整数容量作为运维选择继续在ACK前背压，未配置不补猜测值；磁盘/IO真实失败不ACK。归档保留周期不是拒收门槛，本次不删除历史证据/改变retention | `chat-runtime`、`agent-client`；原显式maxFiles=1并发背压/去重/锁测试仍保留；新增默认300任务、514绑定恢复 |
| 技能ZIP | 压缩包默认16MiB、单entry默认16MiB、默认256entry（含API描述符残留）；API存储16MiB | 下载按批准byteLength/sha核对；Java byte[]/ByteBuffer int寻址必须可表示（不是业务容量）。解压仍只在安装暂存边界保留**总展开64MiB**防zip-bomb预算，禁止路径逃逸/链接/重复与别名冲突，并核对真实展开bytes=ZIP声明。总量约束已经覆盖单entry，故不另加16MiB。64MiB是现有解压安全预算，不声称是生产物理容量或Provider限制；不能推广到原始资料存储。显式安装预算不等于默认产品规则 | `SkillPackageStore`、`SkillPackageDescriptor`、`skill-install-manager`；API描述符按已验证展开长度读取并单独探测EOF，不对int上限+1；`SkillPackageDescriptorTest`覆盖小manifest/302条目和65MiB展开拒绝；`SkillPackageStoreTest`实读写16MiB+1；Runtime真实261entry安装、展开超预算、路径/摘要原负例 |
| 媒体通用层 | 三个通道instruction16000重复拒绝；资料快照/收件端16资料数限制；native MIME识别16MiB；图像返回16MiB；成果publish16MiB/data24MiB及下载/目录64MiB；语音结果/缓存/实时文本256KiB重复限制 | 身份/grant/原bytes/hash/长度、MIME真实解码和effect幂等仍保留；不能因预览不支持而禁止存储；下载仍核对声明长度和真实内容。MP4固定moov→trak→mdia→minf→stbl调用链不会任意递归，删除不可达depth8和传递参数；保留box范围/实际音频时长、采样计数和解码安全检查 | `conversation-*`、`controlled-image*`、`image-http-codec`、两artifact/deliverable Controller、`SpeechTranscriptionService`、`CliproxyRealtimeSessionClient`、`OpenAiCompatibleSpeechTranscriptionProvider`、`AudioDurationInspector`；native/imagegen/skill-runners、Controller/VoiceServices/Cliproxy/音频格式回归 |
| Provider专属 | 不把Provider限额重复套到通用资料快照；不增加格式存储白名单 | Images JSON编辑边界仍16张、单image_url≤20,971,520字符：官方API参考明确规定，2026-10-24核对 `https://developers.openai.com/api/reference/resources/images/methods/edit`。仅HTTP编辑适配器负责；当前image-edit技能manifest自身单输入合同不外推到其他技能。编码魔数/PNG/base64和真实错误仍检查。语音PCM256KiB是**分块大小**，不是拒绝超过该大小的总音频 | `skill-runners/image-provider`、`controlled-image-http-executor[-v3]`、`controlled-image-v3-files`、`CliproxyRealtimeSessionClient`；image与语音真实输入/关联测试 |
| Web只读 | 技能目录/变更列表/报价/费用嵌套字段精确数量、reasonCode封闭展示枚举；资金只读capability和接外单read/ACK多字段拒绝 | 只读投影忽略新增字段，报价金额/批准权限/expectedRevision保持原语义；写DTO仍封闭，未知动作/状态不能自动获得权限，新增reason只作展示。Money/projected package在比较和组装写请求前去掉扩展字段，避免新增metadata导致重复购买或错误CAS | `skillManagementContract`、`economyReadOnlyPreviewPolicy`、`useExternalServicePolicy`；`validation-compatibility`、`skill-market`、`juyiting-external-commission` |
| 成果Web残留 | `useHallArtifactTransfer`上传16MiB/下载64MiB及MIME白名单，`useOutputs`成果目录/下载64MiB、只读元数据精确字段拒绝 | 原型本已允许任意文件；同步取消传输面板accept与上限文案，缺MIME用通用二进制，畸形MIME/非安全整数/实际长度不符仍拒绝；回执与目录仅投影已知字段，未知URL/权限字段不消费。预览解码能力限制不扩成存储限制 | 原型规格2026-10-24传输节；`juyiting-artifact-transfer`新增65MiB真实流与长度不符负例、`juyiting-hall-deliverables`大成果与元数据投影、`output-preview-image-size` |
| 数据库启动 | transport、creation、requirement、provider-consent、settlement、bridge、followup、delivery-review、typed-review-context因额外**非唯一读索引**拒绝启动 | 必需索引仍验证字段/顺序/唯一性/前缀；额外UNIQUE会改变INSERT/去重事务语义仍拒绝。列类型/归属binary collation、外键、列类型、唯一约束和迁移基线继续保护持久状态；按2026-11-02决定不新增/依赖CHECK，不以触发器替代业务规则，生产旧CHECK仅经获授权迁移处理，不因字段兼容移除；本次不执行生产DDL | 上述9个`*SchemaInitializer`；ProviderCostConsent/Followup/TypedReviewContext新增“额外读索引通过、额外唯一索引拒绝”；原DDL负例 |
| API业务字段/构建资产 | 本次源码库没有`@Size/@Length/@Min/@Max`注解门禁命中；不得照上轮泛称的“注解长度”虚构修改。删除sprite编码文件/PNG64MiB大小门槛 | `task_id`/idempotency100、tenant/client/owner50等身份长度对齐SQL列，Long/版本/金额防溢出；业务写DTO封闭保护动作、批准权限和摘要，不把它推广成只读展示要求。地图tile ID/尺寸/纹理引用和sprite解码总RGBA64MiB防解码放大保留，不以压缩文件字节拒绝。Gradle分层、锁定依赖/同RunSHA、制品恢复保护按根规则保留 | Controller/业务mapper及对应DDL；`validateLayering`；Web `validate-sprites`/mapValidation与资产回归。E14显式assets测试的测量/来源合同未借此删除，release测试仍按既有profile执行 |

边界说明：身份、事务、幂等、完整性、格式可解析性/实际能力及安装恢复属于必要事实；**固定数值不是仅靠写入此文档就成为物理事实**。保留的ZIP/RGBA解码预算是对不可信压缩内容的局部安全预算，而非平台资料限额/性能SLO；本次没有测量生产最大可承载文件、没有新增配额，也不声称“任意大小必成功”。真实资源错误仍如实失败。不能以本表概括性条目批准未来新增门槛。

## 5. 验收及证据边界

1. 正向：新增元数据不导致正常页面/任务不可用；输出不透传未知权限/endpoint，原业务字节/摘要不变。
2. 反向：缺字段、错类型、错主体、错摘要、部分ACK、UNKNOWN、重复扣费、越权等原负例仍拒绝。
3. 混合恢复：旧已完成、旧未决、新任务并存；异常局部隔离，不重放旧副作用。
4. 源码/测试/上线分别记录，修改旧测试时必须保留原受保护不变量，不删除失败样例来凑绿。

扫描证据：`/var/tmp/cyf-skill-adoption-20261024/validation-scan/inventory.json`（路径/行/模式/文件SHA）、`summary.json`、各定向测试日志。扫描基线API ff819208、Web8c84e51、Runtime b77f7d0；操作脚本来自共享根工作区实际字节，非干净HEAD快照。排除依赖、测试、产物和其他项目；扫描范围与“已逐条核实”分开记录。

## 6. 资料链路续核（2026-10-24，候选源码，未上线）

- 删除资料选择/创建/点将/议事/检查/通用执行快照的32项门槛，删除草稿Web100/API128项、执行128项及草稿HTTP256KiB重复门槛。覆盖Web picker、create/point intents、draft与typed消费者；API creation/Grant/allTaskMaterials、draft、workspace execute；Chat typed wire/context/final与bootstrap及历史只读投影；Runtime reference/materials/typed-inspection/action/skill command。目录不截断，完整分页仍检查游标前进/主体，不以超过单页长度拒绝整个目录。
- `MATERIAL_PAGE_SIZE=33`只控制每次数据库读取批次，循环读取全部页，不是总资料限额。点将回归使用34份跨页目录；草稿129份逐项核权，最后一份不可读仍拒绝且不创建草稿。去掉通用数量校验不等于删除逐项版本/归属/哈希/租约/幂等/CAS核对。
- 技能manifest的minItems/maxItems不再限定≤32；保留0≤min≤max及int可表示范围（Java使用asInt及List.size，2147483648会溢出）。具体技能批准manifest仍决定单次技能输入范围：运行时不能偷偷修改已安装manifest/摘要，也不能将目录全部资料自动授权给某个动作。既有发布包maxItems=32不在本轮重打包，新增声明可超过32；Provider真实能力仍在Provider边界校验。完整目录可用于普通议事，不要求全部参与单次技能调用。
- 必要的可执行技能输出声明：dataSchema与mimeTypes不能同时为空，否则无法区分“只返回文字解释”与“正式技能结果”；artifactsRequired=true必须声明可交付类型。失败范围仅该技能manifest，不影响普通SKILL.md说明包；实现`SkillManifestCodec`/Runtime manifest，shared contract fixtures与descriptor回归。API270失败来自新增测试错误地同时声明null dataSchema和空mimeTypes，修正夹具为text/plain而不删除该语义保护。

### 数据库存量迁移（未执行）

创建事项表旧`chk_atco_refs`把input_refs_json限定为ARRAY且0..32；只删Java/Web仍会写库失败，不能宣称已打通。新建表保留JSON ARRAY类型但去数量上限；现有表必须在受控schema维护窗口应用`agent/jia-agent-mapper/src/main/resources/db/agent-task-creation-operation-unbounded-materials.sql`。

步骤：核对真实目标与授权→按现有schema/发布锁保存SHOW CREATE TABLE及数据恢复点/行数→确认仅旧ARRAY+0..32 CHECK待替换（已迁移则只读验证，不重复ALTER）→同一ALTER原子替换为ARRAY-only→读取CHECK及原行数/抽样原内容→原initializer只读校验→再启用候选程序。不能删除身份/唯一键/receipt CHECK、清表、自动截断或把迁移写进普通应用启动；本轮仅提交脚本和隔离MySQL回归，不修改生产库。

回退：出现超过32的真实数据后旧程序/旧CHECK不能无损承载；不得为回退截断资料或恢复旧备份覆盖新事实。先核对数据兼容性，再决定受控恢复或向前修复。正式验证包含复用既有自有MySQL的`SkillManagementMaterialMigrationTest`（非环境跳过）；原opt-in `AgentTaskCreationOperationMySqlTest`另保留。

### 尚未逐项核实（不是必要性豁免）

剩余其他业务DTO/只读事件/工作空间帧的封闭字段、其他HTTP body和文本阈值、成果数量限制、分页上限、旧技能/工作空间发现采样与深度限制仍须按调用链逐项裁定。检索命中、文档列名和局部回归都不等于全库审核完成；本节不将这些项默认保留为必要，也不声称全库已清理完。

### 同链残留续核（2026-10-24 17:15，实施中）

当前action事实32、通用工作空间文件桥输入/输出128、Web执行选择128、成果目录/提交128、执行报告outputStageRefs32、技能购买HTTP8KiB及权限列表32均无独立必要性依据，删除；所有元素仍逐一核验主体、版本、授权、重复项、路径、摘要和真实长度，不能只放开草稿入口却在执行/回读阶段再次拒绝或返回空目录。权限批准集合仍必须与报价/manifest一致，删除数组数量限制不赋予新权限。Provider图像编辑16张仅保留在有真实Provider合同的路径，不保留通用32兜底。成果原始事实及历史摘要不改写。工作空间路径/endpoint/run绑定继续防越权写入。按用户最新要求，不增加仅证明“超过旧上限”的数量边界正例；复用现有主流程、权限、幂等、完整性回归，失效的旧上限断言作最小调整。正式结果以固定源码Flow为准，未运行不得写为通过。

2026-10-24 测试范围补充：本轮尚未提交的5个纯数量/体积放宽正例已撤下，不借校验清理扩增非关键测试。已提交的历史测试不在本轮批量删除，待用户后续统一清理。原负例保护的身份、权限、幂等和完整性不因旧数量限制删除而丢失。

### 正式交付、响应体与旧存储续核（2026-10-24，源码未发布）

- 正式交付提交/读取/验收的通用100条、supersededArtifacts100条和Web批次明细/历史100条无业务依据，删除。空交付、重复pin、摘要、manifest必须在批次内、revision顺序、任务/工作项/lease/Owner核对保留，防止验错成果或覆盖并发新事实。正式交付DAO现有int limit使用int可表示范围，不把原100行展示窗口当作总历史限制。
- 删除控制器JSON业务体固定1/8/32/64KiB重复限制，以及context-pack1MiB/workspace4MiB序列化响应硬拒绝；保留JSON解析、单次读取、非空、字段类型、授权/动作与真实传输异常，不改写摘要字节。分块buffer大小只是IO批次，不是业务总量。
- 旧F02文件存储取消MIME白名单、默认16MiB和配置上界64MiB及配置体积拒绝；配置仅启用和root，旧max-content-bytes/allowed-mime-types不再用于准入。接口当前返回Java byte[]，只保留Integer.MAX_VALUE可表示性及实际IO失败，不能宣称任意大小均可加载。摘要/长度/归属/根inode/链接/原子写入/不可变内容继续保护，不改变HTTP主动内容预览策略。
- 参考图选择32仅是旧UI数量限制，不是Provider编辑合同，删除；预览不支持的格式仍仅在该图片预览入口限制，不扩散到存储。本轮仅更新失效旧断言或撤下纯上限旧测试，不新增数量扩张正例。

### 原上下文压缩与传输重复上限（2026-10-24续核）

Runtime已无8KiB fact限制，但ChatDeliberationService仍按该旧假设裁剪availableRefs/taskMaterials/最近消息并可能抛出persistence错误；删除该第二层按字节裁剪及20万字符历史整条丢弃。保留原近期24条/较旧摘要的上下文组织（有source IDs/hash/truncated标记），不将摘要冒充全文；已授权目录不因8KiB任意裁剪，错主体/错会话/非授权消息仍隔离。该变化仅产生新的dispatch快照，不重写已持久化contextHash或重放旧副作用。

AMQP/WS同一wire重复限制128KiB无独立依据，改为与transport真实MEDIUMBLOB列一致的16,777,215字节可表示边界（建表agent-command-transport SQL及inbox原边界）。默认值/配置可表示范围/核心wire/inbox使用同一常量，不再互相矛盾；保留明确配置的更小运维额度及拒绝无法落库的wire，不做生产DDL、不迁移为更大字段。租约、摘要/原字节、ACK持久顺序、实际broker错误与网络超时不变。只调整现有默认配置断言，不新增大包正例。

### 个人工作空间与交付读取续核（2026-10-24）

- 源码基线 API `2197fe32558807d8afe3cd27532c210fc3d7f656`，本节描述其续修候选，尚未上线。个人工作空间 `FileSystemPersonalWorkspaceStorage` 取消显式 `maximum/max-content-bytes` 存储额度，配置仅保留 enabled/rootDirectory；构造器仅接收 Path。`maxContentBytes()` 保留为现有消费者所需的实现可表示性声明，文件系统返回 Java `byte[]` 的 `Integer.MAX_VALUE`，不是人为业务配额；disabled 实现仍返回不可用。读取不可表示长度、实际IO错误不能伪造成功，不承诺无限内存或任意大文件可处理。旧配置不再用于容量准入。
- 保留 MIME 语法防响应头注入（不是格式白名单）、实际长度/SHA-256、精确 owner/client/tenant、根inode、路径和符号链接、不可变原子存储保护；现有 `FileSystemPersonalWorkspaceStorageTest` / `PersonalWorkspaceStorageBoundaryTest` 验证隔离与篡改。删除原17字节越界拒绝断言，不新增超过旧上限的大体积正例。
- 正式交付读取链补齐 `AgentTaskFormalDeliveryDaoImpl.listTaskDeliveries` 遗留的100条上限；limit须为正数（SQL参数含义），不再拒绝服务层完整读取。API272的真实MySQL事务回归发现此遗漏，不能把服务层单测成功当整链成功。
- API272同时暴露3个Controller已有测试使用旧根级JSON路径；断言按当前公共R信封更新为 `$.data.*`，HTTP状态/`code`、可信身份转发及敏感字段不外泄断言继续保留。这是既有断言同步，不改变生产响应契约，也不删掉失败回归凑绿。


### 任务拆分、Archive与托管通信续核（2026-10-24，候选未部署）

核对基线API fa5e610/Web74fcd31；本节仅覆盖这些调用链，不代表全库逐项核实完成。
- 任务拆分取消8项、能力32项、重试10次、priority ±1000及objective8KiB拒绝；默认4项、重试默认3仍是默认策略，调用方maxItems仍控制建议合并。保留非空/合法Unicode、重复键/能力/依赖、引用/DAG、正数重试、身份与事务幂等。description、required_abilities、dependency_json当前均SQL TEXT，序列化后的65535字节可表示边界必须保留，避免落库失败/截断；不是任意数量限额。DAG用迭代遍历，避免解除8项后递归栈成为隐含限制。
- Archive取消请求64KiB、手札20000字节、选文16段/8192字节、问题8192字节、答案131072字节和事件32768字节业务额度；前端输入、快照读取、SSE及后端/DDL/catalog同步。保留同一block连续选文、UTF8边界、权威段落/选文/版本摘要、身份隔离、幂等/序列/fence/CAS、非空问题和合法非空答案；byte[]合并须可由int表示，真实资源/网络/数据库错误如实失败，不承诺任意长度均能处理。答案4096字节分块只控制传输批次，不是总量门禁。手札锚点用完整段落，不静默截前缀，不再显示旧限额提示。
- Archive LONGTEXT不需改列；去note纯容量CHECK，question保留选文/问题非空，event保留JSON_VALID及至少2字节的有效载荷语义。受控迁移候选在chat/jia-chat-mapper/src/main/resources/db/archive-content-capacity-migration.sql，不在普通启动中自动执行。部署前按既有schema/发布锁核对旧CHECK、SHOW CREATE TABLE、备份/行数，执行后读回和initializer核验。MySQL各表ALTER独立提交，不宣称跨表原子；中断按读回事实续行。生产未迁移，不宣称旧限制已消失；回退不得截断新数据或用旧备份覆盖新事实。
- 托管UDS取消Java重复16KiB帧限制；只读响应允许无害扩展元数据。身份/当前operation/lease/注册证明/ready时序/manifest摘要/本地socket权限/真实传输超时保留。apiKey、enrollmentSecret、engineThreadId、profileRef、commands/command等凭据或执行路由仍拒绝，不将它们视作普通元数据；manifest是实际安装授权合同，不随响应展示扩展透传执行字段。公共M关联字段必须一致，不能将无害扩展兼容变成未知命令执行。
- 复用现有关键测试，只删失效纯容量断言或调整已有夹具；不增加“超过旧上限仍成功”的非关键正例。正式结果与源码、迁移、上线分别记录。


### F06 发布结构兼容（2026-10-25，API develop b9dede8bf88e66d6716033e9631d8aba7d43bd78）

仅覆盖 `agent_task_artifact_outcome` / `agent_task_artifact_outcome_decision` 的发布后置结构检查，不改应用授权或自动迁移。
- 保留 owner/client/tenant 列、精确唯一键和索引、列类型/空值/排序规则、`chk_artifact_outcome_supersession`。风险分别为跨主体访问、重复裁决/并发覆盖以及替代成果指向不一致；缺失或表达式漂移仅阻止本次 schema 验证，不改写已有结果。
- `chk_artifact_outcome_state`、`chk_artifact_outcome_versions`、`chk_artifact_outcome_digest`、`chk_artifact_outcome_decision_versions`、`chk_artifact_outcome_decision_digest` 是服务层已实施规则的重复数据库表达；不再要求已有表必须补齐这五个 CHECK 才能发布。存在时仍核对原表达式/ENFORCED，未知 CHECK 或改义 CHECK 不放行，防止额外约束导致写入失败。新建表沿用固定 SQL；不因兼容读取就 ALTER/DROP 已有表，不改历史 SQL 摘要。
- 完整性不是取消：`AgentTaskArtifactOutcomeServiceImpl.normalizeDecision/requireRef` 规范版本并生成 SHA-256；`now` 生成正时间；`requireOutcomeState/requireOutcomeVersion/requireOutcomeAudit/requireOutcomeShape` 拒绝损坏读取；`requireExactReplay` 校验主体、版本、摘要及幂等记录。保留 Mapper 的 owner 条件、唯一键、事务与 CAS。错误请求/损坏记录仍在当前操作范围内失败，不猜测补全或自动重放。
- 回归入口：`ops/ci/aliyun-flow/tests/test_api_additive_schema.py` 既有结构保留用例，覆盖旧表缺重复 CHECK、必需替代关系 CHECK 缺失、存在但表达式漂移与 owner 索引漂移；应用既有 ArtifactOutcome 服务/事务回归不删除。本节不代表上线完成。生产只读盘点两表目前0行；无法证明缺失约束由哪次历史操作造成，不编造历史原因。

## 2026-11-02：取消所有 CYF 业务表 CHECK

按用户最新决定，数据库不再以CHECK实现业务规则；本节覆盖上文保留或替换CHECK的旧口径。撤除候选的具体原表达式和迁移边界见 API `docs/interface-catalog/database-check-rules-20261102.md`（当前位于技能岗位任务隔离worktree，未合入/部署）。主键/唯一键/外键/非空与现有业务授权、资金、事务及幂等保护不变。不新增触发器或层层校验作为替代。源码、正式回归与生产DDL分别记录，不能把规格更新当成线上完成。

### Runtime主机管理与逐Agent授权（2026-11-13 开发候选，未上线）

具体业务合同见根规格 `specs/runtime-self-host-onboarding/spec.md` / `design.md`；公共Q/R/M不另建信封。

- POST `/agent/hosting-hosts`：JWT确定owner及环境分区；只接受`hostId/tokenSha256`，禁止明文token、调用方owner/scope和server登记。原幂等键只绑定首次请求；已有主机由原键重放或GET重查，不能成功接受一个未持久化的别名键，不能借重复登记换归属或密钥。不同请求/别名POST为409，GET无注册副作用。
- GET `/agent/hosting-hosts`：仅本人ACTIVE local主机，`cursor/pageSize`经边界解析，持久化先限定分区/owner再升序LIMIT；完整分页发布到Web，不猜漏页。
- 原生GET `/agent/runtime/v1/hosting/authorizations`：仅专用主机令牌认证，SHA-256精确匹配主机；无效/已撤销主机凭据401，目录只含本host ACTIVE授权，无业务session/secret。与POST exchange分开method/body/query规则，不能借JWT、Origin或Agent执行凭据走此通道。
- 每Agent exchange继续校验host/scope/owner/Agent/authorizationId及原命令/结果/ACK；不属于本host或撤销授权403。401停管理轮询，403只隔离该worker，不能据此停租或删除用户资产。主机认证共享读锁、单授权排他锁、凭据CAS更新，不把整机轮询串行化。
- 存量IMPORT只接受既有ACTIVE installation、ACTIVE binding、原runtimeHostId及ACTIVE/LOCKED租约的准确归属/付款人关联；已撤销installation不得新发管理授权。preview同事务回滚，不enroll/adopt/扣款/发命令。
- 明确RETAINED从自动续费发现中排除；缺失/未知来源与零文PAID仍按原责任层报错，不把数据损坏当作历史权益隐藏。

实现入口：HostingHostService/Store、HostingOutboundExchangeService、HostingControlMaintenance及既有HostingRentRenewalServiceImpl。回归入口：HostingOutboundMySqlTest、HostingRentRenewalMySqlTest、HostingRentCutoverTest；记录为候选覆盖，不等于已执行通过。

### 2026-11-14 正式交付修改理由的多行文本

范围：`AgentTaskFormalDeliveryDecisionServiceImpl` 的 `reviewReason` 与 `AgentTaskFormalDeliveryDaoImpl` 同字段持久化。修改理由是自然语言正文，不是标识符；允许 LF、CR、TAB，原样保存，不压平或截断。保留既有非空、首尾规范、4000 UTF-16 单元上限及其他控制字符限制，不改变 summary/purpose/ID 校验。此修正不扩展现有字段长度合同。

实际风险与失败范围：合法的多行 REVISION_REQUEST 在决定服务中被误拒，会使决定、子请求及 outbox ACK 同事务回滚，表现为永久 QUEUED；应允许该正文进入原事务，而非改成前端成功或重提交。身份、批次版本、幂等和资金规则不变。定向回归：`AgentTaskFormalDeliveryDecisionServiceImplTest` 多行参数，`JuyitingWorkflowMySqlTest.multilineRevisionCreatesExactlyOneChildAndPreservesReasonOnRealMysql` 验证真实 consumer/决定/DAO/子请求/ACK 与逐字保存；构建和线上状态见任务 handoff，不因本节写入视为通过。

同字段真实读依赖：`AgentTaskFormalDeliveryReadServiceImpl` 的修改历史投影以及 Web `useFormalDeliveries` 必须同域接受 LF/CR/TAB，不能出现写入后历史读取不可用。MySQL回归读取已写历史并比对原文；Web `formal-delivery-od10` 验证合法多行和NUL拒绝。其他字段规则不随之放宽。

### 2026-11-15 新承办正式议事就绪

风险：新接入Agent虽然presence在线，但未声明/声明不兼容/原生能力尚未测量时，先承办并预占费用会永久卡在会话准入。责任层为API已有已认证会话注册表；`TaskDeliberationRuntimeLookup`只是将原`requireNativeReady`结果提供给候选展示与首次承办事务，不维护第二份状态或重验协议。锁定真实执行目标归属后、钱包预占之前检查，HTTP409 `TASK_DELIBERATION_NOT_READY`仅拒绝本次新操作，不取消现有授权、不把UNKNOWN转失败、不对已提交的相同key重放再次准入。外部执行者使用自己的owner/binding，事项Owner不代替执行者身份。候选只读结果不代替事务边界检查，因为两次请求之间可能断线。

入口与定向回归：`TypedDeliberationSessionRegistry.ready`、`AgentTaskExecutionGrantServiceImpl` precommit、`AgentExternalServicePolicyServiceImpl`候选投影；同名测试覆盖缺声明、错误声明、缺原生实测、断线/撤销、重复会话、外部Owner、新操作零账务/零授权及原key恢复不重复扣款。运行结果与上线状态独立记录在RUNTIME-LEASE-SEPARATION-20261112 handoff。


### 2026-11-16 附件与普通议事职责收口（覆盖上节文件输出准入要求；源码候选，未部署）

基线 API `d6f03755ac524b7604495ed162943a5b30ec580f`，范围为普通点将议事、原生资料投影/读取及bootstrap故障隔离。用户要求追溯并删除越界校验，不是删除身份、资金、租约或摘要保护。

- **删除图片理解能力门禁**：`ChatMaterialsInputContract`不再因图片MIME未命中原生载体而拒绝议事。`sources`只证明本次可直接交付的真实载体；完整已授权`sourceCatalog/availableSources`仍保留JPEG、PNG、音频和其他资料，交给模型选择现有通用文件执行或说明限制。没有匹配的载体不伪造`LOCAL_FILE`、读取回执或理解成功。
- **普通议事与文件执行分离**：`TypedDeliberationSessionRegistry.ready/requireSingleReady/observeDiscussion`只核对真实讨论协议及其适用的已认证会话；移除普通议事对`nativeExecution.outputMimeTypes`非空的依赖。实际原生脚本授权/声明检查仍在`nativeScriptDeclared`及执行接纳边界；不能因允许文字答复而虚构文件执行能力。保留新承办预占前检查真实讨论就绪、同key幂等恢复。
- **资料读取不重复进行当前能力准入**：`ChatMaterialsInputService`使用原回合已持久化载体声明及权威目录复核manifest，不用今日的能力广播重建旧授权。HTTP原生身份fence、当前dispatch/task/资料ACL、版本/摘要、会话/请求状态、流式读取前后核权继续保留；能力广播改变不是撤销已有文件访问授权。
- **无害声明字段兼容**：材料声明及其条目接受额外元数据并仅投影已知字段，不透传未知URL/权限；实际schema版本、carrier语义、MIME语法、摘要格式和重复声明保护不放宽。
- **局部失败隔离**：已持久化启动意图的`INVALID_REQUEST/INVALID_ROUTE`通过既有`TERMINAL_FAILURE/DEAD`结束该意图并继续处理队列。必须核验终态回执；不取消业务任务、不代替资金结算、不伪报执行成功。未知/基础设施/持久化/授权错误不按输入问题吞掉，原保护保留。

历史追溯：图片拒绝始于`29bd0b302a`（2026-10-22），`0ab9e72a54`（2026-10-31）清理存储/执行格式限制时漏改本类，`5b96cd8d6e`（2026-11-04）添加LOCAL_FILE仍保留；`6e57eead938`开源导入继承旧残留，不是本周重新添加。

定向入口：现有`runtimeCapabilityRegression`中的`ChatMaterialsImageContractTest`、`ChatMaterialsLocalFileContractTest`、`ChatMaterialsFenceTest`、`ChatRetainedOutputSourcesTest`、`ChatRetainedOutputAdmissionTest`、`TypedDeliberationSessionRegistryTest`、`ChatActionCapabilityServiceTest`和`ChatBountyBootstrapRelayRecoveryTest`。保留实际载体适配、选中技能参数合同、文件输出合同及退役入口的安全拒绝，不把全仓检索命中当作全量删除结论。完整任务证据见根handoff `MATERIAL-RESPONSIBILITY-20261116`；测试与上线状态分别记录。

### 我的定时任务 / 已发布工具定时创建事项

`GET /agent/my-schedules` 只返回 JWT 三元组的订阅 items、非长期非资金的本人提醒 reminders；items 含创建时固定的 code、publicationSha、resultSkill 与仅本人可读的 parametersJson（可空 JSON 字符串）。`GET /agent/my-schedules/tools?agentId=…` 按本人活跃非系统好汉的实际 persona、租户、客户端从兵工坊已发布文档的 schedulePersona 字段查已发布任务工具，返回 items（code、publicationSha、title、inputLabel、delivery、resultSkill）。无适用工具则为空，不回传工具文件、执行凭据或服务密钥。同一角色可有多个工具，首页公开或本人发布的工具可见；仅凭码工具不进入他人密议。

编辑仅按原 code 取公开文档，并核对 publicationSha 与 resultSkill；缺失或不匹配不得向工具回填。定时工具由宿主按 inputLabel、resultSkill 直接收集输入和执行时间，不再向工具脚本传递账号或运行自定义时间控件；宿主确认后用原 id、revision 提交 edit，禁止降级为新建。

`POST /agent/my-schedules/subscriptions` 使用公共 Q，data 为 `{id,agentId,code,publicationSha,autoConsent:true,fields:{input,rule,parameters?}}`。独立工具页可用 schedulePersona 代替 agentId，由本人唯一活跃绑定反查，零或多条拒绝。id 为单次提交 UUID；同人同载荷重试不重排，异载荷或已删除冲突。`POST /agent/my-schedules/subscriptions/{id}/{edit|pause|resume|delete}` data 为 `{revision}`，编辑带 autoConsent:true 和完整 fields；不能借编辑更换工具、版本或 JWT sub。暂停、删除和编辑只影响未来派单，已派发的事项沿用原始参数。`POST /agent/my-schedules/reminders/cancel` data 为 `{id}`（十进制字符串），只允许取消本人普通定时提醒。禁止直接管理系统 handler、财务计划或普通办事事项。

旧版 period/endDate 仅作兼容，不能与 rule 混用。北京时间 DAILY 每天、WEEKLY 每周一、MONTHLY 每月一日 09:00，结束日含当天，无执行点拒绝。输入至多 200 字符。执行时重验绑定、准入与发布摘要，使用 `PublishedToolOrders.place`；工具的正式 `delivery` 负责业务要求，附加输入固定为 JSON `{input,period,from,until}`，时间为带偏移量的区间，私有参数不进入承办方上下文。按周期事务创建、派发并登记下期；不轮询成果。taskId 为最近一期事项，列表只读关联订单验收状态。定向回归 `positionSkillsTest --tests '*ToolScheduleTest'`。

上线需 `agent-tool-schedule-v1.sql` 和现行调度、工具订单、执行、自动验收表，开启 `cyf.task.scheduling.enabled`、`jia.agent.quick-tools.task-orders-enabled`、`chat.bounty-bootstrap.enabled`、`chat.bounty-asset.enabled`、`chat.delivery-review.enabled`、`chat.selected-output-finalization.enabled` 及对应执行能力。未部署过的旧专用草案无需建表或迁移。兵工坊 task 文档可选 schedulePersona（目标密议角色编码，区别于承办 agentId）。只支持 0 文、auto、text/plain 或 text/markdown；每次使用已发布版本，撤回或改版不替换原授权。目录只读已发布摘要，不从草稿取代码。通过 `/public-tools/{code}` 加载发布文档，定时工具的兼容文件不执行。用户在宿主表单核对并授权；身份、发布摘要及定时任务 ID 均由宿主提供。草稿不得创建定时任务。关闭或换号清除页面内输入。仅声明 message-send 时由宿主收集接收渠道及账号。

示例见 Web 兵工坊模板 international-brief.json。以真实可公开承办的联网检索好汉和技能创建事项工具草稿，应用模板并发布。检索要求及微信提示在三文件工具文档内，不配置工具编号、版本或角色白名单。

兵工坊事项可声明 `resultSkill:"message-send"`，写入发布摘要。仅此声明要求 SDK 与 fields 增加 `parameters:{channel:"EMAIL",account:"user@example.org"}`，仅允许 EMAIL/WECHAT 和一个格式有效的账号。宿主显式确认，未声明却附参数、未知技能、参数缺失均拒绝，避免越权外发。创建订单冻结动作、账号、本人好汉与期限（次日同一时刻和结束日截止取早），不从检索内容推导。已存在的自动订单表先应用 `agent-quick-tool-order-result-action-upgrade.sql`，历史行 NULL 不发送；新建用更新后 v1。`ToolOrderAutoAcceptance` 在原始首轮唯一成果提交后、提交验收前执行订单声明的技能，核对身份、任务、成果与摘要；受理后才继续，失败或不明不自动验收。无声明不调用。定向覆盖 FixedOrderExecutionTest、ToolScheduleTest、MessageSendSkillTest。

### 消息发送技能 message-send 2.0.0（2026-12-15）

定时事项以用户确认的渠道、账号和技能快照为准，仅 EMAIL/WECHAT。仅新建的零文自动订单 `result_action.protocol=runtime-v1` 参与，历史未决先排空，不转换或重放。首次周期窗口从触发时间回溯一个配置周期，后续从上次触发算起；单次任务从创建算起。自动验收登记原始唯一成果引用，不复制正文或创建消息、制片队列。模型不能指定收件人，原件、身份绑定、技能安装、宿主、期限及会话均须有效。只在本人已认证 Runtime 执行，保留视频明确授权及微信好友校验。

v1 POST `/internal/agent/executions/messages/take`（installationId、packageSha256、operation）operation=null 时直接锁定并复核原订单、一次性返回 [] 或 `{operation,channel,account,title,content,expiresAt,claim}` 数组，`r:` 前缀的不透明 claim 绑定会话；`/finish` 回传 operation、claim、status。发送中断或超时不重发，只有 ACCEPTED 继续验收，不表示已读。独立密议的模型自选收件别名仍须已验证授权和限流，沿执行租约和 `business/message-send/commit|receipt`，仅能领取指定 operation。不记录收件人或正文到日志。回归 NativeMessageMySqlTest、MessageSendSkillTest、ToolScheduleTest、FixedOrderExecutionTest、native-message.test.mjs。


### 兵工坊待完善草稿（2026-12-14，需先应用 agent-quick-tool-idea-v1.sql）
沿 `interface-standard.md` 1.4 和本人 JWT 范围。`POST /agent/my-tools/ideas` 发送 `Idempotency-Key`（16–128 位字母数字、连字符或下划线，Web UUID）与 `{"protocolVersion":1,"requestId":"idea","data":{"title":"分账","description":""}}`。标题去首尾空白后 1–80，简介可省略或空、最长 1200；选填 template 为无承办 ID、技能及 execution 的事项模板，仅作素材。成功 data 与本人列表单项一致：`{"code":"t_aaaaaaaaaaaaaaaaaaaaaa","title":"分账","description":"","operation":"idea","published":false,"listed":false,"changed":false}`。同身份同键重试仅返回未变更的原草稿，异参、已变更或删除返回 409，事务内保留摘要与随机码，避免复活已删除工具。

`idea` 不是执行类型，不可试办、发布。仅此状态可用原 `/basics` 清空简介，保留模板。密议 lookup 后以同 code 和 revision 走原 edit 提交完整 code/task，仍走完整校验、版本冲突和显式发布。回归：ExecutionQuickToolsTest、Web hall-armory。未执行生产 DDL。

<a id="mysql-login"></a>
### 第三方登录身份匹配与目录投影（2026-12-14）

`UserServiceImpl.upsert` 的候选查询是多字段 OR，含模糊联系方式和可能不区分大小写的数据库比较。为防误登、错绑，命中多行、已有身份缺 jiacn、微信 OpenID/平台 ID 均无精确匹配或 GitHub ID 不精确匹配时拒绝本次更新；不能拿 LDAP 命中降级授权。MySQL 写入、默认角色或归属失败回滚，不发同步。`UserDirectoryMirror` 发现本地身份已变化、目录候选不唯一或 UID 不同，只跳过投影，避免覆盖他人目录。`LdapUserServiceImpl.createMirror` 只接收系统生成格式的 UID、不接收密码，按 UID 构造 DN；外部目录创建仍分配新 UID。回归：`UserServiceImplTest`、`UserDirectoryMirrorTest`、`MpUserServiceImplTest`、`OauthControllerAccountSecurityTest`。

### 工具 HTTP 下单短时排队（2026-12-14）
正式/草稿共用单进程事务外窗口：5 个下单、每用户 2 个；窗口总量按一页 16 个封顶，至多另等 11 个、每用户 1 个，最多 250ms。用户按租户、客户端、本人隔离；跳过已封顶用户。超限只按原身份、请求摘要读已提交回执，不创建新单；未命中返回 429 TOOL_QUEUE_BUSY。窗口中相同操作未决返回 409 TOOL_SUBMISSION_PENDING，中断 503 TOOL_SUBMISSION_INTERRUPTED，均非未建单证明，保留原键。下单事务仍复查容量、授权、金额及幂等；不涉及定时任务及执行配额。仅 ExecutionQuickToolsTest 与隔离突发场景验证本边界，不是分布式限额。

### 异步取件前的本机占位（2026-12-14）

同一目标的多个下单事务可能同时读到只剩一个位置的旧队列快照。`ToolOrderCapacity` 在创建、分配及扣费之前，合并原队列快照与本 JVM 内同租户、客户端、承办 Agent 的未入队占位，按事项 ID 去重；达到单目标 16 或其中本人 4 时仍返回 `429 TOOL_QUEUE_BUSY`。读取数据库不持有内存锁。失败回滚释放，成功提交后仅保留 2 秒衔接异步建执行记录（29 个已提交结果样本中创建到执行记录 P95 为 1.47 秒），超期按下次准入清除；短时可能保守计入刚完成的事项。既有回执重放不占位。跨 JVM、重启或更长调度延迟不保证硬上限，不改变持久队列、事务、资金与 Runtime 执行配额。回归 `ExecutionQuickToolsTest`：近满、回滚、超时、目标隔离、快照去重和回执重放。

### 通用调度规则（2026-12-14，候选）
`POST /agent/my-schedules/preview` 使用 Q.data `{rule,id?}`（编辑时带本人 id），只读返回 R.data.times，最多五个带偏移的时间。订阅 fields 使用 rule 或原 period/endDate，禁止混用。rule.start 为本地 YYYY-MM-DDTHH:mm，zone 默认 Asia/Shanghai；ONCE、INTERVAL（every 正整数，unit MINUTES/HOURS/DAYS/WEEKS/MONTHS/YEARS）、CALENDAR（后四种 unit、times 数组 HH:mm，周 days=1–7，月/年 days=1–31 或 LAST，年另填 month）。缺日及夏令时缺口跳过，重叠取较早偏移。endDate 含当地当天，或 count 为新规则累计成功创建事项上限（编辑、恢复不重置），都不填为长期。misfire 默认 COALESCE，下一期也已到时 SKIP 才跳过，不消耗次数。拒绝未知规则、handler、无效日期，防止越权或误派单；保存无未来点拒绝。内部 Cron 不开放注册。回归 ScheduleRuleTest、CronScheduleDispatcherTest、ToolScheduleTest、TaskPlanTenantPersistenceTest。旧库先执行 agent-tool-schedule-v2-upgrade.sql，新库只用新版 v1 建表；未切齐执行节点前禁止写新规则。

### 2026-12-15 TaskPlan 明细
任务接口以认证上下文绑定用户、应用、租户，避免代查或改变他人计划；仅新增或改期时拒绝无剩余执行点的启用计划，不重放历史。日历单次扩展超过4096条整笔回滚，避免远期高频请求放大写入，后台每批128条续算。回归：TaskControllerTenantTest、TaskPlanTenantPersistenceTest。

### 视频成果链（2026-12-15，默认关闭）

仅定时零文自动事项的显式 `resultSkill=bilibili-publish` 接受 `{channel,account,publish:"PUBLIC"}`。创建、编辑与恢复须按租户、客户端、本人、好汉及工具发布版本匹配当前已认证会话提交且未过期的 `/internal/agent/executions/videos/bind` 设备登记（领取不登记，心跳不续期），复核当前安装绑定后由服务端补齐并固定 MID。失联或重启未刷新时拒绝操作；旧端传入的 MID 和存量任务 MID 必须与绑定一致，不自动换号。暂停和删除不依赖在线状态。回归见 ToolScheduleTest、NativeMessageMySqlTest。原 `message-send` 不接受额外发布参数。无授权不得以文本替代，原简报是验收标的。主体、发布版本、MID、两项安装和摘要共同限定领取范围。使用 v1 POST `/internal/agent/executions/videos/jobs`（旧端 `/take` 不可领 PREPARING），data 为 `{mid,publicationSha,creator,publisher}`，两项安装均为 `{installationId,packageSha256}`。返回 [] 或一条 `{operation,phase,sourceSha,content,deadline,materialSha,claim}`。QUEUED 仅为兼容的首次执行指令，直接打开已提交原件，只领取一次，agent_video_result 仅登记唯一公开 BV 回执，PREPARING 和 CHECK 不带正文，换领只允许按已知作业查询，不能重复制作或投稿。`seal|public|reject` 各使用 `{selection,operation,claim,materialSha,bvid}`，返回 `{phase}`。seal 将本期素材摘要绑定成只读 CHECK，回执丢失不得重投。只有经原账号、稿件及匿名公开页核验的宿主提供合法 BV 号后才进入 PUBLIC，禁止使用成果中的链接。未公开、跨会话、过期、重复 BV 不发信。消息受理沿原验收流程。验证入口 NativeMessageMySqlTest、native-video.test.mjs。上线前须执行 agent-video-result-v1.sql，独立部署宿主适配器和授权；不可自动升级已有工具。

### 2026-12-16 密议回复增量与跨设备置顶（通用状态存储）

- 仅 `chat.private-inbox.enabled=true` 开启控制器和新投影。无配置时关闭；生产配置启用前，须先独立执行并核验 `chat/jia-chat-mapper/src/main/resources/db/user-stream-state.sql`；不在启动时建表，不补写历史。`GET /chat/capabilities` 的 `privateInbox` 不是身份授权。旧端缺字段不访问新增路由。未开放最小灰度租户路径。
- 复用 `chat_message`、`chat_conversation` 正文及权限。通用 `UserStreamState` 只存索引和偏好，租户、本人、客户端来自认证。`user_stream_receipt` 在流类型、流 ID、代际内按业务根锁下的提交顺序分配正序号；同生产者类型、生产者 ID、事件键或同条目 ID 只计一次。必须在业务事务内写入、以真实可见条目确认，禁止超前或跨代确认。`user_subject_pin` 由作用域、对象类型、对象 ID 区分，取消保留版本防止旧写覆盖。两个表均不存正文、令牌或授权。
- 密议适配使用 CHAT_PRIVATE / 会话 ID / 会话代次，生产者 AGENT / 好汉 ID、事件键为请求 ID、条目为最终消息 ID；置顶为 CHAT_PRIVATE / AGENT / 好汉 ID。未来模块各自定义流、锁与可见性，复用同一存储和并发语义，不允许请求任填类型或越权访问。`ChatPrivateInboxMySqlTest` 覆盖同号不同流、生产者、代次、读者、对象类型隔离。
- `GET /chat/private/inbox` 无参数，返回本人可见的 `{pins,threads}` 增量摘要而非完整名册或全部历史。`pins` 每项 `{agentId,pinned,revision}`，含取消后的版本；`threads` 每项 `{agentId,conversationId,generation,title,throughSequence,messageId,unreadCount,lastActivityAt}`，只含还有未读的位置。除布尔和毫秒时间外均为字符串。按认证租户、本人、客户端、当前可操作非系统好汉、未删除普通私聊同代及真实助手消息筛选；首批只支持一次名册查询完整返回（最多100），不完整时拒绝同步，不将部分计数当作完整结果。
- `POST /chat/private/read` 的协议 data 仅允许 `{conversationId,generation,throughSequence}` 正十进制 long 字符串，拒绝丢精度数字、跨代确认与超前位置；同代会话锁内把该位置及之前置为已读，返回 `{conversationId,generation,readSequence,unreadCount}`，重放不能回退。`POST /chat/private/pin` 仅允许 `{agentId,pinned,expectedRevision}`，目标值为布尔，期望版本为非负十进制 long 字符串；相同目标幂等，不同目标旧版本返回 409 PIN_CHANGED，成功返回对应 pin。非法输入 400 INVALID_PRIVATE_INPUT，无权和不存在统一 404 PRIVATE_UNAVAILABLE。响应不缓存。
- 新回复仅登记同一原生私聊执行的最终已提交消息，正文与文件合计一次，附件独占时取最后一条新附件；同请求或消息冲突回滚，不使用事件重放补数。回归 `ChatPrivateNativeProjectionTest`（任务/取消/文件/正文/代际）、`ChatPrivateInboxMySqlTest`（真实隔离 MySQL 回滚、跨主体与撤权、读位置与版本冲突；名册模拟）。

### 2026-12-16 密议草稿执行约束（执行端准备，尚未开放准入）

- 只有经服务端既有主体、会话代次、执行、run、租约及摘要验证的执行快照根 `privateDraftLimit` 有效。普通存量快照缺该字段沿用原合同；存在但为空、非法、未知操作、附加权限、非本人非私聊、非单个 tool-maker 域技能或其他领域回调均拒绝。请求 payload、附件、参数或自然语言不能赋权。限定回调必须经本人的有效安装与当前技能授权校验，不增加对外路由。
- 限定字段 `code`、正十进制串 `revision`、`draftSha`、`intent`。`DISCUSS` 只读同码同版草稿，不允许全量查找、二维码和提交；`EDIT_DESCRIPTION` 额外冻结非空 `description`（不超过1200字符），只允许同码同版 `edit`。完整文档除简介外与原文相同，非想法还要通过完整文档验证。更新只经原版本 CAS，不可换标题、代码、价格、权限、发布、删除或另建。回读不符抛错回滚。
- 在原执行事务内使用稳定回执槽 `private-draft-edit-v1`，以执行快照及输入摘要防止重放异参。成功后的同参重查不重复写；无变化不升版。现有准入尚不生成此约束，不能据此承诺普通密议已受限。定向 `PrivateDraftLimitTest`、`ExecutionQuickToolsTest`；`PrivateDraftLimitMySqlTest` 使用独占 MySQL、真实草稿与回执 mapper、模拟执行根锁，验证并发重试、回执插入失败整笔回滚、作者抢先编辑、原文不升版。不能代替真实运行时验收。

### 2026-12-16 · 受限草稿准入与结果（候选，默认关闭）

- `chat.private-draft.enabled` 控制新增准入和 `privateDraft` 能力声明。`POST /chat/private/context` 使用原协议 1 信封，业务字段仅 `requestId,agentId,conversationId,content,contextRef,intent`；请求键与 `Idempotency-Key` 一致。`contextRef={kind:TOOL_DRAFT,objectId,version,draftSha}`。`intent={kind:DISCUSS}` 无写授权，或 `intent={kind:EDIT_DESCRIPTION,description}` 且正文必须逐字为「将草稿简介修改为：」加同一简介。只接受文本，不从引用、模型或普通发送推断授权。返回请求、会话、代次及 replay，不把受理当执行成功。
- 对象维度复用 `chat_conversation.conversation_scope_key=subject:TOOL_DRAFT:<code>`，人选另以目标与单人数组核对。新准入锁定本人原稿核对版本及摘要，只冻结当前有效单一制作技能；续发核对锁定的原话头。请求摘要区分真实意图，同键重查校验当前所有权，不按写后版本重算首发证据。普通入口、列表、详情、事件和通用请求/轮次读取不恢复对象会话。`GET /chat/private/context?requestId=…&agentId=…&objectId=…` 再验所有权后仅返回同一轮最终消息，关闭新写不关闭此查询。受限正文不加入普通记忆同步。验证入口 `ChatPrivateNativeAdmissionTest`、`PrivateDraftLimitMySqlTest`；不能据此宣称 Runtime 和生产业务通过。

### 2026-12-17 · 工具可选定时能力

- 沿用 `docs/interface-standard.md` 1.4（e5d48d2688a1d959ae458d9278ee10f41db8e56e）。`POST /agent/my-tools/{code}/draft` 的完整 task 文档可声明 `executionModes:["immediate","scheduled"]`，同时提供 `schedulePersona`，不得含 `resultSkill`。防止把未完成的工具、未知模式或需独立外发授权的操作误作无人值守任务：seed、模式组合不符、缺角色字段或含外发字段返回 400 `INVALID_TOOL_EXECUTION_MODES`。角色非空、自动验收、0 文、文件输出 text/plain 或 text/markdown、非固定执行仍按原定时与执行校验（`INVALID_SCHEDULE_TOOL`、`INVALID_TOOL_EXECUTION` 等）。
- 作者确认单段文字足以独立执行，不依赖附件或交互；服务端不解释作者脚本来推断此能力。未声明时按旧文档办理。`GET /agent/public-tools` 与 `/agent/my-schedules/...` 沿用原接口，声明不替代身份、ACL、唯一角色匹配、发布版本、周期确认和幂等校验，不改存量文档、回执或订单。回归：`ExecutionQuickToolsTest`、`ToolScheduleTest`。

### 2026-12-19 · 当前账号可找回的工具订单与时间快照

- `tool-ux-20261219`，基线 `8d1282e0`，沿用 [统一接口规范 1.4](../interface-standard.md)。`GET /agent/tool-orders` 无 body，需登录；首请求无参数，续页只传单个 `before=<nextCursor>`。HTTP 200 `E0`，`Cache-Control: private, no-store`，`data={items:[{code,taskId,publicationSha,title,phase,createdAt}],serverTime,nextCursor}`。时间均为 Unix 毫秒数；`createdAt` 是订单同事务创建任务的已提交创建回执时间，不是启动执行、最近更新或页面打开时间。`nextCursor` 为不透明字符串或末页 `null`。按创建回执唯一序号倒序，每页至多 20 条候选，读取第 21 条只判断是否可续页。过滤后可少于 20 条甚至为空，只有游标为空才能判定结束。不可用展示重排后的末项自行构造游标。
- 不接受调用方指定身份。按可信环境 tenant、认证 client、owner 和付款人 sub（含 0 文）在排序、分页和游标定位前隔离；使用已公开创建回执的随机操作标识定位，不返回全局序号。无登录 401，身份不完整或业务域不符 403；未知或重复查询参数 400 `INVALID_TOOL_HISTORY_QUERY`；游标格式错误、不存在或非本人均为 400 `INVALID_TOOL_HISTORY_CURSOR`，不揭示归属。列表不含输入、文件、会话、Agent、付款人、脚本或执行指令。
- `tool-ux-v2-1219`：列表增加 `readOnly`，同版本即时工具按原任务、幂等键、作用域及发布摘要恢复。其他版本（含下架或不能证明来源的旧单）只在本人已验收、原任务受理与提交绑定完整时列为“历史成果”，不推断原工具名和发布状态。`GET /agent/tool-orders/{code}/{taskId}` 同样核对身份，`readOnly:true` 仅附 `history:{title,conversationId,acceptedOutputId,acceptedHash}`，不执行任何工具代码。原目录中文件 ID、摘要必须同时匹配，仍由原下载端点鉴权。无有效回执或缺失验收证据不推断成功。
- 仅当前发布版本的详情可附 `inputRefs:[{fileId,version}]`（版本为十进制字符串），依据创建回执、原任务有效 INPUT 关联、本人有效文件与原固定版本；缺任一项不恢复。SDK 通过 `materials.watch` 仅提供临时句柄，`historyInputs` 不是编辑或下载授权，`hostUi` 仅标识平台展示职责。恢复、查看均不触发提交、支付或再次验收。
- `GET /agent/tool-orders/{code}/{taskId}/events` 原 `task.activity` 增量字段：`data.serverTime` 在业务去重后生成；有可信创建回执才附 `data.createdAt`，`data.recoverable` 按当前快照与列表相同规则判定，非永久保证。`phase` 沿用 `QUEUED/RUNNING/WAITING_PROVIDER/RESULT_READY/ACCEPTING/ACCEPTED/ACCEPT_FAILED/FAILED/CANCELLED`。旧消费者可忽略新增字段，旧服务无字段时不推断可找回或耗时。SDK `tasks.watch` 保留 `status`，已确认当前订单可带 `phase`、`connection`、`timing:{createdAt,serverTime}`、`canLeave`，这些是展示提示，不替代授权。回归：`ExecutionQuickToolsTest`、`ToolOrderHistoryMySqlTest`。

### 公开目录续读（2026-12-20）
GET `/agent/public-tools` 不传分页参数保持旧数组。传 `pageSize`（1–50，续页省略默认 50）或 `cursor` 时 data 为 `{items:[{code,title}],nextCursor,hasMore}`。首屏以 `pageSize=50` 请求，后页原样回传 nextCursor；仅 listed 且有正式发布快照可见。按更新时间倒序、同毫秒编码升序，额外读取一行判断终页，末页 nextCursor 为空。重复分页参数、越界页长、非法时间或编码返回 400 INVALID_CATALOG_PAGE，避免无界查询与失效游标回绕。非快照读取，更新移至首屏的项目刷新可见。ExecutionQuickToolsTest / ToolOrderHistoryMySqlTest 验证。
