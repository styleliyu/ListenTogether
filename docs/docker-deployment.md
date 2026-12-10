# GitHub Actions、GHCR 与 Docker Compose 部署

本文是当前生产部署流程。旧的 PM2 上传方式仅用于历史参考。

## 架构与发布边界

```text
push main
  -> GitHub Actions 构建与测试
  -> GHCR 发布 web/api 两个镜像（sha-<commit> 与 main）
  -> SSH 到 deploy 用户
  -> Compose 拉取不可变 SHA 标签
  -> 健康检查通过后完成；失败时恢复上一标签
```

- 生产宿主机是腾讯云上海 Ubuntu 24.04。Nginx 管理域名和 HTTPS，站点配置位于 `/etc/nginx/sites-available/listentogether-acme` 和 `/etc/nginx/sites-available/listentogether-https`。
- Web 容器仅监听宿主机 `127.0.0.1:18080`，避开现有的 `8080` 服务。
- API 不暴露宿主机端口，只接受 Web 容器的 Docker 内网访问。
- API 通过只读挂载的 Unix socket 访问宿主机现有 PostgreSQL，数据库端口不对容器网桥或公网开放。
- 上传文件和运行时 Cookie 挂载在 `/opt/listentogether/data`。
- 业务密钥只存放于服务器 `/opt/listentogether/server.env`。

## GitHub 配置

仓库 Variables：

| 名称 | 值 |
| --- | --- |
| `PRODUCTION_ORIGIN` | `https://podcast.still-fantasy.com` |
| `PRODUCTION_WEBSOCKET_URL` | `wss://podcast.still-fantasy.com/ws` |
| `DEPLOY_HOST` | `124.220.199.203`（腾讯云上海） |
| `DEPLOY_PORT` | `22` |
| `DEPLOY_USER` | `deploy` |
| `DEPLOY_ENABLED` | 初始化期间为 `false`，完成服务器准备后改为 `true` |

仓库 Secrets：

- `DEPLOY_SSH_KEY`：专用 Ed25519 私钥，不是个人日常 SSH 私钥。
- `DEPLOY_KNOWN_HOSTS`：核验过指纹的服务器 SSH host key。

Workflow 使用仓库自动签发的 `GITHUB_TOKEN` 发布 GHCR，不需要个人 GitHub Token。首次发布后，将 `listentogether-web` 和 `listentogether-api` 两个 Package 的可见性设为 Public，服务器即可匿名拉取。

## 服务器一次性初始化

1. 从 Docker 官方仓库安装 Docker Engine 与 Compose plugin。
2. 以 root 运行 `deploy/bootstrap-server.sh`，按提示粘贴专用部署公钥。
3. 重新建立 SSH 会话，确认：

   ```bash
   ssh deploy@SERVER_IP
   docker version
   docker compose version
   id -u deploy
   id -g deploy
   ```

`docker` 组具备等同 root 的主机控制能力，因此 `deploy` 只能用于本项目自动部署，不应作为日常登录账号。

## PostgreSQL 与生产配置

当前生产环境使用宿主机 PostgreSQL 16，原 PostgreSQL 13 数据库已用逻辑备份恢复。以下是从旧 PM2 主机迁出时使用的一次性准备流程：

```bash
curl -fsSLo /root/listentogether-prepare-postgres.sh \
  https://raw.githubusercontent.com/styleliyu/ListenTogether/main/deploy/prepare-postgres-server.sh
chmod 700 /root/listentogether-prepare-postgres.sh
bash /root/listentogether-prepare-postgres.sh
```

脚本会在任何修改前校验旧环境文件，不输出密钥，并执行以下操作：

- 自动定位 `pg_hba.conf`，先备份原文件，再为现有数据库和用户增加一条仅限 Unix socket 的密码认证规则；不开放 `5432`。
- 使用 `pg_dump` 在 `/opt/listentogether/backups` 创建切换前数据库备份。
- 从旧后端 `.env` 生成 `/opt/listentogether/server.env`，把数据库连接改为 Unix socket，并把两个配置文件权限设为 `600`。
- 生成端口为 `18080`、UID/GID 与 `deploy` 用户一致的 `compose.env`。
- 复制上传文件和运行时 Cookie，并修复旧 `.env` 原先过宽的文件权限。

脚本拒绝覆盖已存在的 `server.env` 或 `compose.env`。网易私钥如果写在单行环境文件中，继续使用字面量 `\n` 表示换行。

## 迁移现有数据

首次准备会在线备份 PostgreSQL 并复制上传文件。正式切换前停止旧 PM2 后，应再次同步旧上传目录，防止准备和切换之间新增的文件遗漏。首次 Compose 验证成功前不要删除旧 PM2 目录。

目标结构：

```text
/opt/listentogether/
  compose.yml
  compose.env
  server.env
  deploy.sh
  data/
    uploads/
    qq-music-cookie.txt
  backups/
    postgres-allcanlisten-<时间>.dump
    pg_hba.conf.<时间>
```

## Nginx 站点切换

Compose 启动并且以下地址返回 `ok` 后再切换站点：

```bash
curl --fail http://127.0.0.1:18080/healthz
```

新机的 HTTPS 站点转发到 Compose Web 服务，并保留播客的唤醒入口。修改现有站点前，先核对 `/etc/nginx/sites-available/listentogether-https` 的 API、WebSocket 和唤醒规则。执行 `nginx -t` 成功后再重载 Nginx。

## 首次发布顺序

1. 保持 `DEPLOY_ENABLED=false`，合并 Workflow 到 `main`。
2. Actions 验证并发布两个镜像，但不会连接服务器。
3. 将两个 GHCR Package 设为 Public。
4. 完成服务器用户、公钥、host key、配置文件和数据备份。
5. 将 `DEPLOY_ENABLED` 改为 `true`。
6. 在 Actions 中手动运行 `Container build and deployment`，选择 `deploy=true`。
7. 后续每次推送 `main` 都会自动部署。

## 验证与回滚

每次发布至少检查：

```bash
cd /opt/listentogether
docker compose --env-file compose.env ps
curl --fail http://127.0.0.1:18080/healthz
```

还应通过浏览器验证首页、创建房间、WebSocket 双端同步和音频上传。应用仍是单 API 实例，发布会让现有 WebSocket 短暂重连，内存聊天记录会在重启时丢失。

自动部署失败时脚本会恢复 `compose.env` 中的上一镜像标签。人工回滚时，把 `IMAGE_TAG` 改为之前的 `sha-<40位提交>` 后执行：

```bash
docker compose --env-file compose.env pull
docker compose --env-file compose.env up -d --remove-orphans --wait --wait-timeout 180
```
