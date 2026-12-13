# CineMatch 部署与运行指南

[返回 README](../README.md) · [页面操作步骤](usage.md) · [推荐算法与评估入口](recommendation.md)

本文对应 2026-12-13 的实现。命令默认在仓库根目录、Bash 终端执行；需要切换目录的地方会明确标注。Windows 可使用 WSL。新版使用独立数据库，不连接旧毕业设计的数据库或运行环境。

## 1. 选择运行方式

本次片单编辑和个人资料更新无需新增数据库迁移。前后端分开发布时，先更新所有后端实例，再发布前端。旧服务可能拒绝片单资料中的 `previousName` 和 `previousDescription`。旧客户端仍可保存，但不传原值时无法检测覆盖冲突。个人资料缺少 `recommendationTracking` 时，新前端会单独读取观察设置。

短评和撤销保护也沿用现有表结构。反向代理需保留 `/api/me/reviews/{movieId}` 的响应头和请求头 `X-Review-Version`。新页面缺少读取版本时会暂停编辑并提示重试。片单撤销请求新增 `expectedStatus`。旧客户端省略版本或预期状态时仍按原接口写入，建议更新后刷新已打开的页面。

个人资料保存新增可选的 `previous` 对象，包含原昵称、简介和逗号分隔的偏好类型。新页面需要等所有后端实例更新后再发布。旧页面省略该对象时仍会按提交的整份资料保存。此变更无需数据库迁移。

| 方式 | 用途 | 页面地址 | 数据位置 | 验证情况 |
|---|---|---|---|---|
| Vite + Spring Boot | 修改前端、后端，查看开发效果 | `http://127.0.0.1:5173` | 默认 `backend/.data/` | 已本地验证 |
| 单个 JAR | 完整预览、个人服务器运行 | `http://127.0.0.1:8080` | 本文统一从 `backend/` 启动，沿用开发库 | 已本地验证 |
| Docker Compose + MySQL | 隔离应用与数据库环境 | `http://127.0.0.1:8080` | MySQL 命名卷；默认只读挂载外部海报 | CI 执行真实容器验收，结果见验收记录 |

同一 H2 文件库只运行一个应用进程。切换开发模式和 JAR 前，先在原终端按 `Ctrl+C` 停止。初次启动由 Flyway 建表并写入 **18 部种子电影**；仓库另外携带 **923 部电影的完整资料快照和 905 张扩充海报**，使用下方带片库的命令导入。

## 2. 准备环境与代码

本机开发 / 打包需要 Node.js 22.12+（项目 CI 使用 Node 22）、npm、JDK 21、Maven 3.9+ 和 Git。数据获取、片库校验与图表检查另外需要 Python 3.9+。仅走容器方式时，宿主机准备 Git、Docker Engine / Desktop 和 Compose v2 即可。

```sh
git clone git@github.com:RayXBuilds/cinematch-recommender.git
cd cinematch-recommender
node --version
npm --version
java -version
mvn -version
```

私有仓库需要 GitHub 访问权限和可用 SSH 密钥。已下载代码则直接进入该目录，不必重新克隆。`mvn -version` 中 Java 版本也应为 21；只安装 JRE 无法编译后端。

`scripts/mvn.sh` 会进入 `backend/`，将依赖缓存放入项目 `.cache/m2/`，优先使用系统 Maven，也兼容 `.tools/apache-maven-*/bin/mvn` 与 macOS 的 `.tools/jdk-*/Contents/Home`。这些工具和缓存不在 Git 中；新环境应自行安装依赖，不能依赖作者电脑的路径。普通 `java -jar` 使用当前终端的 Java，不会自动读取脚本中的隔离 JDK 设置。

## 3. 本地开发

在仓库根目录执行：

```sh
bash scripts/dev.sh --catalog
```

脚本首先校验 `data/catalog/`，使用仓库片库与海报；重复导入保留电影身份及个人记录，跳过人工编辑条目。去掉 `--catalog` 时仅启动应用，不导入快照，空库仍为 18 部种子电影。使用仓库图片时每次启动继续带该参数，或单独配置 `APP_CATALOG_POSTER_DIRECTORY`。

脚本首次自动安装前端锁文件依赖，同时启动后端与 Vite。等待后端出现启动完成日志、前端显示访问地址后，打开 `http://127.0.0.1:5173`。后端监听 `127.0.0.1:8080`，前端将 `/api` 和 `/images/catalog` 请求代理过去。按 `Ctrl+C` 停止两端。

如果需要分别查看日志，使用两个终端，均先进入仓库根目录：

```sh
# 终端 A：后端，使用仓库片库
python3 scripts/check_catalog_bundle.py
export APP_CATALOG_IMPORT_FILE="$PWD/data/catalog/movies.json"
export APP_CATALOG_POSTER_DIRECTORY="$PWD/data/catalog/posters"
bash scripts/mvn.sh spring-boot:run
```

```sh
# 终端 B：前端
npm --prefix frontend ci
npm --prefix frontend run dev
```

前端修改会热更新；当前后端没有配置 DevTools，修改 Java 后需要重启。切换分支或更新依赖锁文件后重新执行 `npm --prefix frontend ci`；`dev.sh` 只在 `node_modules` 不存在时安装依赖。

[Vite 配置](../frontend/vite.config.ts) 同时代理 `/api` 与 `/images/catalog`，扩充海报可以直接在 5173 预览。后端不在 8080 时，启动 Vite 前设置 `CINEMATCH_API_TARGET=http://127.0.0.1:其他端口`；种子图片仍随前端提供。

## 4. 构建并执行完整程序

先停止使用相同端口和 H2 文件库的旧进程。在仓库根目录执行：

```sh
bash scripts/build.sh
```

该脚本按锁文件安装前端依赖，执行 TypeScript 检查与生产构建，再运行 Maven `clean verify`，将页面打入 `backend/target/cinematch-2.0.0-SNAPSHOT.jar`。

CI 用 `python3 scripts/check_web_bundle.py` 核对 JAR 中静态资源的名称、唯一性和内容。可在项目根目录执行同一命令。若手动增量打包后报告旧文件，运行 `bash scripts/build.sh` 重新完整构建并再检查一次。

将构建结果复制为独立运行文件，再从 `backend/` 启动，以保持数据路径一致：

```sh
mkdir -p .cache/runtime
release_id="$(date +%Y%m%d-%H%M%S)"
cp backend/target/cinematch-2.0.0-SNAPSHOT.jar ".cache/runtime/cinematch-${release_id}.jar"
cd backend
java -jar "../.cache/runtime/cinematch-${release_id}.jar" \
  --app.catalog.import-file=../data/catalog/movies.json \
  --app.catalog.poster-directory=../data/catalog/posters
```

访问 `http://127.0.0.1:8080`。这个模式不再需要 Vite、Node 或独立前端服务；运行机器只需 Java 21 和数据目录；扩充资料与海报未内嵌 JAR，需同时保留 `data/catalog/` 或指定等价的绝对路径。导入后可以去掉 `import-file` 参数，每次启动仍需保留 `poster-directory` 参数。前台执行时日志输出到当前终端，`Ctrl+C` 正常停止。服务器持续运行可交给 systemd 等进程管理器，保持工作目录、环境变量和数据目录权限一致；仓库目前没有现成的 systemd 单元文件。

每次发布使用新的运行 JAR 文件名，不要覆盖正在运行的文件，也不要直接运行下一次 `clean` 会删除的构建产物。`.cache/runtime` 只是本机副本，正式服务器可使用自己的版本目录。

在另一个终端执行只读检查：

```sh
curl --fail --silent --show-error 'http://127.0.0.1:8080/api/movies?size=1'
curl --fail --silent --show-error 'http://127.0.0.1:8080/api/recommendations'
curl --fail --silent --show-error 'http://127.0.0.1:8080/api/session'
```

预期分别返回带 `items/total/page/size` 的电影页、最多 12 条推荐的数组、带 `user/csrfToken` 的会话对象；未登录时 `user` 为 `null`。再打开首页及任意详情页，刷新详情地址应仍可显示。当前没有 `/actuator/health`，不要把该地址的 404 当成启动失败。

## 5. 初始化管理员

普通账号可在页面注册。管理员必须在应用启动前通过环境变量创建，没有默认管理员密码。先停止应用，在 **Bash** 终端、仓库根目录执行：

```sh
read -r -p '管理员账号：' ADMIN_USERNAME
read -r -s -p '管理员密码：' ADMIN_PASSWORD
printf '\n'
export ADMIN_USERNAME ADMIN_PASSWORD
bash scripts/dev.sh
# 停止应用后清理当前终端中的变量
unset ADMIN_USERNAME ADMIN_PASSWORD
```

需要 JAR 模式时，将 `bash scripts/dev.sh` 换成上一节的启动命令；环境变量也会传给 Java 进程。macOS 默认 zsh 用户可先执行 `bash` 再运行此段。

账号需为 3–32 位小写字母、数字或下划线；密码至少 12 个字符且不超过 72 个 UTF-8 字节。两项都留空时不创建管理员，只设置其中一项或格式不合法会导致启动失败。**仅当用户名不存在时创建**；同名普通用户不会自动提权，已有管理员的密码也不会被该设置重置。应选择尚未注册过的管理员账号。

启动后用该账号登录，头像菜单进入“内容管理”或访问 `/admin`。当前后台支持电影维护、用户概览和统计，没有用户角色修改或密码重置页面。

## 6. 配置项与数据目录

本地脚本和 `java -jar` **不会自动读取 `.env`**；用终端 `export` 设置环境变量。`.env` 仅由本项目的 Docker Compose 配置读取。

| 配置 | 默认值 / 含义 |
|---|---|
| `PORT` | `8080`；改后端端口时也需同步 Vite 代理目标 |
| `BIND_ADDRESS` | 本机运行 `127.0.0.1`；Docker 镜像内为 `0.0.0.0` |
| `DATABASE_URL` | H2 文件 `./.data/cinematch`，含 MySQL 兼容配置，见下方完整例子 |
| `DATABASE_USERNAME` / `DATABASE_PASSWORD` | H2 默认 `sa` / 空密码；MySQL 使用独立数据库账号 |
| `ADMIN_USERNAME` / `ADMIN_PASSWORD` | 可选，仅用于首次创建指定管理员 |
| `COOKIE_SECURE` | 默认 `false`；HTTPS 对外服务设 `true`，本机 HTTP 保持 `false` |
| `SESSION_JDBC_ENABLED` | 默认 `false`，设为 `true` 时用同一数据库共享登录会话 |
| `--server.servlet.session.timeout` | 默认 `7d`，两种会话模式共用空闲超时 |
| `--app.auth.rate-limit.enabled` | 默认 `true`，限制通过 CSRF 校验的登录和注册请求 |
| `--app.auth.rate-limit.login-per-minute` / `register-per-minute` | 默认每个来源每分钟补充 40 次登录和 20 次注册额度，初始满额 |
| `--app.performance.min-requests` / `error-percent` | 每个接口默认至少 20 次请求，服务端错误占比达到 5% 告警 |
| `--app.performance.slow-ms` / `slow-percent` | 默认耗时达到 1,000 毫秒视为慢请求，慢请求占比达到 10% 告警 |
| `--app.catalog.poster-directory=...` | 默认相对目录 `./.data/catalog-posters`，映射 `/images/catalog/**` |
| `--app.catalog.import-file=...` | 默认不导入；指定后在启动时执行一次目录事务导入 |

表中 `--` 开头的参数追加在 JAR 命令后。使用 Compose 时，可以在应用服务的 `command` 列表中传入参数。每组参数中第二个名称使用与第一个相同的前缀。

登录、注册的限额按进程、来源地址和操作分别计算，成功或失败都会消耗额度。满额时允许瞬时使用相应次数，此后匀速补充。超限返回 HTTP 429 和以秒计的 `Retry-After`。反向代理环境应确认应用实际看到的客户端地址。未解析真实来源时，多个用户可能共用代理的额度。需要全局限额时应在统一入口协调。

告警按方法和路由模板独立统计最近约 5 分钟的数据。每 10 秒检查一次，可按 `API alert` 搜索日志。告警、恢复或样本不足时记录状态变化，未对接外部通知。过滤器处理的请求不在 MVC 指标内。

数据库和图片的相对路径都以**进程工作目录**为准。`scripts/mvn.sh` 固定进入 `backend/`，本文的 JAR 命令也如此；换了启动目录可能看到一个新建的 18 部电影库，而原数据仍在原位置。服务器建议使用绝对路径，下面的 `/absolute/path` 必须替换为已创建、应用用户可写的真实目录：

```sh
export DATABASE_URL='jdbc:h2:file:/absolute/path/cinematch-data/cinematch;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE'
# 从 backend/ 启动，替换为上文实际生成的运行 JAR 文件名
java -jar ../.cache/runtime/cinematch-RELEASE.jar \
  --app.catalog.poster-directory=/absolute/path/cinematch-data/catalog-posters
```

数据库文件不能放在公开静态目录中；海报目录只包含可公开访问的图片。应用和 Flyway 自动创建 / 迁移表，不必手工执行旧项目 SQL。

## 7. 扩充电影目录

### 使用仓库内的 923 部电影

无需访问上游数据服务。开发模式直接使用第 3 节的 `bash scripts/dev.sh --catalog`；JAR 使用第 4 节的两项参数。先在仓库根目录运行 `python3 scripts/check_catalog_bundle.py`，再停止占用同一数据库的旧进程、备份并启动。日志应出现 `Catalog import complete`：全新种子库首次新增 905、更新 18；未编辑的完整库再次导入新增 0、更新 923。

快照只含电影资料；账号、片单、个人评分与已训练模型不随此步骤恢复。导入不会删除其他电影，也不会覆盖后台人工编辑的条目；已有库的总数可能多于或少于 923。每个电影的历史参考分、来源 URL、快照年份和图片来源都保存在仓库中，详见 [数据来源](data-sources.md)。

### 7.1 获取公开目录并事务导入

在仓库根目录执行，需要网络和 Python 3 标准库：

```sh
python3 scripts/fetch_movie_sources.py
python3 scripts/prepare_public_catalog.py --limit 1000
```

生成 `.cache/catalog/ready-catalog.json`、校验报告及 `backend/.data/catalog-posters/` 海报。`--limit 1000` 是处理上限，最终数量受资料匹配、字段和图片校验影响，不保证导入 1,000 部。来源及使用范围见 [公开电影目录](data-sources.md)。

停止应用并按第 9 节备份数据，确保已构建最新 JAR，然后从仓库根目录执行下面的一次性导入启动；替换 `RELEASE` 为现有运行文件的时间戳：

```sh
cd backend
java -jar ../.cache/runtime/cinematch-RELEASE.jar \
  --app.catalog.import-file=../.cache/catalog/ready-catalog.json
```

日志应出现 `Catalog import complete` 和创建 / 更新 / 跳过数量。读取 `/api/movies?size=1` 的 `total` 并抽查详情、海报和来源页。下次普通启动去掉导入参数。

此路径整批事务导入，歧义或校验异常会回滚；重复执行按来源匹配更新，保留电影 ID、片单和个人评分，跳过人工编辑过的电影，不自动删除电影。文件缺失或来源请求失败时先检查报告，不必删除数据库重来。

### 7.2 通过管理员 API 导入自己的 JSON

程序运行时，在仓库根目录先验证文件：

```sh
python3 scripts/import_catalog.py docs/demo-catalog.json
```

这一步不写数据。准备自己的 `catalog.json` 后，用第 5 节的交互输入方式设置**已存在管理员**的环境变量，再执行：

```sh
python3 scripts/import_catalog.py catalog.json --apply --base-url http://127.0.0.1:8080
unset ADMIN_USERNAME ADMIN_PASSWORD
```

脚本负责登录和 CSRF，按原片名与年份精确匹配。它是逐条 API 写入，失败时之前成功的条目仍保留，**不具备 7.1 的整批回滚语义**。远程地址必须使用 HTTPS。

## 8. Docker Compose 与 MySQL

CI 使用真实 MySQL 8.4 运行 API 契约，再构建并启动下面的 Compose 镜像，检查重启后的数据保留。具体通过记录见 [验收记录](verification.md)。先停止占用本机 8080 的应用，在仓库根目录执行：

```sh
docker --version
docker compose version
cp .env.example .env
```

编辑 `.env`，填写 `DATABASE_PASSWORD`、`MYSQL_ROOT_PASSWORD`，可选填写管理员账号和密码。不要覆盖已有 `.env`。然后执行：

```sh
mkdir -p backend/.data/catalog-posters
docker compose config --quiet
docker compose up --build -d
docker compose ps
docker compose logs --tail=100 app
```

构建会安装依赖、打包前端并运行后端验证，因此需要网络。等待 MySQL 健康检查通过、应用启动完成后，按第 4 节访问页面和 API。应用通过 Compose 内网连接 MySQL 8.4 的独立 `cinematch` 数据库，宿主机只暴露 `127.0.0.1:8080`。

如应用反复执行相同 SQL，可在 `.env` 设置 `MYSQL_PREPARED_STATEMENTS=true`，再执行 `docker compose up -d app`。默认关闭。开启后 MySQL 驱动复用服务端预编译语句，每条连接最多缓存 64 项，SQL 长度限制为 2,048。多实例需按连接总数估算占用，结合 `SHOW GLOBAL STATUS LIKE 'Prepared_stmt_count'` 和 `SHOW VARIABLES LIKE 'max_prepared_stmt_count'` 检查数据库余量。共享账号的曝光写入仍受行锁限制。设回 `false` 并重建应用容器即可关闭缓存，不需调整数据库结构。

停止使用 `docker compose down`；再次运行使用 `docker compose up -d`。普通 `down` 保留 `movie-data` 命名卷，`down -v` 会删除数据库卷，不能作为常规停止或升级命令。已有 MySQL 卷不会因修改 `.env` 自动修改数据库密码；需要先在数据库中执行账号密码变更并同步应用配置。

默认镜像只有种子目录，`.data/` 和 `data/` 不进入镜像。仓库提供可选的 `compose.catalog.yml`：只读挂载已提交的 JSON 和海报，并显式启用启动导入。按上方设置好 `.env`、备份已有 MySQL 后，运行：

```sh
docker compose -f compose.yml -f compose.catalog.yml config --quiet
docker compose -f compose.yml -f compose.catalog.yml up --build -d
docker compose -f compose.yml -f compose.catalog.yml logs --tail=100 app
```

新库得到 923 部电影。再次 `up` / `restart` 时始终使用相同的两个 `-f` 参数，确保海报挂载一致；重复启动导入幂等，保留电影身份与用户交互，并跳过人工编辑电影。停止使用 `docker compose -f compose.yml -f compose.catalog.yml down`，不要加 `-v`。CI 在默认容器持久化验收之后，使用此覆盖文件导入、逐字段核对 923 部电影及所有图片，再重启验证重复导入。

使用自己重新获取的资料时，沿用 `compose.yml` 的默认海报挂载（可在 `.env` 配置 `CATALOG_POSTER_DIRECTORY`），另建覆盖文件将 `.cache/catalog/ready-catalog.json` 只读挂到 `/app/catalog-import.json`，并设置同样的导入参数。不要覆盖仓库内的 `compose.catalog.yml`。

已有独立 MySQL 服务也可直接供 JAR 使用：将 `DATABASE_URL` 设为 `jdbc:mysql://数据库主机:3306/cinematch?characterEncoding=utf8&connectionTimeZone=UTC`，配置用户名、密码，预先创建独立空库并授予应用用户迁移所需权限，再启动 JAR。不要使用旧项目 schema。H2 与 MySQL 之间目前没有一键数据迁移脚本，切换连接并不会搬迁已有账号、片单和评分。

直接运行 JAR 时，Compose 的 `MYSQL_PREPARED_STATEMENTS` 开关不生效。如需同样的缓存策略，在 MySQL 的 `DATABASE_URL` 末尾追加 `&cachePrepStmts=true&useServerPrepStmts=true&prepStmtCacheSize=64&prepStmtCacheSqlLimit=2048`。H2 沿用原地址。

对外服务需要 HTTPS 入口，将页面、`/api` 和 `/images` 一并转发到应用，并设置 `COOKIE_SECURE=true`。本机 HTTP 开启 Secure Cookie 会导致登录状态无法正常保持。

默认登录会话保存在进程内存中，重启后需重新登录。在多个实例共用 MySQL 时，可为每个实例设置 `SESSION_JDBC_ENABLED=true`，沿用 `JSESSIONID`。所有实例应使用相同版本、数据库和 Cookie 配置。共享模式下，若浏览器还持有有效 Cookie，应用重启后会话仍可使用。H2 文件库仍只允许一个进程使用。

切换会话模式时安排用户重新登录，避免不同模式的实例同时接收流量。停用共享模式不会自动清除旧记录，再次启用前应处理仍有效的旧会话。限制会话表读写权限，恢复备份时按[恢复指南](database-backups.md)处理会话。

排查连接池拥塞时，在各实例的管理员「接口性能」页多次刷新，观察等待线程数和超时次数的增量。若获取连接变慢且连接占用或事务耗时也长，先核对数据库慢查询、锁等待和后台任务。容量测试可通过 Spring Boot 的 `SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE` 调整单实例上限，给其他实例、运维和备份连接留出余量。JDBC 会话优化沿用已有自动提交设置，无需修改全局事务或数据库配置。

## 9. 备份、更新与回退

[数据库定时备份与恢复演练](database-backups.md) 说明了 Compose、独立 MySQL、停机 H2 的操作，以及定时执行、历史归档保留和恢复验证。脚本不会安装定时任务，默认保留所有归档。首次使用请在独立数据库完成恢复演练。

在项目根目录执行以下命令可备份默认 Compose 的 MySQL。导出时不要同时进行结构迁移。使用自定义 Compose 项目名时先设置相同的 `COMPOSE_PROJECT_NAME`。

```sh
backup="$(python3 scripts/backup_database.py compose --output "$HOME/private/cinematch/compose")" &&
  python3 scripts/backup_database.py verify "$backup"
```

MySQL 归档包含会话表结构，跳过会话行。H2 是停机文件副本，启用 JDBC 会话时需在恢复副本上清空旧会话后再上线。归档未加密，应存入受保护的目录并另存异机副本。外部海报、训练目录、配置、实际运行的 JAR 与对应源码需单独保存。

更新顺序：记录当前版本 → 备份 → 构建新版本 → 停止旧应用 → 使用新运行文件 / 镜像启动 → 检查迁移日志、页面、登录和个人记录。已发布 Flyway 迁移不要改写，结构调整新增 `V...__...sql`。数据库已升级时不能仅换回旧 JAR 就假定兼容；回退应停机，保留失败现场，恢复配套数据库备份和旧版本程序。

从 V7 升级时，先备份数据库。V8 在 H2 和 MySQL 上为现有电影默认开启展示，新增永久删除来源记录表。仅升级后删除且带来源 URL 的电影能自动阻止同一来源再次导入。之后 Flyway 按数据库类型加载迁移文件。

- H2 执行 V9，替换片单状态约束，再跳过 MySQL 专用 V10。
- MySQL 从 V8 直接执行 [V10](../backend/src/main/resources/db/mysql/V10__catalog_browse_indexes.sql)，新增热度、评分、上映年份三组浏览索引。跳过 H2 专用 V9 属于正常行为。大表升级应预留建索引的磁盘空间和时间，优先在低流量时段执行。样本空间和写入开销见 [验证记录](verification.md#2026-12-13-片库检索与并发读取)。
- 两种数据库随后都执行 [V11](../backend/src/main/resources/db/migration/V11__catalog_revision.sql) 和 [V12](../backend/src/main/resources/db/migration/V12__training_lease.sql)。升级前等待正在执行的训练结束，停止所有旧版实例并备份数据库。旧版未完成的训练没有租约，新版启动时会将其标记为失败。请勿混跑新旧版本。
- [V13](../backend/src/main/resources/db/migration/V13__shared_sessions.sql) 在 H2 和 MySQL 创建会话表和属性表，默认内存模式不往这两张表写会话。实测记录见 [运行维护验证](verification.md#2026-12-13-会话限流备份与告警)。
- [V14](../backend/src/main/resources/db/migration/V14__recommendation_feedback_attribution.sql) 给推荐观察表增加隐藏时间和曝光序号，保留旧数据，不回填历史隐藏。升级前[备份数据库](database-backups.md)，全部实例升级后再训练 v2 模型。新版本读取 v1 模型时沿用原排序，不自动重训。使用 `--app.recommender.sparse-ranking=false` 可关闭少量评分修正。旧程序无法读取 v2 模型，降级前参照[模型维护说明](recommendation-models.md)。
- [V15](../backend/src/main/resources/db/migration/V15__recommendation_experiment.sql) 为推荐请求增加可空的实验编号、分组，为观察明细增加可空的长尾标记。升级前备份，先让全部实例完成升级。`TAIL_EXPERIMENT` 默认为空。以相同的非空编号重启所有实例可开始一次[长尾对照实验](recommendation-tail-evaluation.md)，清空并重启可停止。该开关不控制模型训练。
- 样本加权复用 V15 和 v2 模型。试验时设置 `CONFIDENCE_EXPERIMENT=confidence-01`，保留 `TAIL_EXPERIMENT` 为空及 `CONFIDENCE_RANKING=false`。若决定对所有符合条件的用户开启，清空实验编号后设置 `CONFIDENCE_RANKING=true`。两种实验同时开启或样本加权实验与全量开关同时开启会导致启动失败。所有实例保持相同配置。回退时清空两个实验编号，设置 `CONFIDENCE_RANKING=false` 并重启。详见[实验说明](recommendation-confidence-evaluation.md)。
- MySQL 执行 [V16](../backend/src/main/resources/db/mysql/V16__recommendation_run_precision.sql)，将推荐请求的创建时间改为 `TIMESTAMP(6)`，已有整秒数据保持原值。H2 默认已有微秒精度，直接进入 V17。
- [V17](../backend/src/main/resources/db/migration/V17__exposure_order_lookup.sql) 在两种数据库中为已曝光卡片回填账号编号，再建曝光序号索引。升级前备份并停止所有旧实例，避免旧版在回填后写入缺少账号编号的曝光。为改表、回填和建索引预留维护时间及磁盘空间。启动新版后核对迁移日志，再开放流量。可用下列只读查询检查异常记录数，正常为 0。

```sql
SELECT COUNT(*) FROM recommendation_observations o
JOIN recommendation_runs r ON r.id = o.run_id
WHERE (o.exposed_at IS NOT NULL AND (o.exposure_user_id IS NULL OR o.exposure_user_id <> r.user_id))
   OR (o.exposed_at IS NULL AND o.exposure_user_id IS NOT NULL);
```

- [V18](../backend/src/main/resources/db/migration/V18__library_recent.sql) 给片单和评分分别增加按账号、更新时间、电影编号排序的索引，同时覆盖状态或星级。升级无需改写用户数据。大表建索引会占用磁盘和数据库资源，升级前备份，预留维护时间。索引需随片单与评分写入维护。

实例默认每 5 秒检查一次 `catalog_revision`。可用 `--app.catalog.revision-poll-ms=5000` 调整间隔，单位为毫秒。通过管理接口保存后本机立即清缓存，其余实例在下一次成功检查后更新。直接执行电影表 SQL 不会自动递增版本。使用启动参数训练时，只在执行训练的实例上设置，完成后移除。详见 [训练操作指南](recommendation-models.md) 和 [双实例验证](verification.md#2026-12-13-推荐召回与跨实例协调)。

前后端分开发版时，先让所有后端实例支持 `PUT /api/me/collections/{id}/details` 和 `PUT /api/me/collections/{id}/cover`，再发布前端。资料与封面分开保存，旧客户端仍可使用原有整体更新接口。两项接口无需新增迁移。

片单选择器和隐藏列表分页还使用 `GET /api/me/collections/choices`、`POST /api/me/collections/with-movies` 和 `GET /api/me/feedback/page`。备注更新支持可选的 `previousNote`，成功时返回保存后的 `note`，原文冲突时返回 409。先升级全部后端实例，确认新接口可用后再切换前端。旧客户端仍可访问完整列表。上述变更不增加数据库版本。

升级后核对三种排序和关键词结果。用测试账号依次保存想看和评分，重新打开详情与片单核对短评和看过状态。

## 10. 常见问题

| 现象 | 检查与处理 |
|---|---|
| Maven 找不到或 Java 版本不对 | 检查 `mvn -version`、`JAVA_HOME`；脚本启动和手工 Java 启动的 JDK 可能不同 |
| 8080 / 5173 被占用 | 检查是否还运行预览、另一个开发终端或容器；先停止对应服务 |
| H2 提示文件被占用 | 同一库只允许一个应用实例；不要同时启动 `dev.sh` 和 JAR |
| 启动后只剩 18 部电影 / 账号消失 | 检查工作目录与 `DATABASE_URL`，可能连到了另一个新建数据库 |
| 5173 的扩充海报加载失败 | 检查后端是否启动、`CINEMATCH_API_TARGET` 是否正确，以及海报文件是否存在 |
| 8080 海报 404 | 检查 `poster-directory`、文件是否存在；容器检查海报卷是否仍挂载 |
| 注册 / 保存返回 403 | 过期会话会清理私人状态并弹出登录，重新登录后主动重试；手工请求须先获取会话 CSRF token 并携带 Cookie 和 `X-XSRF-TOKEN` |
| 登录或注册返回 429 | 按 `Retry-After` 指定的秒数等待，若多人同时受限，检查代理后的来源地址与每个进程的限额 |
| 登录后立即变成游客 | HTTP 本地运行确认 `COOKIE_SECURE=false`；固定使用同一个主机名，勿混用 localhost 与 127.0.0.1 |
| 管理员未创建 | 检查账号格式、密码字节数、环境变量是否传入；同名账号已存在时不会自动提权或改密码 |
| Compose 新密码无效 | `.env` 初始化密码只作用于新数据库；已有卷需要显式修改 MySQL 账号密码 |
| 推荐不足 12 部或为空 | 清除临时筛选；候选可能都被收藏、评分或隐藏，参考 [算法说明](recommendation.md) |

## 11. 开发检查与验收

在仓库根目录按所改内容执行；完整发布构建用 `bash scripts/build.sh`：

```sh
npm --prefix frontend run typecheck
npm --prefix frontend run format:check
bash scripts/mvn.sh test
python3 -m unittest discover -s scripts -p 'test_*.py'
python3 scripts/import_catalog.py docs/demo-catalog.json
python3 scripts/generate_architecture.py --check
```

普通后端测试使用隔离测试库。没有配置 MovieLens 路径时，大型离线评估会跳过，不影响普通测试；专门评估的命令、输出及指标解释见 [算法文档](recommendation.md)。页面操作可按 [使用与验收步骤](usage.md) 执行，历史验收记录见 [verification.md](verification.md)。


### 自动浏览器和真实数据库验收

先生成供测试使用的完整 JAR，确保 `JAVA_HOME` 指向 JDK 21，18080 / 18081 未被占用：

```sh
bash scripts/build.sh
(cd frontend && npx playwright install chromium)
npm --prefix frontend run test:e2e
```

测试自动启动 18080 的 Vite 和 18081 的独立内存 H2 后端，结束后停止；不连接 `backend/.data/cinematch`。覆盖桌面与 390px 手机的筛选、注册、评分撤销、命名片单、曝光设置、会话过期与账号切换、管理员专题；报告在 `frontend/playwright-report/`。Linux CI 可用 `npx playwright install --with-deps chromium` 安装系统依赖。已有兼容 Chromium 时可以显式设置 `PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH`，默认使用 Playwright 安装的版本。

要复现 CI 的并行模式，还需要空闲的 18083 端口和足够运行两个 JVM 的内存。桌面项目访问 Vite，手机项目直接访问 18083 上的打包应用。两者各用一个工作进程、独立 H2 数据库和临时训练目录。每次改动前端都要先重新打包，确保手机项目使用最新页面。

```sh
SESSION_JDBC_ENABLED=true CINEMATCH_E2E_SPLIT=true npm --prefix frontend run test:e2e
```

已安装并运行 Docker 的环境，用 Testcontainers 启动临时 MySQL 8.4：

```sh
bash scripts/mvn.sh -Dcinematch.mysql=true verify
```

它对 H2 与真实 MySQL 运行相同 HTTP 契约，包括全部 Flyway 迁移、权限、分页、合集、观察及事务回滚。没有这个参数时 MySQL 契约跳过，不代表已经验证 MySQL。CI 另外执行 `scripts/verify_container.py`，对实际 Compose 镜像检查深层路由、健康状态、海报挂载，并重启数据库及应用检查用户、评分和合集持久化；该脚本写入测试账号，专供隔离验收环境，不要指向个人数据服务。

`GET /api/health` 执行轻量数据库连通检查，成功为 `200 {"status":"UP"}`，不可用为 503。它不返回连接串或异常详情。

## 推荐模型训练与升级

V7 新增模型版本与活动指针；升级前停服务备份数据库，模型权重随数据库保存，训练源与快照单独备份。Compose 的 `model-data` 卷持久化 `.data/recommender`。准备历史评分、建立电影映射、后台训练、启用和回退的完整步骤见 [可训练推荐模型](recommendation-models.md)。普通启动不自动训练；原混合推荐在没有模型时继续可用。
