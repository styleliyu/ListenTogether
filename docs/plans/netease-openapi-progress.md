# 网易云官方 OpenAPI 接入进度

更新时间：2026-08-11

## 最终目标

使用网易云音乐开放平台的官方能力完成歌曲搜索、用户扫码授权和合规播放地址获取，为房间同步播放提供受授权的音频源。

## 边界与决策

- 网易云官方 OpenAPI 与现有 `musicAdapter.ts` 中的非官方消费端接口隔离，功能开关默认关闭。
- 其他平台 fallback 不属于本阶段范围，不复用其匹配器、播放器或房间接入代码。
- 服务端私钥只允许存在于被 Git 忽略的 `server/.env`，不得进入源码、测试、日志或前端产物。
- 已在聊天中暴露过的 PrivateKey/AppSecret 不用于真实请求；进入真实探测前必须在开放平台轮换。
- 官方 CLI 的服务端签名只使用 App ID 与 Private Key。AppSecret、PubKey 保留为可选元数据，不发送给 OpenAPI。

## 已确认的官方协议

- 文档通用域名：`https://openapi.music.163.com`
- 官方 `@music163/ncm-cli@0.1.6` 实际网关：`https://openncm.music.163.com`；本项目采用该网关以匹配个人 API Key/CLI 接入通道。
- 公共参数：`appId`、`signType`、`timestamp`、`device`、`bizContent`，登录后接口可追加 `accessToken`。
- `signType`：`RSA_SHA256`
- 签名输入：排除 `sign` 和空值，按字段名排序，以 `key=value` 和 `&` 拼接。
- 签名输出：对 UTF-8 签名输入执行 RSA-SHA256，结果使用 Base64。
- 最小探测接口：`POST /openapi/music/basic/search/song/get/v2`
- CLI 通道设备参数：`deviceType=openapi`，`os/channel/brand=ncmcli`，并附带稳定 `deviceId` 与运行时解析的 `clientIp`。

官方参考：

- [网易云音乐开放平台文档中心](https://developer.music.163.com/st/developer/document)
- [SDK 接入公共参数](https://developer.music.163.com/st/developer/document?docId=eb75c66cac074beda81216669a4192c9)
- [搜索歌曲](https://developer.music.163.com/st/developer/document?docId=1bb88cb0b07b4410a48b2e99a62912a5)
- [官方网易云音乐 CLI](https://developer.music.163.com/st/developer/document?docId=2327e302009c437eb02af48f63d6e514)

## 已完成：OpenAPI 客户端与离线 Functional Gate

- 添加凭据配置、HTTPS 域名限制、RSA 密钥解析与可选公私钥配对校验。
- 添加独立签名器以及 GET/POST OpenAPI 客户端。
- 添加请求超时、路径同源限制和不含凭据的错误信息。
- 配置脚本现在只要求 AppID 与 PrivateKey，支持无回显粘贴长私钥，并自动生成稳定的服务端 `deviceId`。
- 添加搜索歌曲最小探测脚本；未启用时明确拒绝，不会发送网络请求。
- 添加签名、请求构造、禁用门和凭据泄漏保护测试。

## 已完成：真实凭据与公共参数 Gate

- 用户已在本机 `server/.env` 完成凭据配置；探针不输出 AppID、私钥、签名或完整公共参数。
- 初始真实请求返回 `code=400`：设备公共参数不符合平台约定。
- 对照官方公共参数文档与 `@music163/ncm-cli@0.1.6` 的实际请求，补齐 `clientIp`，采用 CLI 的 `ncmcli` 设备参数、User-Agent、Referer、POST 请求和 `openncm` 网关。
- 公网 IPv4 解析顺序与官方 CLI 一致：ipify、api.ip.sb、ifconfig.me；结果在客户端实例内缓存，全部失败时才回退本机非回环 IPv4。
- 修正后真实搜索请求返回 `code=2509 message=缺少accessToken参数`。这证明 AppID/PrivateKey、RSA 签名、网关、设备公共参数及网络链路均已通过校验。

## 修改文件

- `server/.env.example`
- `server/package.json`
- `server/src/config/env.ts`
- `server/src/index.ts`
- `server/src/music/neteaseOpenApiConfig.ts`
- `server/src/music/neteaseOpenApiClient.ts`
- `server/scripts/configure-netease-openapi.ps1`
- `server/scripts/probe-netease-openapi.ts`
- `server/test/neteaseOpenApiConfig.test.ts`
- `server/test/neteaseOpenApiClient.test.ts`

## 验证结果

- `npm run test:netease-openapi`：14/14 通过。
- `npm run build`：通过。
- `configure-netease-openapi.ps1` PowerShell 语法解析：通过。
- 禁用状态运行 `npm run probe:netease-openapi`：按设计退出 1，并提示先配置，不发送请求。

## 已完成：二维码登录与 Token 生命周期后端

- 通过官方 `@music163/ncm-cli@0.1.6` 的真实协议行为确认匿名登录、二维码创建和二维码轮询三个端点及请求字段。
- 实现按 `x-pt-local-id` 隔离的二维码登录服务，不使用全局共享网易云账号。
- 实现 `800/801/802/803` 状态映射、新二维码替换旧会话以及 1.5 秒平台轮询节流。
- SQLite 与 PostgreSQL 新增独立授权表；所有 bootstrap Token、二维码 key 和用户 Token 均以 AES-256-GCM 密文存储。
- 实现本地授权状态、服务端内部 Token 读取、授权失效清理和退出登录。
- 添加稳定的后端 HTTP 契约；未修改任何前端文件。
- 添加纯后端 Functional Gate 脚本，扫码成功后会用用户 Token 执行一次“晴天”搜索并清理内存会话。

接口契约见 `docs/plans/netease-auth-backend-contract.md`。

## 当前验证状态

- `npm run test:netease-auth`：14/14 通过。
- `npm run test:netease-openapi`：14/14 通过。
- `npm run build`：通过。
- 真实二维码创建：通过，平台返回 `801 等待扫码`。
- 真实扫码确认：已完成 `801 → 802 → 803`，服务端成功解包并加密保存官方嵌套用户 Token。
- 真实 Token 搜索 Gate：请求已携带用户 Token，但 `search/song/get/v2` 返回 `code=300，应用未授权当前接口`；这证明授权轮询链路已通，当前 AppID 尚未被授予该搜索接口权限，尚不能宣称搜索数据 Gate 通过。
- 当前 Windows Node 24 环境缺少 `better-sqlite3` 原生 binding，因此本机无法启动完整 SQLite HTTP 服务；数据库代码已由 TypeScript 构建覆盖，路由契约使用隔离 HTTP 测试验证。此问题是现有依赖安装环境限制，不是本阶段业务代码失败。

## 下一阶段

1. 在网易云开发者平台为当前 AppID 开通歌曲搜索接口权限，或确认一个已授权的替代搜索接口。
2. 重新运行真实 `803 + AUTHENTICATED_SEARCH`，直到返回 `code=200` 与数据。
3. 使用已授权 Token 验证歌曲详情和官方合规播放 URL。
4. 实现网易云官方 resolver，并通过功能开关接入现有解析链。
5. 前端任务根据后端契约实现扫码页面；本阶段不改前端。

## Context Gate

二维码登录与 Token 生命周期阶段的真实授权 Gate 已完成；搜索 Gate 被 AppID 接口权限阻塞。处理权限并得到 `code=200` 搜索结果后即停止，等待用户手动压缩并明确允许进入官方搜索、详情与播放 URL 阶段。
