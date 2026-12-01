# 智能工单助手 Agent

> 基于 Spring AI 的工单领域 Agent：自然语言驱动工单全生命周期，带 RAG 知识库、短期/长期分层记忆，以及一套可复现的评测集。

**几个数字**：11 个工具 · 30 条评测集 · 检索 Top-1 命中率 50% → 91.7% · 9 个单元测试 · 51 个 Java 文件

---

## 一、能力清单

| 能力 | 实现要点 |
|---|---|
| **工具调用** | 11 个 `@Tool`（工单 6 / 审批 3 / 统计 2），每次请求显式注册；身份由服务端注入，不进 Function Calling Schema |
| **RAG 知识库** | 按标题分节切片 → Chroma（命名空间隔离）→ HyDE 双路召回 → 0.7 向量 + 0.3 关键词重排 → Top-3 注入；无依据时显式拒答 |
| **短期记忆** | `ChatMemory` 自研实现：Redis 热缓存（100 条 / TTL 7 天）+ MySQL 消息流水；先落库后写缓存、未命中回源、token 预算裁剪 + 工具调用链修复 |
| **长期记忆** | 每轮异步抽取用户事实 → 相似度三档（≥0.93 跳过 / 0.80~0.93 取代 / 其余新增）→ 向量库 + `user_memory` 表；支持查询与删除 |
| **身份与鉴权** | JWT（userId + username）→ `LoginUser` principal → 注入 System Prompt 与工具上下文；注册/登录/登出 + 参数校验 |
| **工单落库** | `work_order` 表（乐观锁 + 状态机）+ `biz_sequence` 编号表（按业务类型与日期隔离） |
| **流式输出** | SSE 打字机效果，前端 AbortController 可中断 |
| **评测** | 30 条用例（知识 12 / 拒答 6 / 工具 8 / 多轮 4），A/B 对照组，自动生成 Markdown 报告 |

---

## 二、技术栈

| 层次 | 选型 |
|---|---|
| 框架 | Spring Boot 3.3.5 + Spring AI 1.0.0-M6 |
| 模型 | DeepSeek API（`deepseek` profile）/ 本地 Ollama `qwen2.5:7b`（默认） |
| 向量 | Chroma + `nomic-embed-text`（Ollama） |
| 存储 | MySQL 8（MyBatis 3.0.4）+ Redis（短期记忆 / Token 黑名单） |
| 安全 | Spring Security + JWT + BCrypt |
| 前端 | React 19 + TypeScript + Vite 6 |

---

## 三、架构

```
                    POST /api/chat/stream (SSE)
                              │
                    JwtAuthFilter（解析 userId + username）
                              │
                       ChatController
                    conversationId = user_<id>
                    username       = zhangsan
                              │
                       WorkOrderAgent
        ┌─────────────────────┼──────────────────────┐
        ▼                     ▼                      ▼
   RAGPipeline        HybridChatMemory        ChatClient + 11 tools
   HyDE + 重排         Redis + MySQL           (请求级工具实例)
        │                     │                      │
        ▼                     ▼                      ▼
   Chroma(命名空间)      Redis / MySQL          WorkOrderService
   work-order-sop                               ├─ 状态机校验
                                                ├─ 乐观锁 version
                                                └─ BizNoGenerator
                                                      │
                                              work_order / biz_sequence
```

---

## 四、四个可讲的设计取舍

### 4.1 身份为什么用「请求级工具实例」，而不是工具参数或 ToolContext

- **不能放进参数**：让模型填 `assigneeId`/`reporterId` 等于把越权入口交给模型（用户可以说"查一下别人的待办"）。
- **不能用 ToolContext**：Spring AI 1.0.0-M6 会把 `ToolContext` 参数写进 Function Calling Schema，且标记为 `required`（已用单测固化），模型被要求自己填一个上下文对象。
- **最终方案**：每次请求 `new WorkOrderToolService(workOrderService, username)`，身份走构造参数，`.tools(instance)` 注册。Schema 里只剩业务参数，身份不可伪造，且与框架版本解耦。

配套单测 `ToolSchemaTest` 守住两条红线：`toolContext` 不得出现、`reporterId` 不得由模型指定。

### 4.2 工单落库与业务编号

- **编号**：`biz_sequence(biz_type, biz_date)` 主键隔离，单条 `INSERT ... ON DUPLICATE KEY UPDATE current_value = current_value + 1` 原子自增，格式 `WO-20261130-0001`。业务类型（WO/TK）与日期各自独立发号，行锁只锁当前行。
- **状态机**：`WorkOrderStatus.canTransitionTo()` 收敛流转规则，非法流转在写库前被拒绝，工具层把业务异常转成可读文案返回模型。
- **并发**：更新带 `version` 条件（乐观锁），冲突返回 0 行转业务异常，提示"请刷新后重试"。

### 4.3 分层记忆

- **短期**：写 → 先 MySQL 后 Redis；读 → Redis 未命中回源重建。数据库是唯一可信源，缓存可丢。
- **裁剪**：按 token 预算从新到旧，裁剪后修复结构（去开头孤立 TOOL、去结尾未响应 toolCall），否则 OpenAI 兼容接口直接 400。
- **长期**：异步抽取 → 相似度三档去重/取代 → 命名空间 `user-memory:{userId}` 隔离；只从用户消息抽取，避免把模型幻觉固化。

### 4.4 RAG

- **切片**：先按 `##` 标题分节，再按长度切（标题跟随内容，语义完整）。纯长度切会让几百字的 SOP 只剩 1 个切片，检索毫无区分度。
- **命名空间**：检索固定 `namespace = work-order-sop`，避免把用户长期记忆当知识召回。
- **HyDE**：让模型写 120 字假设答案，与原问题**双路召回**后按 ID 去重（保留高分）；失败退回原 query，不影响主链路。
- **重排**：`0.7 × 向量分 + 0.3 × 字符二元组覆盖率`，补上向量对专有名词/数字不敏感的问题。
- **拒答**：Prompt 明确"没查到就只回答『知识库中未找到相关内容』，不要给通用建议"。

---

## 五、评测结果

**设置**：本地 Ollama `qwen2.5:7b` + `nomic-embed-text`，知识库 4 个切片，30 条用例，A/B 同进程对照。

| 指标 | 基线（纯向量） | 优化（HyDE + 重排） | 变化 |
|---|---|---|---|
| 检索 Top-1 命中率 | 50.0%（6/12） | **91.7%（11/12）** | **+41.7 pp** |
| 知识问答准确率 | 100%（12/12） | 100%（12/12） | 不变（已饱和） |
| 拒答准确率 | 100%（6/6） | 100%（6/6） | 不变 |
| 工具选择准确率 | — | 100%（8/8） | 单次 |
| 多轮指代准确率 | — | 100%（4/4） | 单次 |

> **诚实解读**：提升体现在**检索排序**，不在回答准确率——12 道知识题的答案本来就落在 Top-3 上下文里。这也正说明指标要选对：换成 Recall@K 就完全看不到差异。拒答从 33% 提到 100% 靠的是收紧 Prompt，不是模型变强。样本仅 30 条，单条波动即 3 个百分点，换模型结论可能不同。

完整报告：[`docs/eval-report.md`](docs/eval-report.md)

**跑评测**：

```bash
mvn spring-boot:run -Dspring-boot.run.arguments="--eval.run=true --server.port=0 --memory.longterm.extraction-enabled=false"
# 报告写入 target/eval-report.md
# 只想调工具：追加 --eval.mode=tools
```

---

## 六、快速开始

### 前置

- JDK 17、Maven
- MySQL 8、Redis（本地或 Docker）
- Chroma（`docker compose up chroma -d`）
- Ollama（`qwen2.5:7b` + `nomic-embed-text`），或一个 DeepSeek API Key

### 配置

复制模板并填入本地密码：

```bash
cp application-local.yml.example application-local.yml
```

```yaml
spring:
  datasource:
    username: root
    password: your-password
  data:
    redis:
      password: your-redis-password
jwt:
  secret: <Base64 编码的随机串>
```

`application-local.yml` 已在 `.gitignore` 中；未配置 `jwt.secret` 时，开发环境会随机生成（重启后旧 Token 失效），`prod` 环境直接启动失败。

### 启动

```bash
# 本地 Ollama
mvn spring-boot:run

# DeepSeek
export DEEPSEEK_API_KEY=sk-xxx
mvn spring-boot:run -Dspring-boot.run.profiles=deepseek
```

启动后：自动建表（`schema.sql`）、表空时写入 5 条种子工单、灌入 SOP 知识库。

### 演示账号

种子工单的处理人是 `lisi` / `wangwu` / `zhaoliu`、创建人是 `zhangsan`。**注册同名账号**（用户名即身份）后问"我有哪些待办"才能看到数据：

```
zhangsan / 123456
lisi     / 123456
```

> 用户名 3-20 位，支持中英文/数字/下划线；密码 6-64 位。用户名大小写不敏感（MySQL 排序规则）。

---

## 七、API

### 认证

```bash
# 注册（返回 token，直接登录）
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"username":"lisi","password":"123456","displayName":"李四"}'

# 登录
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"lisi","password":"123456"}'
```

### 对话

```bash
TOKEN=<上一步返回的 token>

curl -N -X POST http://localhost:8080/api/chat/stream \
  -H "Content-Type: application/json" -H "Authorization: Bearer $TOKEN" \
  -d '{"message":"我有哪些待办？"}'
```

### 工单（REST）

```bash
curl "http://localhost:8080/api/work-orders/pending/lisi"
curl "http://localhost:8080/api/work-orders/WO-20261130-0001"

curl -X POST http://localhost:8080/api/work-orders \
  -H "Content-Type: application/json" \
  -d '{"title":"打印机故障","description":"3 楼打印机离线","priority":"HIGH","reporterId":"zhangsan","assigneeId":"lisi"}'
```

### 记忆

```bash
curl "http://localhost:8080/api/memory" -H "Authorization: Bearer $TOKEN"
curl -X DELETE "http://localhost:8080/api/memory" -H "Authorization: Bearer $TOKEN"
```

---

## 八、项目结构

```
src/main/java/com/agent/
├── agent/
│   ├── WorkOrderAgent.java      # 编排：身份 + RAG + 记忆 + 工具
│   ├── PromptLoader.java        # 加载 prompts/*.st（缺失回退内置常量）
│   └── PromptTemplates.java
├── auth/                        # JWT 认证、LoginUser、注册登录
├── rag/
│   ├── DocumentService.java     # 按标题分节 + 长度切分
│   ├── VectorStoreService.java  # 命名空间过滤的向量检索
│   ├── RAGPipeline.java         # HyDE / 双路召回 / 重排
│   └── RetrievalOptions.java    # 基线 / 优化两组策略
├── memory/
│   ├── chat/                    # HybridChatMemory / Codec / Window
│   └── longterm/                # 抽取 / 相似度三档 / 召回
├── tool/                        # 11 个 @Tool
├── wo/                          # 工单领域：entity / mapper / service / controller
├── eval/                        # 评测执行器 + 用例模型
└── web/                         # 对话接口

src/main/resources/
├── schema.sql                   # 建表（幂等）
├── prompts/*.st                 # 系统提示词与 RAG 模板
├── docs/sample-sop.md           # 知识库文档
└── eval/work-order-eval.json    # 30 条评测用例

src/test/java/com/agent/
├── memory/chat/ChatMemoryTest.java   # 4 个：窗口裁剪、工具链修复、往返
└── tool/ToolSchemaTest.java          # 5 个：身份不进 Schema、参数归属
```

---

## 九、踩过的坑（都是真的）

1. **工具从来没送到模型**：配置类里声明的 `List<ToolCallback>` Bean 没有任何注入点，Spring AI 自动配置只消费 `FunctionCallback` / `ToolCallbackProvider`。模型收到空 tools，只能"假装查询"然后编答案。改成每次请求 `.tools(...)` 显式注册。
2. **`ToolContext` 会污染 Schema**：M6 把 `ToolContext` 当普通参数写进 JSON Schema 并标为 required。用单测打出 Schema 才发现，最终改为请求级工具实例。
3. **覆写 `@Tool` 方法会丢注解**：Java 方法注解不随重写继承，用匿名子类做埋点时工具注册数直接变 0。埋点改到 Service 层。
4. **删类后必须 `mvn clean`**：`target/classes` 的残留 class 会让启动报"required a bean that could not be found"。
5. **切片太粗等于没有 RAG**：几百字的 SOP 按 1000 字符切只有 1 片，检索永远命中同一段。改按标题切分后才有区分度。

---

## 十、已知限制

- HyDE 未做 query 路由（短查询 / 带 ID 的查询其实不需要），会增加一次模型调用。
- 重排是启发式打分，未上交叉编码器；文档量大了应换成两阶段（向量召回 + BGE-Reranker 精排）。
- 多轮省略指代（"那 P3 呢"）靠模型承接，检索侧没做 query 改写。
- 长期记忆做了去重与取代，容量淘汰和离线归并还是规划。
- 工具层是 `@Tool` 静态注册，MCP 动态工具发现未接入。
- 评测集 30 条样本偏小，关键词覆盖法只是忠实度的代理指标。
