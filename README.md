# 随记 · Simple_G

随记是一个可自托管的个人记账应用。支持逐笔记账、分类统计、账单导入和备份，多端共用同一个账本。

- Web 端随服务端提供，支持 CSV、TSV 和随记 JSON 导入，以及 CSV 和 JSON 导出。
- Android 端支持离线语音录入，并在恢复联网后同步待提交的新增账目。 [Android 构建说明](android/README.md)
- 微信小程序目录提供连接服务端的 SDK 和接入示例。 [小程序 SDK](ledger-server/clients/miniprogram) · [API 接入说明](docs/ledger-api-integration.txt)

## 本机运行

安装 Docker 和 Docker Compose。在仓库根目录执行以下命令，并按终端提示创建首个账号。

```sh
cd ledger-server
docker compose build
docker compose run --rm ledger node admin.mjs create-user
docker compose up -d
```

打开 [随记](http://localhost:4180) 登录，或浏览 [API 文档](http://localhost:4180/docs.html)。本机也可以使用 Node.js 24 或更新版本，在 `ledger-server` 目录执行 `npm run create-user` 和 `npm start`。

公网部署请配置自己的 HTTPS 域名。账号初始化、配置、备份及升级步骤见 [部署和备份说明](docs/deployment-and-backup.txt)。

## 开发与发布

- 服务端测试在 `ledger-server` 目录执行 `npm test`。
- Android 构建、单测及第三方组件见 [Android 构建说明](android/README.md)。
- 从已审查的 Git 提交导出源码包。将下面的 `HEAD` 换成需要发布的提交或标签。

```sh
git archive --format=tar.gz --prefix=Simple_G/ -o ../simpleg-source.tar.gz HEAD
```

项目源码采用 [MIT 许可证](LICENSE)。Android 第三方组件各自的许可证随应用打包。
