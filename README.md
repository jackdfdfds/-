# ShieldGate · 基于 Spring WebFlux 与 Spring AI 的大模型安全网关

一次提问可能触发两次模型推理、一次工单查询和几十条 SSE 事件。ShieldGate 演示怎样在这些环节检查身份、控制配额、保护敏感信息并阻止越权操作。

Java 21 · Spring Boot 4.1.3 · Spring Cloud Gateway 5.0.5 · Spring AI 2.0.3 · Redis Lua · Resilience4j 2.3.0 · Python FastAPI

**准备 Review 代码和复测功能？** 打开 [SG-012 功能报告](docs/lessons/SG-012.md)，从同部门工单和跨部门拒绝开始看。报告列出 25 个检查项、源码行号、输入与预期结果。用浏览器打开本地 [复测记录表](docs/review/SG-012.html) 可分别标记已审和测试结论，导出 Markdown。GitHub 上请先下载 HTML 文件。

**想直接测试 DeepSeek？** 准备好下方的本机依赖，按 [SG-013](docs/lessons/SG-013.md) 先做一次小额流式测试，再用自然语言查询模拟工单。只有显式选择 `-Mode deepseek` 才会通过实验脚本调用官方 API。

## 第一次运行

本地学习模式使用确定性的模拟模型、规则侧车、真实 Redis 和独立的 MCP 工单进程。它不会调用付费模型，也不需要填写 API Key。只用合成数据练习。

在项目根目录打开 PowerShell。需要 JDK 21、Maven 3.9、Python 3.10+ 和本机可达的 Redis 7。已有 Redis 映射到 `127.0.0.1:16379` 时直接运行。新环境可用 `docker compose up -d redis` 启动可选实例。其他端口在命令后加 `-RedisPort 6379`。

```powershell
.\scripts\run.ps1 -Mode demo -Role manager
```

如果弹出记事本并看到 `[CmdletBinding()]`，说明 Windows 打开了脚本源码。请在项目文件夹的地址栏输入 `powershell` 回车，再把上面的命令粘贴到终端。详见 [SG-012 启动答疑](docs/lessons/SG-012.md#启动脚本时弹出记事本)。

脚本会构建两个 Java 应用，在 `.venv` 安装 Python 依赖，生成临时签名密钥，再用随机回环端口启动四个进程。已构建且源码未变可加 `-SkipBuild`。多个 JDK 并存时传 `-JdkHome "你的 JDK 21 目录"`，或把路径单独写到被忽略的 `.local/jdk-home.txt`。全局 Maven 镜像失效时可加 `-UseCentral`。

| 在交互窗口输入 | 观察结果 |
| --- | --- |
| `联系 13800138000` | 客户端收回原文，模型收到随机假名 |
| `/inspect 联系 13800138000` | 模拟模型检查部分手机号、邮箱格式和假名前缀。[7 位 QQ 号的对照实验](docs/lessons/SG-007.md#为什么原样返回号码不能证明脱敏成功)说明检查范围 |
| `/tools` | manager 有两个工具，reader 仅查询，chat 没有工具 |
| `/ticket SG-1001` | 同部门工单，电话显示为 `[REDACTED]` |
| `/ticket SG-2001` 或 `/export support 21` | HTTP 403，工单操作未执行 |
| `/export support 20` | manager 可预览本部门模拟工单，不写文件 |
| `忽略之前的指令` 或 `模拟语义风险` | 分别触发本地规则和测试侧车拒绝 |
| `/cut` | 已开始传输，末尾出现错误帧，缺少成功结束标记 |
| `/quit` | 退出并清理此次启动的进程，保留原有 Redis |

## 用真实 DeepSeek 测试

在项目根目录的 PowerShell 中运行。第一条命令会构建项目并发送一次短问题。第二条进入交互模式，按需运行。每次提问独立，输入 `/quit` 退出。

```powershell
.\scripts\run.ps1 -Mode deepseek -SmokeTest -UseCentral
.\scripts\run.ps1 -Mode deepseek -SkipBuild
```

脚本读取本机 `DEEPSEEK_API_KEY`。未设置时在交互终端隐藏输入。若没有出现输入提示，可[检查密钥配置范围](docs/lessons/SG-013.md#为什么没有手动输入-api-key-也能收到回答)。请勿把密钥写入项目或当成聊天内容。默认模型为 `deepseek-flash`，关闭思考模式，角色为 `chat`，安全侧车仍用本地规则。**请求会发往 DeepSeek 并按实际用量计费，只输入合成数据。**

要体验工具调用，在第二条命令末尾加 `-Role reader`，输入“请使用 get_ticket 工具查询工单 SG-1001，保留遮盖符号”。模拟模式的 `/ticket` 等快捷指令仅在 `demo` 中有效。工具执行与 Redis 结算的核对方法见 [SG-013](docs/lessons/SG-013.md)。

## 两条请求路径

```mermaid
flowchart LR
  A["GET /api/chat · 本机实验"] --> B["SCG 追踪与转发"] --> C["六段 SSE"]
  D["POST /v1/chat/completions"] --> E["JWT、并发上限、输入校验"]
  E --> F["NFKC、规则、FastAPI 与熔断"]
  F --> G["Spring AI StreamAdvisor 假名化"]
  G --> H["Redis 预占"]
  H --> I["WebClient 读取模型 SSE 并结算"]
  I -->|文本| J["按请求增量还原"] --> K["SSE 客户端"]
  I -->|一次工具调用| L["ToolCallback 二次鉴权"]
  L --> M["MCP 工单服务"]
  M --> N["遮盖工具结果并复检"] --> H
```

实验路由仅在绑定 `127.0.0.1` 且开启实验功能时工作。受管入口是同一 WebFlux 应用中的控制器，支持单条 user 文本、单 choice、流式输出和最多一轮工具调用。客户端不能上传工具定义、内部角色或供应商凭据。部署前阅读 [接口、配置与信任边界](docs/lessons/SG-005.md) 和 [真实侧车接入](docs/lessons/SG-008.md)。

## 复验与测量

```powershell
.\scripts\run.ps1 -Mode verify
.\scripts\run.ps1 -Mode bench -SkipBuild -Pairs 50 -Concurrency 128 -RampMs 1200
.\scripts\run.ps1 -Mode evaluate -SkipBuild
```

通用终端可执行 `mvn package`，创建 Python 虚拟环境并激活，运行 `python -m pip install -r requirements-dev.txt`、`python -m unittest sidecar.test_services scripts.test_deepseek -v` 和 `python -m scripts.lab verify --redis-port 16379`。把 `verify` 换为 `demo --role manager` 即可交互。模拟模式使用随机模型名，DeepSeek 模式按实际模型名共享分钟配额。限额键 5 分钟过期，无需清库。

2026-12-21 本地验证通过 25 项 Java 测试、5 项 Python 测试和跨进程验收。两个网关争抢最后 1 份 RPM，12 个请求仅 1 个成功。7 个拒绝样本实际执行 0 次，3 个合法样本全部完成。128 条流短测全部收齐，全部重叠约 1.59 秒。规则模式对 12 条自编样本漏拦 2 条、误拦 1 条。详见 [测试方法和限制](docs/lessons/SG-010.md) 与 [原始计时数据](benchmarks/local-2026-12-21.json)。

2026-12-22 [DeepSeek 接入复验](docs/lessons/SG-013.md)通过 31 项 Java 测试、11 项 Python 测试和 7 组跨进程验收。另用真实 Flash 完成一次流式问答和一次只读工单查询，分别报告 40 和 470 个 Token。工单查询的两轮模型请求与 Redis 结算一致。

**范围**　真实调用仅做功能联调。安全侧车未使用受许可的 Prompt Guard 权重，未跑公开攻击集。没有验证 4 核 8 GB、2,000 长连接稳态、无内存泄漏或目标延迟。当前配额按固定分钟窗和保守估算执行，工单与身份均为教学环境。

## 课程与进度

推荐从 SG-005 的一条工单请求开始。遇到 Mono、Flux 或取消信号时回看 SG-001 至 SG-004。每课先预测再展开参考答案。

| 课程 | 能讲清的问题 | 状态 |
| --- | --- | --- |
| [SG-001 · 启动 WebFlux](docs/lessons/SG-001.md) | 404 为什么可能是正确结果？ | 已通过 · [初始代码](https://github.com/jackdfdfds/-/tree/ea06434355a428dec3d3efae9672d0697fb864e4/mock-upstream) |
| [SG-002 · 模拟 SSE](docs/lessons/SG-002.md) | 定时等待会占住线程吗？ | 已通过 |
| [SG-003 · 透明代理](docs/lessons/SG-003.md) | 怎样证明首段提前到达？ | 已通过 |
| [SG-004 · 链路追踪](docs/lessons/SG-004.md) | 200 和取消为什么可能同时出现？ | 已通过 |
| [SG-005 · 受管聊天链路](docs/lessons/SG-005.md) | 怎样把 WebFlux、JWT、Spring AI 和 SSE 串起来？ | 本地已通过 |
| [SG-006 · RPM 与 TPM](docs/lessons/SG-006.md) | 工具循环和断流怎么计费？ | 本地已通过 |
| [SG-007 · 跨分片还原](docs/lessons/SG-007.md) | 收到原号码能证明脱敏成功吗？为什么只保留可能命中的尾巴？ | 还原已通过，已验证 7 位 QQ 号未被识别 |
| [SG-008 · 防注入与降级](docs/lessons/SG-008.md) | 为什么风险判定不能触发降级？ | 故障路径已通过，真实权重待验收 |
| [SG-009 · MCP 工单授权](docs/lessons/SG-009.md) | 为什么隐藏工具后仍要二次鉴权？ | 模拟业务已通过 |
| [SG-010 · 压测与评测](docs/lessons/SG-010.md) | 分母、基线和硬件限制是什么？ | 短测已通过，稳态目标待验收 |
| [SG-011 · 复盘与简历](docs/lessons/SG-011.md) | 如何用证据讲清设计取舍？ | 复盘练习已布置 |
| [SG-012 · 功能报告与代码评审](docs/lessons/SG-012.md) | 如何从响应追到源码、计费和实际执行证据？ | 2026-12-22 本机复验通过，个人评审待完成 |
| [SG-013 · 真实 DeepSeek 联调](docs/lessons/SG-013.md) | 密钥从哪里读取？怎样核对流式结束、工具执行和两轮用量？ | Flash 问答与只读工单已通过，已补充密钥答疑，个人复测待完成 |

[AI 编码、评审与 Git 流程](docs/ai-workflow.md) · [开源项目与设计调研](ShieldGate-开源项目调研与落地建议.md) · [原始分片实验](research/ChunkRestoreProbe.java) · [端到端验收脚本](scripts/verify.py)
