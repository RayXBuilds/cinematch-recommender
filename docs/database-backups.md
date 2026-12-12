# 数据库定时备份与恢复演练

[部署指南](deployment.md) · [备份脚本](../scripts/backup_database.py) · [脚本测试](../scripts/test_backup_database.py)

在仓库根目录用 Python 3.9+ 执行。脚本仅使用标准库，适用于 Linux 和 macOS。备份目录应位于支持文件锁、硬链接和目录同步的本地文件系统上，建议配合加密磁盘和异机副本。ZIP 包没有加密，包含用户资料、密码哈希、评分及个人记录。不要放在公开目录、Git 或共享下载区。

脚本只备份数据库。外部海报、训练源文件、模型训练快照、应用构建与配置需单独保存。每次运行只执行一次操作，无后台常驻进程。新建的备份目录权限为 `0700`，归档和提取文件权限为 `0600`。

## 选择备份来源

以下命令任选一组。成功时标准输出为新文件的绝对路径，失败时退出码非零。

### 项目默认 Compose

使用正在运行的 `db` 服务、容器内的 `mysqldump` 和服务账号。工作目录、Compose 项目名和启动时的环境配置应指向同一套部署。

```sh
backup="$(python3 scripts/backup_database.py compose --output "$HOME/private/cinematch/compose")"
```

### 独立 MySQL

在操作机安装与服务器兼容的 MySQL 客户端。在仓库外准备仅限当前用户读取的 `$HOME/.cinematch-backup.cnf`，权限设为 `0600`。使用 `[client]` 段配置连接地址或 Unix 套接字、端口、账号和密码。远程连接按部署要求配置 TLS。凭据不要写入命令行或定时任务。

```sh
backup="$(python3 scripts/backup_database.py mysql \
  --defaults-file "$HOME/.cinematch-backup.cnf" --database cinematch \
  --output "$HOME/private/cinematch/mysql")"
```

两个 MySQL 入口都会先导出表结构，再用 `--single-transaction` 流式导出 InnoDB 数据。不要在 Flyway 升级或改表期间运行。归档保留 `SPRING_SESSION` 和 `SPRING_SESSION_ATTRIBUTES` 的结构，跳过其中的会话数据。V12 及更早版本无需这两张表。脚本抑制数据库客户端的原始错误输出，排查失败时先检查连接、备份目录空间和数据库授权。

### 停机 H2

先正常停止所有访问同一文件库的进程，再指定实际的 `.mv.db` 文件。脚本会尝试加共享文件锁，并在发现锁冲突、文件为空或复制中发生变化时退出。参数 `--stopped` 表示操作者已确认停机，脚本不会自行停止服务。

```sh
backup="$(python3 scripts/backup_database.py h2 --source backend/.data/cinematch.mv.db \
  --stopped --output "$HOME/private/cinematch/h2")"
```

H2 是完整的文件副本，可能含有尚未过期的 JDBC 会话。

## 定时运行与保留策略

先手动完成一次备份与恢复演练。下面是可选的 Linux 用户 crontab 示例，按主机时区每日 02:15 运行，保留最近 14 份。替换项目路径、工具路径、配置文件和专用备份目录。运行用户必须能读取配置并写入目标目录。

```cron
PATH=/usr/local/bin:/usr/bin:/bin
15 2 * * * cd /srv/cinematch && timeout 2h python3 scripts/backup_database.py mysql --defaults-file /etc/cinematch/backup.cnf --output /var/backups/cinematch/db --keep 14
```

使用 Compose 时把 `mysql --defaults-file /etc/cinematch/backup.cnf` 换成 `compose`，并确认定时任务能访问正确的 Compose 项目。H2 只适合在已安排停机的窗口备份。

- 默认保留所有归档。只有显式传入 `--keep N` 才启用轮换，N 必须是正整数。新归档重新读取并校验通过、发布成功后，才清理同一目录中同来源的较早归档。并发写同一备份目录会失败。
- 来源按模式及来源路径区分。MySQL 使用配置文件路径和库名，Compose 使用运行目录和默认库名，H2 使用源文件路径。切换实例或更换配置文件指向时，应分配不同的备份目录。
- 归档名使用 UTC 时间。请监控定时任务退出码和最近一次成功备份的时间，定期从异机副本恢复演练。仓库没有为主机安装计划任务或外部告警。

## 校验与恢复

只使用来源可信的归档。重新打开终端时先把 `backup` 设为上面命令输出的实际路径。校验会检查清单、文件大小、ZIP 完整性与 SHA-256。校验不能证明来源可信，也无法替代实际恢复。

```sh
python3 scripts/backup_database.py verify "$backup"
work="$(mktemp -d)"
```

**MySQL** 请在独立测试实例上预建空库 `cinematch_restore`，准备只可写测试库的 `$HOME/.cinematch-restore.cnf`，核实主机和库名后执行。提取命令拒绝覆盖任何已有文件。

```sh
python3 scripts/backup_database.py extract "$backup" --to "$work/restore.sql" &&
  mysql --defaults-file="$HOME/.cinematch-restore.cnf" --no-login-paths \
    --default-character-set=utf8mb4 cinematch_restore < "$work/restore.sql"
```

**H2** 在新目录提取数据库，用对应版本的 H2 工具连接副本，确认库中包含预期表及数据。文件路径对应的 JDBC 地址省略 `.mv.db` 后缀，并保留原有的 `MODE=MySQL;DATABASE_TO_LOWER=TRUE` 配置。

```sh
python3 scripts/backup_database.py extract "$backup" --to "$work/cinematch.mv.db"
```

对存在会话表的 H2 副本，在对外提供服务前执行 `DELETE FROM SPRING_SESSION` 并提交，外键会同步清理会话属性。只对恢复出的副本执行这一步。最后核对两种数据库的迁移记录、电影数量、显隐状态、测试账号的片单和评分、活动模型指针。如有会话表，确认两表均为空。演练成功后按部署流程切换，使用新的会话重新登录，妥善清理提取产生的明文副本。
