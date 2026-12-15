# 网易云扫码登录后端契约

更新时间：2026-08-11

## 范围

本契约只覆盖服务端二维码授权、状态轮询、Token 安全存储和退出登录。扫码页面、二维码组件、视觉设计和前端状态机由前端任务负责，本阶段不修改任何前端文件。

所有接口前缀：`/api/music/netease/auth`。

## 用户身份

- 前端优先通过请求头 `x-pt-local-id` 传递现有浏览器本地用户 ID。
- POST 接口兼容请求体中的 `x-pt-local-id` 或 `clientId`。
- Token 按该 ID 隔离，不允许使用一个服务端全局网易云账号替代用户授权。
- `loginId` 是一次二维码流程的服务端随机 ID。旧二维码被新流程替换后，旧 `loginId` 不能继续轮询。

## 接口

### 创建二维码

`POST /api/music/netease/auth/qr/start`

成功响应：

```json
{
  "code": "0000",
  "data": {
    "status": "waiting_scan",
    "loginId": "...",
    "providerStatus": 801,
    "message": "等待扫码",
    "qrCodeUrl": "https://163cn.tv/...",
    "authorized": false,
    "updatedAt": 1786426249067
  }
}
```

### 查询并推进二维码状态

`POST /api/music/netease/auth/qr/poll`

请求体：

```json
{
  "loginId": "..."
}
```

状态映射：

- `800` → `expired`
- `801` → `waiting_scan`
- `802` → `waiting_confirm`
- `803` → `authorized`

同一用户两次真实平台轮询至少间隔 1.5 秒；更高频请求返回缓存状态。成功授权后，响应仍只返回 `authorized: true`，不会返回 `accessToken`。

### 查询本地授权状态

`GET /api/music/netease/auth/status`

该接口不调用网易云，只读取本地状态。未登录返回 `not_logged_in`。

### 退出登录

`POST /api/music/netease/auth/logout`

该接口删除当前本地用户绑定的全部网易云授权数据；官方 CLI 的退出登录同样是本地令牌删除，不存在本阶段已确认的远端注销调用。

## Token 生命周期与安全

- 二维码创建前，服务端用官方匿名登录接口获取短期 bootstrap Token。
- bootstrap Token、refreshToken、二维码 key 和最终用户 Token 都只保存在服务端。
- 官方 `803` 响应的 `accessToken` 字段是对象，内含用户 `accessToken`、`refreshToken` 和 `expireTime`；服务端解包后统一加密保存。
- 数据库存储采用 AES-256-GCM；加密密钥从开放平台 PrivateKey 进行带版本域隔离的 SHA-256 派生。
- 二维码过期、授权失效或退出时清空密文中的 Token。
- 内部读取 Token 时检查 `expireTime`；过期后标记本地授权为 `expired`，当前阶段要求重新扫码，不调用未经确认的刷新接口。
- 开放平台 PrivateKey 轮换后，已有 Token 密文不可解密，用户需要重新扫码。这是预期的安全失效行为。
- 当前未实现远端 refresh 调用；后续受保护 API 若返回授权失效，应调用服务端 `invalidateAccessToken` 并要求用户重新扫码。

## 已确认的官方调用顺序

1. `POST /openapi/music/basic/oauth2/login/anonymous`
2. `GET /openapi/music/basic/user/oauth2/qrcodekey/get/v2`
3. `GET /openapi/music/basic/oauth2/device/login/qrcode/get`

参考：[网易云音乐开放平台文档中心](https://developer.music.163.com/st/developer/document)、[官方 `@music163/ncm-cli`](https://www.npmjs.com/package/@music163/ncm-cli)。
