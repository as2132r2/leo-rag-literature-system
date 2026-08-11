# 利欧科研文献管理系统

东北大学计算机科学与技术专业本科毕业设计，面向高校科研文献管理与知识问答场景。

本项目基于开源项目 [ChuYu-RAGSmart](https://github.com/caiyuping123456/ChuYu-RAGSmart) 进行二次开发与工程化整理，保留原项目 Apache-2.0 许可证及署名。仓库公开用于作品展示、学习交流与复现实验，不代表所有基础代码均由本人从零编写。

## 已实现功能

- 文献上传：前端计算文件 MD5，后端使用 MinIO 保存分片并合并，Redis 与 MySQL 记录上传状态。
- 文档处理：Apache Tika 流式解析文档，并按段落、句子和长度进行文本切块。
- 向量化：批量调用 Embedding 接口，将文本块及向量写入 Elasticsearch。
- 混合检索：结合 BM25 与向量检索，代码中的默认权重为 `0.3 : 0.7`。
- 权限过滤：基于 Spring Security、JWT、用户身份以及文档公开属性限制查询范围。
- RAG 问答：检索相关文档片段后调用大模型，通过 WebSocket 流式返回回答，并保留来源信息。
- 基础管理：用户登录、个人知识库、文档列表、检索与会话历史页面。

## 技术栈

后端：Java 17、Spring Boot、Spring Security、Spring Data JPA、MySQL、Redis、Elasticsearch、MinIO、Apache Kafka、Apache Tika、WebSocket。

前端：Vue 3、TypeScript、Vite、Naive UI、Pinia、Vue Router、pnpm。

## 项目结构

```text
.
├─ src/main/java/com/yizhaoqi/smartpai
│  ├─ client        # 大模型与 Embedding 客户端
│  ├─ config        # 安全、存储、搜索及中间件配置
│  ├─ controller    # REST API
│  ├─ handler       # WebSocket 对话处理
│  ├─ repository    # 数据访问
│  └─ service       # 上传、解析、检索、向量化与问答服务
├─ src/main/resources/application.yml
├─ frontend         # Vue 3 前端
└─ docs             # 数据库与部署参考
```

## 本地运行

### 1. 环境要求

- JDK 17+
- Maven 3.8+
- Node.js 18.20+
- pnpm 8.7+
- MySQL 8、Redis、Elasticsearch 8、MinIO
- Kafka 可选；默认关闭时使用应用内异步处理

### 2. 配置环境变量

`application.yml` 只包含环境变量引用，不保存真实密钥。至少配置：

```bash
DB_PASSWORD=your_mysql_password
JWT_SECRET=replace_with_a_long_random_base64_secret
MINIO_ACCESS_KEY=your_minio_access_key
MINIO_SECRET_KEY=your_minio_secret_key
LLM_API_KEY=your_llm_api_key
EMBEDDING_API_KEY=your_embedding_api_key
```

其余地址、端口和模型名称均可通过同名环境变量覆盖，详见 `src/main/resources/application.yml`。

### 3. 启动后端

```bash
mvn spring-boot:run
```

### 4. 启动前端

```bash
cd frontend
cp .env.example .env.prod
pnpm install
pnpm dev:prod
```

Windows PowerShell 可使用 `Copy-Item .env.example .env.prod`。请按实际后端地址修改 `VITE_SERVICE_BASE_URL`。

## 验证状态

- 后端已使用 JDK 23 按 Java 17 目标完成编译，并通过 `mvn package -DskipTests` 生成可执行 Jar。
- 前端已完成依赖安装和 `pnpm build` 生产构建。
- 纯单元测试中 `ConversationServiceTest`、`ParseServiceUnitTest`、`UserServiceTest` 共 12 项通过。
- 原仓库部分 `@SpringBootTest` 用例直接依赖本机 MySQL 等中间件，安全占位配置下不会自动通过；`JwtUtilsRefreshTest` 还缺少 `TokenCacheService` 测试替身。
- `pnpm typecheck` 仍报告第三方 `vue-markdown-shiki` 以及原知识库页面的遗留类型问题，生产构建不受影响。

以上状态用于如实说明当前毕业设计原型的可复现程度，不将遗留问题包装成完整生产质量。

## 安全说明

- 请勿提交真实 API Key、JWT 密钥、数据库密码或对象存储密钥。
- 公开仓库中的默认值仅用于本地开发，生产部署必须使用环境变量和独立凭证。
- 如果曾在其他副本中写入真实密钥，应在对应平台立即轮换，而不是只从 Git 中删除。

## 项目边界

当前仓库是毕业设计原型与实验代码，重点验证文献处理、混合检索和 RAG 问答链路。它不应直接作为未经安全加固的生产系统部署。

## 许可证与致谢

本项目遵循 Apache License 2.0。感谢 PaiSmart 与 ChuYu-RAGSmart 开源项目提供的基础实现。
