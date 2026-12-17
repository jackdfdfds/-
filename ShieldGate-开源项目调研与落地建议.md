# ShieldGate 开源项目调研与落地建议

2026-12-16 · 面向 Java 后端求职作品 · 技术选型与可行性验证

**建议做，第一版聚焦一条能现场复现的业务链路。** 以部门工单助手为例，用户输入联系方式和工单号，上游模型只能看到假名。模型分片返回假名，授权用户能连续看到还原后的文本。工具只允许查询本部门工单，即使模型选错工具，服务端也拒绝执行。上游中途断流，网关仍能解释这次调用如何计费。

最有说服力的演示是让同一个模拟上游按预定位置切片，现场切换逐片替换、整段还原和有界增量还原，再展示断流与越权测试。**已有开源实现覆盖这些思路，个人贡献可以落在 Java 实现、故障处理和可复现的对照实验上。**

GitHub 已有同类项目 [SamruddhiKarade/ShieldGate](https://github.com/SamruddhiKarade/ShieldGate)。可以保留展示名，公开仓库建议用 `shieldgate-webflux`，简历附自己的仓库和测试报告。尚未核查商标或名称唯一性。

## 1. 最值得读的五个仓库

按建议阅读顺序排列。下面五个项目仓库标注的许可均为 Apache-2.0。源码链接固定到调研时的提交。结论只针对相应版本和代码路径，未部署这些项目。

| 项目与定位 | 直接打开的源码 | 借鉴点及边界 |
| --- | --- | --- |
| [JAiRouter](https://github.com/Lincoln-cn/JAiRouter) · Java 可逆脱敏对照 | [ReversiblePiiService](https://github.com/Lincoln-cn/JAiRouter/blob/20166ad4061f5647f50238c8e84d6643e4092d48/src/main/java/org/unreal/modelrouter/pii/ReversiblePiiService.java#L154-L181) · [detokenizeChunk](https://github.com/Lincoln-cn/JAiRouter/blob/20166ad4061f5647f50238c8e84d6643e4092d48/src/main/java/org/unreal/modelrouter/router/adapter/processor/StreamingRequestProcessor.java#L1752-L1792) | 同一次请求使用独立映射，流开始时预取，逐片还原不查库。源码明确说明跨块占位符会保留。这正好给出一个可以复现的边界条件。 |
| [LLM-Shield-Proxy](https://github.com/ninadphalak/LLM-Shield-Proxy) · Python 增量还原 | [保留多长的尾部](https://github.com/ninadphalak/LLM-Shield-Proxy/blob/4ccbf65a8412a66e615ccdab7e1ec667c0760ed8/llm_shield_proxy/streaming/streaming.py#L680-L715) · [分片测试策略](https://github.com/ninadphalak/LLM-Shield-Proxy/blob/4ccbf65a8412a66e615ccdab7e1ec667c0760ed8/chunk-invariance/chunk_invariance/strategies.py) | 只保留仍可能属于占位符的尾部。借鉴独立通道、缓存上限和“任意切分后结果一致”的测试思路。移植到 Java 时可以先限定占位符有明确结束符。 |
| [spring-llm-gateway](https://github.com/dockndevai/spring-llm-gateway) · 技术栈最接近的转发示例 | [配额预占与结算](https://github.com/dockndevai/spring-llm-gateway/blob/8f3029236c7157795d8b858d3b537184e92699b1/spring-llm-gateway-core/src/main/java/io/github/dockndevai/gateway/filter/LlmQuotaGatewayFilterFactory.java#L63-L109) · [流式计量](https://github.com/dockndevai/spring-llm-gateway/blob/8f3029236c7157795d8b858d3b537184e92699b1/spring-llm-gateway-core/src/main/java/io/github/dockndevai/gateway/filter/LlmMeteringGlobalFilter.java#L74-L125) · [Redis 桶](https://github.com/dockndevai/spring-llm-gateway/blob/8f3029236c7157795d8b858d3b537184e92699b1/spring-llm-gateway-core/src/main/java/io/github/dockndevai/gateway/quota/RedisTokenBucket.java#L73-L95) | Java 21、SCG WebFlux，分别覆盖 `writeWith` 和 `writeAndFlushWith`。示例基于 Boot 3.5，按字符数量估算输入，Redis 失败时放行。这些决策需要按中文和公网场景重做。 |
| [Spring AI Privacy Guardrails](https://github.com/ultramancode/spring-ai-privacy-guardrails) · Spring AI 隐私与授权 | [输入 Advisor](https://github.com/ultramancode/spring-ai-privacy-guardrails/blob/e0657c9e7dce6a3ec89a1f1b270545f1898400d4/spring-ai-privacy-guardrails-spring-ai/src/main/java/io/github/ultramancode/springai/privacy/springai/PrivacyInputAdvisor.java#L38-L55) · [工具包装器](https://github.com/ultramancode/spring-ai-privacy-guardrails/blob/e0657c9e7dce6a3ec89a1f1b270545f1898400d4/spring-ai-privacy-guardrails-spring-ai/src/main/java/io/github/ultramancode/springai/privacy/springai/PrivacyToolCallbackWrapper.java#L75-L123) · [输出缓冲](https://github.com/ultramancode/spring-ai-privacy-guardrails/blob/e0657c9e7dce6a3ec89a1f1b270545f1898400d4/spring-ai-privacy-guardrails-spring-ai/src/main/java/io/github/ultramancode/springai/privacy/springai/PrivacyOutputAdvisor.java#L256-L289) | 请求级假名化、按工具决定哪些字段可以恢复、工具结果再次脱敏。启用[最终输出保护](https://ultramancode.github.io/spring-ai-privacy-guardrails/privacy/#output-policy-and-streaming)时会缓冲完整响应。增量还原已知标记无需等待全文，但不保证发现所有新生成的隐私数据。 |
| [Spring AI Community MCP Security](https://github.com/spring-ai-community/mcp-security) · Java MCP 认证 | [工具服务端](https://github.com/spring-ai-community/mcp-security/blob/3a834ed01c84e028de33a9dd7622e7b8427615bb/samples/integration-tests/src/test/java/org/springaicommunity/mcp/security/tests/streamable/sync/server/StreamableHttpMcpServerToolsSecured.java) · [鉴权集成测试](https://github.com/spring-ai-community/mcp-security/blob/3a834ed01c84e028de33a9dd7622e7b8427615bb/samples/integration-tests/src/test/java/org/springaicommunity/mcp/security/tests/streamable/sync/httpclient/StreamableHttpToolsSecuredTests.java#L96-L125) | 观察工具可见、匿名调用被拒、携带令牌成功三个场景。将它扩展为跨部门、参数超限和权限撤销测试。社区库，按其兼容表选和 Spring AI 对应的版本。 |

### 按问题查阅的补充实现

- **网络分片**可看 Higress 的 [SSE 组帧器](https://github.com/higress-group/higress/blob/6bfed3cca17398308f2ffda19337a876aa5520af/plugins/wasm-go/extensions/ai-token-ratelimit/sse_framer.go#L21-L134)和[切片测试](https://github.com/higress-group/higress/blob/6bfed3cca17398308f2ffda19337a876aa5520af/plugins/wasm-go/extensions/ai-token-ratelimit/response_test.go#L200-L247)。同为 Java 的 Apache ShenYu [PII 插件](https://github.com/apache/shenyu/blob/c3122d03d2e13b57da7a661d8491adc3a5e8ad32/shenyu-plugin/shenyu-plugin-ai/shenyu-plugin-ai-pii/src/main/java/org/apache/shenyu/plugin/ai/pii/PiiDetectionPlugin.java#L293-L305)在启用响应扫描时对流式请求选择拒绝或告警并跳过，适合参考如何定义不支持的协议。
- **额度一致性**可看 [CostGuard 的 RedisBudgetStore](https://github.com/zhoubiao188/llm-cost-guard/blob/50ce780390ae797673909f044dfab70d46cd6a19/gateway/src/main/java/io/costguard/gateway/budget/RedisBudgetStore.java) 和 [SseUsageCollector](https://github.com/zhoubiao188/llm-cost-guard/blob/50ce780390ae797673909f044dfab70d46cd6a19/gateway/src/main/java/io/costguard/gateway/cost/SseUsageCollector.java)。它以金额做预算，预占、结算、释放的状态转换可以迁移到 Token 额度。再对照 [LiteLLM 的中断处理](https://github.com/BerriAI/litellm/blob/8280f5501a768b78f6ed2d76d4b70fd9b777ab70/litellm/proxy/hooks/parallel_request_limiter_v3.py#L1701-L1724)。
- **整段还原基线**可看 [LiteLLM 的 Presidio hook](https://github.com/BerriAI/litellm/blob/8280f5501a768b78f6ed2d76d4b70fd9b777ab70/litellm/proxy/guardrails/guardrail_hooks/presidio.py#L2032-L2100)。仅指 `output_parse_pii=True` 下纯 `ModelResponseStream` 的 Chat 分支，字节流及 Responses 另有处理。LiteLLM 的[企业目录许可单列](https://github.com/BerriAI/litellm/blob/8280f5501a768b78f6ed2d76d4b70fd9b777ab70/LICENSE)。
- **工具可见性与调用权限**可对照 FastMCP 的 [on_list_tools 和 on_call_tool](https://github.com/PrefectHQ/fastmcp/blob/8d15b872add93fae53df97e6407d602b34a32e55/fastmcp_slim/fastmcp/server/middleware/authorization.py#L272-L345)。Java 版可用 Spring Security 和 ToolCallback 实现，不必增加第二套 MCP 框架。

借鉴代码时，记录上游提交、修改范围并遵守对应 LICENSE 与 NOTICE 条款。简历中分清上游库提供的能力和自己实现的部分。

## 2. 在本机复现跨分片问题

[ChunkRestoreProbe.java](research/ChunkRestoreProbe.java) 是一个独立的 Java 文本实验，无需 API Key、Redis 或模型。它比较自行编写的三种处理方式，未调用上述仓库的代码。在项目根目录的 PowerShell 执行以下命令。

```powershell
& (Join-Path $env:JAVA_HOME 'bin\java.exe') '-Dfile.encoding=UTF-8' '.\research\ChunkRestoreProbe.java'
```

用 `[PII_1] → 林同学` 和 `[PII_2] → 实验室` 作为测试映射。上游先发 `收件人[PI`，再发 `I_1]，请确认`。三种方式的区别可以直接观察。

| 方式 | 第一片到达后能展示的内容 | 收齐后的结果 |
| --- | --- | --- |
| 每片独立替换 | `收件人[PI` | `收件人[PII_1]，请确认` |
| 整段拼接后替换 | 等待流结束 | `收件人林同学，请确认` |
| 只保留未确定的前缀 | `收件人`，暂存 `[PI` | `收件人林同学，请确认` |

**本地结果**（Windows，JDK 18.0.2.1）

- 对这句 14 字符的文本逐一尝试全部 13 个单切点，逐片替换失败 6 次，恰好对应占位符内部的 6 个位置。这种人为选取的样本不能推断真实漏还原率。
- 对 8 条短文本枚举全部 **33,368 种分片组合**，增量结果与整段替换结果有 **0 处差异**。包含相邻标记、重复标记、错误前缀后紧跟有效标记、未知标记、正常结束时残缺的标记及纯中文。额外验证了提前输出、空片和两个交错请求使用不同映射。
- 标记长 7 个字符，实测每步结束时最多暂留 **6 个字符**。该数值只计算匹配器的未决尾部，不包含字典、当前输入、事件帧或输出缓存。本实验没有测 TTFT、真实网络字节、模型改写、并发或注入识别。

实验用短标记方便肉眼确认，生产实现应换成请求内随机且不可猜的标记，只对本请求、当前接收者有权查看的精确匹配做还原。遇到模型改写或未知标记，保留假名或安全遮盖，禁止模糊匹配。已输出的明文不递归替换，也不写入共享缓存、日志或追踪标签。

## 3. 推荐架构与四个交付阶段

**先划清路由职责。** [Spring Cloud Gateway 的 Netty 写回过滤器](https://github.com/spring-cloud/spring-cloud-gateway/blob/v5.0.5/spring-cloud-gateway-server-webflux/src/main/java/org/springframework/cloud/gateway/filter/NettyWriteResponseFilter.java)处理 HTTP 流量，[Spring AI 的 StreamAdvisor](https://docs.spring.io/spring-ai/reference/2.0/api/advisors.html)在 `ChatClient` 内执行。透明转发不会自动进入 Advisor。第一版可用同一个 WebFlux 应用，避免把两条路径串起来重复调用模型。

| 路径 | 谁处理 | 对外边界 |
| --- | --- | --- |
| 实验对照路由 | SCG 转发到固定的模拟上游，保留原始 SSE | 仅用于隔离测试，禁止公网绕过安全策略 |
| 受管聊天路由 | Spring Security → WebFlux 处理器 → Spring AI ChatClient 与 Advisor → 模型或受管 MCP 工具 → 增量还原 → SSE | 面向业务调用者，明确支持的消息字段和流式格式。所有公开入口执行认证、限额和安全策略 |

**可选版本组合**为 Java 21、Spring Boot 4.1.3、Spring AI 2.0.3、Spring Cloud 2025.1.5，后者管理 Gateway 5.0.5。参考 [Spring AI POM](https://github.com/spring-projects/spring-ai/blob/v2.0.3/pom.xml#L254)、[Spring Cloud 兼容表](https://spring.io/projects/spring-cloud)及 [Cloud BOM](https://repo.maven.apache.org/maven2/org/springframework/cloud/spring-cloud-dependencies/2025.1.5/spring-cloud-dependencies-2025.1.5.pom)。这是按版本资料筛选的候选组合，未在本机联编。当前终端 `java -version` 指向 Java 8，Maven 使用 JDK 18。正式立项时先让终端、Maven 和 IDE 对齐 JDK 21。

### 阶段一　流式转发与 RPM、TPM 双维配额

1. 固定一个模拟上游，按脚本发送首个非空文本、后续分片、用量和结束帧，并支持主动断流。保持响应式取消传播和写出顺序。不要对整条响应做 `join`。普通非阻塞 WebClient 调用不需要切线程。同步阻塞操作才按 [Reactor 指引](https://projectreactor.io/docs/core/release/reference/faq.html)移到 `boundedElastic`，重 CPU 计算另设受限并行度。
2. [SCG 自带 Lua](https://github.com/spring-cloud/spring-cloud-gateway/blob/v5.0.5/spring-cloud-gateway-server-webflux/src/main/resources/META-INF/scripts/request_rate_limiter.lua)处理一个桶的扣减。建议以租户和模型为维度，用同一 Lua 脚本检查请求数与 Token 额度，两者均够才一起扣减。Redis Cluster 相关键放同一哈希槽。首版可用固定分钟窗，明确窗口边界允许突发，并另设并发流上限。
3. 准入时按实际发往模型的输入估算量加服务端约束的最大输出预占。拿到真实 `usage` 后，按调用 ID 对**原窗口**幂等结算，差额补扣或退回。估算可能偏低，要记录误差与超额，不能声称绝不超卖。工具循环每次真实推理都要计量，区分业务请求和上游调用。
4. [OpenAI SDK](https://github.com/openai/openai-python/blob/4084de629c05c2ded31825c0a4371b72d833dee6/src/openai/types/chat/chat_completion_stream_options_param.py#L24-L33)说明开启 `include_usage` 后，断流仍可能丢失最终用量。确定未发往上游才释放预占。已发出却无用量时暂保留预占并标注待核对，设置过期或补偿流程。覆盖双实例争抢、重复结算、跨分钟、客户端取消与 Redis 故障。

### 阶段二　跨事件还原与请求隔离

- **先处理协议，再处理内容。** 在字节代理路径，正确处理 [SSE 规范](https://html.spec.whatwg.org/multipage/server-sent-events.html#parsing-an-event-stream)中的增量 UTF-8 解码、换行、空行、注释和多行 `data:`。一个 DataBuffer 可以包含多条事件，一条事件也可能跨多个 DataBuffer。组帧后解析 JSON，仅读写目标文本字段。受管路由已有结构化模型响应时，直接处理文本增量，避免重复解析。
- **每个流单独保留状态。** 利用 `Flux.deferContextual` 在订阅时创建映射和匹配器，沿 Reactor Context 传递请求身份或作用域句柄。按 choice 和内容通道隔离，工具参数按 tool call 分组，完整解析后再单独授权。禁止在单例 Advisor 中保存某次请求的明文。
- **只暂留可能匹配的尾部。** 标记采用无前缀歧义的格式。匹配失败时输出已经确定的字符，重新检查余下后缀，避免吞掉下一个有效标记。普通文本立即发出。按最长标记、映射条数和单事件大小设置独立上限。正常结束时在终止事件前处理残留，异常或取消时清理状态，不能把未完成内容当作完整答案。
- **验证隐私边界。** 检查上游实际收到的请求和模型得到的工具结果均不含测试明文。将“输入识别率”“模型原样保留标记的比例”“完整标记的还原正确率”“未授权明文泄露次数”分开记录。还原正确与识别完整是两个问题。

### 阶段三　FastAPI 语义侧车与故障策略

- NFKC 只作用于检测副本，可合并部分兼容字符。它覆盖不了全部视觉混淆。规范化可能改变长度，若用检测位置替换原文，需维护区间映射。可参考 [Presidio 的规范化与位置映射](https://github.com/data-privacy-stack/presidio/blob/main/docs/analyzer/text_normalization.md)。
- 参考 [Meta LlamaFirewall 的适配代码](https://github.com/meta-llama/PurpleLlama/blob/main/LlamaFirewall/src/llamafirewall/scanners/promptguard_utils.py)与 [Prompt Guard 2 模型卡](https://github.com/meta-llama/PurpleLlama/blob/main/Llama-Prompt-Guard-2/86M/MODEL_CARD.md)。建议先测 [22M](https://huggingface.co/meta-llama/Llama-Prompt-Guard-2-22M)，再比较 [86M](https://huggingface.co/meta-llama/Llama-Prompt-Guard-2-86M)。权重有访问申请和 Llama 4 社区许可要求。两款模型窗口均为 512 token，长文本需限长或重叠分窗，测试跨窗样本并限制并行数。官方所列 8 种评测语言未包含中文。
- 模型卡中 A100、512 token 的单次分类耗时分别为 19.3 ms 和 92.4 ms。没有该机型上本项目的 P99 数据，本地 CPU 和全链路更需单独测量。先接入返回固定结果的测试侧车，验证故障路径，再换成真实推理并另列结果。
- WebClient 设置超时，搭配 [Resilience4j 的 Reactor 操作符](https://resilience4j.readme.io/docs/examples-1)做熔断和并发隔离。模型判为高风险直接拒绝，不能被当作侧车故障而降级。公网侧车不可用时拒绝请求。只有可信身份对应的低风险内部只读场景可考虑保留本地规则与脱敏、关闭工具并标记降级。高风险工具及身份校验始终从严。

### 阶段四　MCP 细粒度授权

1. 从已验证签名、签发者、受众和有效期的 JWT 取得主体与租户。结合服务端权限数据按请求筛选工具。启动时 [McpToolFilter](https://docs.spring.io/spring-ai/reference/2.0/api/mcp/mcp-client-boot-starter-docs.html) 的发现过滤无法代替请求时授权。
2. 由受管路由执行工具。通过 [ToolContext](https://docs.spring.io/spring-ai/reference/2.0/api/tools.html)传递可信上下文，覆盖 [ToolCallback 的两个调用入口](https://github.com/spring-projects/spring-ai/blob/v2.0.3/spring-ai-model/src/main/java/org/springframework/ai/tool/ToolCallback.java#L50-L64)。缺失身份则拒绝。校验完整参数、工单真实所属部门、操作类型和数量上限。拒绝时模拟业务服务调用次数必须为零。
3. 工具服务也要执行[输入校验与访问控制](https://modelcontextprotocol.io/specification/2025-11-25/server/tools#security-considerations)。凭证由服务端托管，使用面向下游的最小权限凭证，遵守 [MCP 授权规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization)。避免把调用者原始令牌、密钥交给模型或透传给其他受众。返回模型前，再次检查并脱敏工具结果。
4. 纯代理返回 `tool_calls` 后，如果客户端自行连到 MCP 服务执行，网关内的 Java 装饰器无法拦截。演示时明确由谁执行，记录工具服务收到的真实调用。用固定模型响应复现权限测试，再单独做真实模型的间接注入评测。

## 4. 简历指标怎样测才经得住追问

| 要回答的问题 | 对照与测量 | 可报告的结果 |
| --- | --- | --- |
| 4C8G 能维持多少活跃 SSE 流 | 压测端与模拟上游独立部署，给网关限制 4 核 8 GB，写明 Redis、侧车是否计入。保持相同帧大小与发送频率，分档增加并发，建议峰值持续 30 分钟，重复 3 轮。 | 持续收发数据的连接数、成功率、异常断流率、CPU、堆外内存趋势、连接回落后资源变化。200 工作线程不能推导出 200 条 SSE 上限。 |
| 网关给用户增加多少等待 | 同一上游脚本对照直连、纯代理、同一受管路由的三种还原策略及开启真实侧车。客户端从发送请求计到收到首个非空可见文本，排除响应头、心跳和角色帧。另记录网关内处理耗时。 | 各组 TTFT 的 P50/P95/P99。配对测量先逐对求差再取分位数。分别报告普通文本开头、占位符开头，后者需等待标记完整。 |
| 限额是否可信 | 两副本并发抢最后一份额度，叠加超时、取消、重放和窗口切换。模拟上游保留实际用量清单。 | 重复扣减次数、超额量、无尾包比例、补偿后的账实差额。 |
| 跨分片是否可靠 | 文本切分测试外，增加中文多字节截断、一个事件拆多包、多事件合包、多 choice、异常终止及并发串流测试。 | 固定测试集的正确条数与总数、意外明文暴露次数、每流峰值暂留量。禁止把小实验写成生产环境 100% 还原。 |
| 注入检测与工具授权是否有效 | 直接越狱可看 [Jailbreak Classification 英文测试集](https://huggingface.co/datasets/Jackhhao/jailbreak-classification)，误报可看 [NotInject 的 339 条正常样本](https://huggingface.co/datasets/leolee99/NotInject)。补充独立中文工单集。间接注入参考 [AgentDojo](https://github.com/ethz-spylab/agentdojo)，权限矩阵另测。 | 分类器分别报召回率、正常请求误报率和阈值。授权另报越权实际执行数、合法调用成功率。正常问答、工具调用和安全样本分组统计。 |

**怎样取舍**　时间有限就先交付阶段一、二和可重复回放的模拟上游。随后补充一个只读查询工具与一个带数量上限的模拟操作，权限演示不依赖真实模型。最后接入真实侧车，保留故障演示。第一版可以暂缓多供应商、管理后台和向量缓存。

### 完成后可填写的四条 STAR 简历模板

以下均为待验证表述。保留实际实现的功能，将方括号替换为真实数据，并附对应的测试命令、硬件配置和原始结果。

- **流式网关与限额**　针对并发推理时额度争抢和断流漏记，基于 WebFlux、Redis Lua 实现请求与 Token 双维预占及幂等结算，在 [机器配置] 持续维持 [N] 条活跃流 [T] 分钟，异常断流率 [X]。
- **可逆脱敏**　针对模型将假名拆到多个事件的问题，按请求与文本通道隔离还原状态，在 [N] 组分片回放中正确还原 [M] 组，与整段缓冲相比首个可见文本 P95 从 [A] 降至 [B]。
- **注入识别与降级**　针对安全侧车故障与误拦截风险，结合规范化检测、Prompt Guard 2 和 Resilience4j 实施分级处置，在 [数据集与语言] 上召回率 [X]、误报率 [Y]，侧车开启后端到端 P99 为 [Z]。
- **工具授权**　针对模型误选工具及跨部门访问，按 JWT 裁剪工具列表并在执行前校验资源归属与参数，在 [N] 个拒绝用例中实际触发越权操作 [K] 次，合法用例完成率 [Y]。
