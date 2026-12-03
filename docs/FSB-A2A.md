# Qiqi → FSB A2A 接入

## 当前交付边界

这是开发中的接入适配，不是已部署或功能完整的验收声明。保留 AgentScope core 2.0.3、Spring Boot 3.5.6、Java 21，使用公司 `com.middleware.agent` A2A server / nacos 2.0.1；线协议是 A2A 1.0 JSONRPC。未启用 A2A 时原演示模式不变。

本地已覆盖：实际应用启动、标准 Agent Card、WAT 解析与调用方白名单、用户权限映射、正文流、工具脱敏快照、计划确认与同任务续跑、取消与会话释放，以及 A2A 模式下 REST 鉴权。协议测试使用真实公司 SDK 和脚本化 agent，不等同于真实模型、企业身份服务或线上数据验证。

## A2UI 图表输出（2026-10-20）

FSB 测试环境的分享示例已验证工具输出可渲染 A2UI；Qiqi 的 A2A 通道改为同时输出标准 `application/a2ui+json` Data Part，其 `data` 为顶层含 `a2ui_operations` 的对象。Agent Card 声明该输出媒体类型。使用文档约定的 `v0.9` 和本地 `fsb.basic` 目录，每张图依次创建 surface、更新扁平组件、替换根数据模型。现有正文、查询证据、Markdown 图表/数据表及可选报告文件继续保留，不能将 JSON 或图片地址写入正文来代替 Data Part。

图表来自当前已验证用户的完整 ChartArtifactStore 产物，沿用真实 queryId、分类顺序和数值；不从展示快照的截断数组或模型自由文本重建数据，不发送私有 `/api/charts` 链接、图片 base64、SQL、原始工具结果或推理。支持柱状图、横向柱状图、折线图和饼图；横向方向仅通过本地构造的声明式轴配置覆盖，不转发任意 ECharts option。

按 FSB 约定限制每轮最多 8 张图、每图最多 6 个系列/60 个分类、饼图最多 12 片、每个数据模型 16 KiB、整个操作包 64 KiB，文本最多 2000 字符。超限或存在缺失点时保留完整报告并解释未生成内嵌图，不截断、不补零。仅最终分析结果发布结构化图表；普通问候、暂停、停止或失败路径不会凭空发布成功图表。

公司 SDK 2.0.1 不保留普通 DataBlock，因此沿用输出适配方式：仅为服务端生成的安全载荷附带进程内校验标记，在既有 WAT 和任务属主校验之后转换为 Data Part。入站剥除同名标记，所有出站响应移除内部载荷/校验标记。流式最终 artifact、GetTask 和阻塞 Message 使用同一载荷；报告文件开关不影响 A2UI 输出。任务隔离、确认续跑和权限策略保持原有约束。

离线验收：用 JDK 21、Maven 3.9+ 运行 `QiqiA2aChartA2uiTest`、`QiqiA2aA2uiBridgeTest` 和 `QiqiA2aA2uiWireTest`，再用 FSB 的 Python 环境运行 `devtools/verify_fsb_a2ui_contract.py target/a2ui-wire-fixtures/stream-and-task.json`。真实公司 SDK 的合成数据测试覆盖四种图、报告共存、历史一致性、阻塞调用和跨用户拒绝；跨语言校验使用 FSB 已安装的 protobuf 类型，不连接模型、业务库或线上服务。这些检查不能替代部署后从 FSB 外部专家对话查看图表及刷新/分享回放的 UI 验收，也不表示图表点击回传已经接通。

待完成：附件真实环境联调、计划详情实际 UI 验收与修改反馈、工具/计划/图表/证据的前端完整展示、受保护产出物下载、分析模式开关、FSB 主动取消到远端 Task 的端到端链路、真实 Registry 注册和 FSB 同步。当前 HITL 为 LOCAL，只允许单节点部署；进程重启和多副本恢复没有保证。

## 认证与隔离

调用 `/a2a` 必须带 `Authorization: Bearer <WAT>`。服务端向身份服务 `/tokens/wat/info` 校验，信任已验证的 agentId / userId，不信任消息 metadata 或 `X-Qiqi-User` 声明的身份。单 Agent 场景使用云工单签发的 Qiqi `identityId` / `identitySecret`，按身份服务 3.9 节以 `Authorization: Secret <base64url(identityId)>.<base64url(identitySecret)>` 查询 WAT；同一凭据也用于 Nacos 注册，不需要 FSB 的平台根密钥。仅在 Qiqi 没有 Agent 身份凭据、明确采用平台模式时，才使用自身的 `QIQI_WAT_PLATFORM_ID` / `QIQI_WAT_PLATFORM_KEY` 签名；缺少凭据时校验明确失败。调用方必须在明确白名单内，用户必须映射到 Qiqi 中启用的身份和数据权限。FSB 用户直接与外部专家对话时，文档中的 WAT 调用方 Agent ID 为 `fsb:0`，真实环境仍须核对签发结果。默认禁止将所有企业用户统一映射为 admin；仅可在明确授权、限定调用方和范围的临时联调实例中配置此例外，并在正式部署前撤销。

启用 A2A 后，`/api/**` 同样要求 WAT，认证过滤器覆盖客户端提交的演示用户名；`/api/settings/**` 禁止远程访问。原静态演示 UI 不自动取得 WAT，因此在 A2A 模式下不能直接沿用演示用户名访问 API。建议将 A2A 部署与演示部署分开。静态页面可公开读取，业务数据仍经认证。

运行会话由已验证的调用方和 A2A context 派生，隔离不同调用方与原生 UI。模型工具继续使用 Qiqi 原有权限校验、只读 SQL 策略、执行取消与计划门禁。

## 配置清单

密钥仅由部署环境或密钥管理服务注入，不提交到仓库、不放到 URL、不复制到聊天。

| 配置 | 用途 |
| --- | --- |
| `QIQI_A2A_ENABLED=true` | 启用服务及 REST 认证保护 |
| `QIQI_A2A_NAME` | 必须与身份申请时下发的 Agent 名称一致；平台模式遵守平台命名规则 |
| `QIQI_A2A_PUBLIC_URL` | FSB 后端可达的绝对 http(s) 地址，路径固定 `/a2a`；不是浏览器 localhost |
| `QIQI_WAT_BASE_URL` | WAT 签发方所在环境的身份服务地址；FSB 生产环境使用 `http://agent-identity.qsm.qiyi.middle`，不能沿用测试身份服务地址 |
| `QIQI_WAT_PLATFORM_ID` / `QIQI_WAT_PLATFORM_KEY` | 可选的平台根密钥鉴权，单 Agent 使用下方身份凭据时不需要；不可借用 FSB 的凭据 |
| `QIQI_A2A_TRUSTED_AGENT_IDS` | 获准代理调用 Qiqi 的 FSB Agent 身份 ID 列表；FSB 直接对话文档给出 `fsb:0`，以实测为准 |
| `qiqi.a2a.wat.user-mappings` | 企业 WAT 用户 ID 与本地权限账户不同时的显式映射；仅在明确授权时可使用调用方限定的 `{"[fsb:0:*]":"admin"}` 作为该调用方所有 WAT 用户的兜底映射（Spring 配置键需方括号保留 `:` 与 `*`，绑定后实际键为 `fsb:0:*`）。精确用户映射优先。此配置授予 Qiqi `ALL` 数据范围，不能作为默认值 |
| `QIQI_A2A_NACOS_ENABLED=true` | 应用就绪后注册 Card 与动态 Endpoint；开发验证默认 false |
| `QIQI_NACOS_SERVER_ADDR` | 对应环境 Nacos 地址 |
| `QIQI_A2A_IDENTITY_ID` / `QIQI_A2A_IDENTITY_SECRET` | Qiqi 的 Agent 身份；用于 WAT 查询 Secret 鉴权，启用 Nacos 时也分别作为 username/password，namespace 为 public |
| `QIQI_STORAGE_DIR` | 单节点专用持久目录；不能以共享目录代替分布式锁与持久 HITL |

模型、数据库、图表 MCP、联网搜索与 HyperFrames 等仍使用原项目配置与启用门槛。A2A 不赋予额外数据权限，也不会自动启用这些外部能力。

## FSB 侧兼容契约

### 当前约束：不修改 FSB 原有代码

以 FSB 仓库原版（HEAD）消费行为为基准，不以此前本地未提交的 FSB 适配补丁作为接入前提。下面区分 Qiqi 已有协议能力和原版 FSB 实际可消费的能力；不能因单侧测试通过就宣称完整接入。

- 确认续跑：公司 SDK 首帧会回放旧的 INPUT_REQUIRED Task，而原版 FSB 遇到任何此状态都会停止读取。Qiqi 出站层 `QiqiA2aResumeStream` 仅去掉续跑响应首帧、同 task/context 且同旧 handoff 的 Task 快照。错误、新 handoff、新状态更新和后续帧均保留；不改 Task 存储、权限验证或确认语义。真实 SDK 传输测试覆盖续跑完成以及续跑再次要求确认。
- 附件：原版 FSB 后端拒绝结构化附件，前端将附件下载链接拼入文本。下面的内联文件能力是 Qiqi 已支持的标准协议能力，不代表原版 FSB 已能发送。链接下载的可信来源、鉴权和用户隔离尚未落实，不允许直接抓取模型或用户提供的任意 URL。
- 正文：原版 FSB 对各帧正文 trim 后追加，并用换行拼接历史正文，不解释 artifact 替换语义。`devtools/probe_fsb_text_contract.py <fsb-console-api路径>` 读取原版 HEAD 函数并用实际 Python SDK 响应对象复现：`Hello`、空格、`world` 显示为 `Helloworld`，历史为 `Hello\nworld`；最终快照又被重复追加。只去掉最终快照不能解决空白和历史问题。多片直接拼接与插入换行不能同时逐字等于相同正文，因此不能承诺只改 Qiqi 就同时保留连续正文流与历史一致性。已向用户说明，等待选择：评审 FSB 通用消费修复（未授权实施），或接受正文完成后整段显示（尚未授权降级）。当前保留原流式输出，不将任一取舍默认为已批准。
- 注册：已由 Qiqi 发布侧 `QiqiA2aNacosCardAdapter` 为 SDK 2.0.1 转换后缺失类型的 `wat` bearer/WAT 声明补齐 `type: http`，不改原 Card、不改 FSB、不移除鉴权。通过实际公司注册 SDK 调用链（Nacos 客户端为 mock）导出最终发布 JSON，并以原版 FSB HEAD 的 `_parse_card` 和其已安装 Python A2A SDK 验证地址、协议、鉴权声明、技能与输入类型。此前缺类型的卡片可解析但会得到空鉴权声明；不能将“解析没报错”当作完整契约通过。2026-10-12 使用用户提供的 Agent 身份在文档所列 Nacos `public` 命名空间发布 `qiqi-assistant::0.1.0`，控制台已显示 Card 和 1 个健康的临时 Endpoint `10.2.131.230:18080/a2a`。该地址仅是本机 WLAN 临时联调地址，电脑停机、IP 变化或 FSB 后端无法路由时即不可用；AI Registry 同步、FSB 后端可达性及真实 WAT 用户调用仍未验收。
- 计划详情：Qiqi 使用公司 SDK 的 `ToolUseBlock.content` 生成现有 pending-tool `prompt`，包含指标、维度、时间范围、数据表、假设、章节和交付物，仅投影已知公共字段。工具参数、ID、确认语义保持不变；不改 FSB。超过 32768 字符的说明明确失败，不截断后让用户批准看不全的计划。Runner、真实 SDK 传输（含同 Task 续跑和新确认）及原版 FSB 的 public HITL 数据转换均已离线验证。FSB 现有卡片采用普通文本显示，非原生 Qiqi 计划控件；视觉与真实执行验收未完成。
- 卡片内修改反馈、图表/证据/受保护产出物、主动取消仍须逐项验证现有 FSB 入口能否承载；需要 FSB 变更时先报告，由用户决定。

### Qiqi 已实现的标准能力及此前扩展验证（不是原版 FSB 验收）

以下涉及 FSB 的扩展行为来自此前未提交的本地实验补丁，均不作为当前“不改 FSB”接入方案的前提。

附件支持标准 A2A 1.0 `raw` / `filename` / `mediaType` 文件分片：每轮最多 2 个 CSV/XLSX/XLS、每个 2 MiB，CSV 必须 UTF-8。FSB 根据当前用户及会话的上传记录取回真实文件内容，不使用客户端提供的下载地址；Qiqi 不抓取远程 URL。公司 SDK 2.0.1 默认解析器丢弃非媒体文件，因此 `QiqiA2aFileBridge` 将经过边界校验的文件保留在本次请求 metadata 中，由鉴权后的 runner 写入原生用户/会话隔离文件库，再转换为文件 ID 和表结构描述供 `analyze_file` 使用；不会把 base64 传给模型或放进公开 Task 历史。外部请求中的内部文件 envelope 会被清除重建。计划确认续跑不能新增附件，原有文件仍在相同运行会话中可用。

FSB 从 AI Registry 获取专家列表、从 Nacos 获取 Card，创建外部专家；不是人工填写 URL 导入。FSB 后端取得当前用户 WAT 后直连 Qiqi，Nacos 不是数据流代理。

HTTP Card 使用 SDK protobuf JSON 序列化，不能直接用 Jackson 序列化 Java record。公司 Nacos 转换器输出传统连接字段，原版 FSB 支持这些连接字段。曾使用 FSB 本地补丁兼容丢失的 bearer 类型标记，现在已改为 Qiqi 发布侧补齐，不再依赖该 FSB 补丁。发布仍沿用公司 SDK 的注册及 endpoint 生命周期，注册开关默认关闭。

最终 artifact 可携带完整正文快照，FSB 按 artifact ID 和 append 标志聚合，通过 `text_snapshot` 替换前端正文，不能重复追加。执行快照 data part 类型为 `qiqi.execution.v1`，内容来自 Qiqi 的公开脱敏 ExecutionJournal，不发送原始思考链。

确认续跑可能首先回放旧暂停 Task，FSB 只能忽略首个匹配旧 handoff 的回放，不能吞掉后续新暂停。resumeToken 只留在 FSB 服务端会话 meta，不发给浏览器或写进公开助手消息。

## 不改 FSB 时的剩余能力边界

本表基于原版 FSB HEAD 源码和当前 Qiqi，不把此前 FSB 工作区中的未提交适配当作线上能力，也不把协议单测当作用户端验收。

| 功能 | 当前证据 | 仍需解决的边界 |
| --- | --- | --- |
| 连续正文与历史一致 | FSB `external_a2a_service.py` 每片 trim，实时直接追加、历史换行拼接，不处理替换快照 | 等待用户决定通用消费修复评审或一次性正文显示；未默认降级 |
| CSV/Excel 输入 | FSB `buildSessionRoundRequest.ts` 不发送 A2A 结构化附件，`chat.py` 拒绝该字段；Qiqi 内联文件已有隔离存储 | 需要可信、用户/会话受限的文件传递契约；不能把提示词中的下载 URL 当作所有权证明 |
| 图表与证据下载 | Qiqi `/api/charts/*`、`/api/evidence/*` 要求 WAT；FSB `artifact_download_proxy.py` 不给远端附加 WAT，`files.py` 的登录校验只保护代理入口 | 现有代理不能代替 Qiqi 鉴权。必须确定受控代理或用户认证入口；不将私有图表改为公开、不把 WAT 放到链接中。相对 `/api/charts/...` 还需正确的目标地址映射 |
| 修改计划反馈 | FSB HITL 决策只有 tool ID 和 approved；续跑将 question 改写为固定控制文本；前端卡片只有同意/拒绝 | 现有卡片不传修改说明。拒绝后新一轮补充要求是待验证的替代交互，不等于已支持卡片内编辑 |
| 分析模式与联网开关 | Qiqi 从 request metadata.qiqi 读取 analysisMode/online；原版 FSB 只提供 userId 和 HITL 元数据 | 默认 AUTO、联网关闭可运行；每轮模式切换缺少入口。文本命令或统一选项透传需要确认交互，不宣称当前已支持 |
| 主动停止 | 新增公司 SDK + WebFlux 脚本化 runner 契约测试：取消 SSE 订阅后，GetTask 仍为 WORKING，stop 未调用；显式 CancelTask 才触发 stop。原版 FSB 仅取消 asyncio 请求、关闭客户端，没有 CancelTask 调用 | Qiqi 已补齐取消终止事件，防止停止回调导致的空完成被 SDK 误记为 FAILED；runner 回归验证中断与会话释放，SDK 契约验证 CANCELED 状态。真实 FSB 按钮到模型/SQL 的链路仍缺少证明；不能将断流或 UI 停止动画当作取消成功，也不默认让所有断线都取消后台任务 |
| 工具执行与报告完整展示 | Qiqi 发布脱敏 `qiqi.execution.v1` 数据，原版 FSB 服务主要提取 text | 现有 FSB 不会自动变成 Qiqi 工作台。Markdown 内容与原生工具时间线不是同一能力，完整展示仍待定义及验证 |
| 真实注册与权限验证 | 本地卡片及协议契约测试已通过；尚无目标环境可达地址、真实身份凭据与用户映射验证 | 需要 FSB 测试后端到单机的网络路径、负责人批准的身份配置和实测，不主动开公网隧道或部署 |

本次复查还修复了失败恢复顺序：确认说明先校验，再落库 pending 计划。过长计划不会留下一张从未发布却阻断后续会话的待确认记录，回归测试覆盖失败后同会话重试。

后续实施需要用户确认正文策略（通用 FSB 消费修复评审，或接受正文完成后一次显示）以及 FSB 测试入口/单机内网可达性；真实身份凭据通过环境安全配置，不粘贴到聊天。未授权修改 FSB、未授权开放公网、未批准功能降级时，不以这些假设继续推进，也不把离线测试计为完整接入。

## 联调验收顺序

离线卡片校验：先运行 `QiqiA2aApplicationTest`，再使用 FSB 的 Python 环境运行 `devtools/verify_fsb_card_contract.py --fsb-repo <fsb-console-api路径>`，把 `target/a2a-card-nacos.json` 以 UTF-8 从 stdin 输入。脚本只读取 FSB HEAD 的纯解析函数，不导入应用配置、不连接远程服务、不修改 FSB。`target/a2a-card-nacos-sdk.json` 是未适配的对照样本，应该因 WAT 类型丢失而失败。此检查不代表真实环境注册成功。

离线计划确认校验：运行 `QiqiA2aTransportTest` 后，把 `target/a2a-plan-handoff.json` 以 UTF-8 从 stdin 输入 `devtools/verify_fsb_plan_contract.py <fsb-console-api路径>`。使用 FSB Python 环境，读取 HEAD 的纯 HITL 模块，验证卡片说明保留计划字段、同意/拒绝编码及公开数据不含续跑 token。没有连接远程环境或启动 FSB UI。

1. 明确目标环境、服务可达地址、注册身份、FSB 调用方身份以及测试用户的权限映射。
2. 在 Nacos 注册关闭状态启动，检查 `/.well-known/agent-card.json`；缺失/伪造 WAT 访问业务入口必须拒绝。
3. 使用真实用户 WAT 验证权限分区，不得仅测试 admin；验证调用方白名单和跨用户任务隔离。当前临时实例若启用 `{"[fsb:0:*]":"admin"}`，只能验收联通与调用，不能视作权限分区验收。
4. 获授权后启用注册，确认 Registry 名称、Nacos Card、动态 Endpoint 和网络可达性，再由 FSB 外部专家页面触发同步。
5. 从 FSB 实测多轮分析、计划确认/拒绝、失败、取消、附件、图表、证据及历史回放；未完成项不可标为验收通过。
6. 验证单节点重启时的明确失效提示；多副本或跨重启 HITL 需要先实现持久任务与协调存储。

生产发布和远程数据权限配置由负责人按各仓流程执行，本适配不自动部署或修改远程业务库。
