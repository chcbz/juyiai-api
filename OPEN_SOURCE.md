# JuyiAI API — 公开源码配置

本仓由当前后端源码脱敏导入，保留模块结构与 Java 包名。开发分支为 `develop`。
根仓：[chcbz/juyiai](https://github.com/chcbz/juyiai)。

- 原有加密服务凭证改为环境变量引用，不附带解密口令或任何生产证书。
- `.env.example` 列出配置中引用的变量；它是清单，不会自动被 Spring 加载。由进程环境、容器配置或私有外置 Spring 配置提供真实值。不要提交填写后的文件。
- 数据库、中间件 URL、账号及 OAuth client 等须按自己的环境配置，不能照搬历史生产说明。
- 默认不启用开发 profile 的 TLS；如需 TLS，提供 `SERVER_SSL_ENABLED`、`SERVER_SSL_KEY_STORE` 和 `SERVER_SSL_KEY_STORE_PASSWORD`。生产建议由部署者明确配置入口 TLS。
- 示例支付代码从 `STRIPE_API_KEY` 环境变量读取密钥；测试数据中的服务凭证已替换为虚构值。
- Gradle 使用现有 `cn.jia.jia-dependency-management` 插件和版本目录，公开环境依赖可用性尚未完成验证。迁移不代表已经可以独立一键构建。
- 在集成工作区执行 Gradle 时遵循根仓 `AGENTS.md` 与 `ops/orchestration/README.md`，不在生产安装目录编译。

此次没有部署或修改正在运行的服务配置。升级生产之前应另行准备外置配置、测试与受控发布。

好汉模型与差异化托管价格采用[数据库配置](docs/hero-model-hosting-configuration.md)，108人初始化候选在`docs/examples/hero-hosting.sql`。需在获授权的目标库显式维护，不自动加载/迁移/启用收费；成本和Runtime实际模型可交付性须在启用前核验。

### 工具制作：微信小程序码（可选）

工具发布与微信取码是两个独立操作。发布后可使用 H5 分享地址；要获取微信官方小程序码，由 wx 模块按小程序 AppID 精确读取 `wx_mp_info` 中已启用的账号及其 `secret`。不需要第二份配置；不要在聊天、源码或前端中填写密钥。

验收使用已安装「工具制作」的自有 Agent，从密议读取本人已发布的工具并请求小程序码。应收到 PNG 或 JPEG 文件，微信扫码后 `pages/index/index` 以该工具码作为 `scene` 打开同一个工具。HTTP 503 或只有 H5 链接不代表已生成官方码；不要为重试取码重复购买、创建或发布工具。

### BaseLLM 参考价出站代理（可选）

BaseLLM reference-price imports can optionally use a dedicated loopback HTTP
proxy via `jia.agent.basellm.local-http-proxy-port` (default `0`, no explicit
proxy). This only affects the three HTTPS reads from BaseLLM, keeps normal TLS
validation and the existing request deadline, and never changes global routing.
