# 0052. 历史迁移可移植性修正：CLOB → TEXT（一次性就地修改已发布迁移）

- 状态：Accepted（2026-12-04，owner 明确批准的一次性例外；契约 `opshield-schema-portability-clob`）
- 日期：2026-12-04
- 关联：OS-B（item 40）「PG 全量迁移 IT」依赖本项先合并；`OPS.md` §1「schema 版本化」
- 基线：`origin/main` `4150d94`

## 背景

`OPS.md` 与 V8 的注释都写着同一条纪律：**已发布的迁移不许再改，加列/改约束必须新增 V2+**。
理由不是洁癖——仓库开着 `validate-on-migrate: true`，任何已迁移库的 `flyway_schema_history`
都记着旧文件的 checksum，改一个字节，下次启动就是 `Migration checksum mismatch` 退出。

但这条纪律在 2026-12 撞上了一个更硬的事实：**15 个迁移里有 4 个文件、共 6 个列用了 PostgreSQL
根本不存在的 `CLOB` 类型**。H2 认，PG 不认。于是"同一套迁移能否在真实 PostgreSQL 16 上从空库跑通"
这件事，答案是不可能——而这是 OS-B 全量迁移 IT 的前提。

两难：

- 不改：PG 上永远跑不起来，可移植性承诺作废；
- 改：已上线的 H2 库下次启动直接失败。

必须选一个，并把代价写清。owner 批准了**就地修改 + repair 升级路径**这一条。

## 决策

**就地修改 4 个迁移文件里的 6 个列，`CLOB` → `TEXT`；用 `flyway:repair` 消化既有库的 checksum 变化。**

受影响列（仅存储类型，可空性/默认值/约束/索引一律不动）：

| 迁移 | 列 |
| --- | --- |
| `V5__incidents.sql` | `diagnosis_json`、`timeline_json` |
| `V7__incident_comments.sql` | `mentions_json` |
| `V14__incident_cases.sql` | `report_md`、`tags_json` |
| `V15__agent_runs.sql` | `steps_json` |

配套三件事：

1. **`pom.xml` 增加 `flyway-maven-plugin`（`db-repair` profile）**：版本取 `${flyway.version}`
   （Boot BOM 管 `flyway-core` 的同一个属性），只在显式 `-P db-repair` 时存在，不接进应用
   启动路径，不产生运行时依赖。
2. **`scripts/schema_upgrade_drill.sh`**：可重复执行的升级演练。用 `git show 4150d94:<migration>`
   取旧文件 → 旧迁移集 migrate 到 V15（模拟已上线库）→ 写入 users 行与 ≥10k 字符 JSON →
   新文件 validate **必须先失败并列出 checksum 冲突**（证明问题真实存在，校验没被关）→
   `repair` → `validate`/`info` 无 pending → 数据逐字节读回（SHA-256 双边比对）。
3. **`OPS.md` 升级说明**：何时 repair、准确命令、旧库列类型仍是 CLOB 但 Java 映射不变。

## 为什么不用 V16「绕过」

这是本 ADR 最重要的一节，因为 V16 看起来更"守规矩"。

新增 `V16__...sql` 去 `ALTER COLUMN ... TYPE TEXT`，**旧版本仍然会在 V5 就先失败**：
Flyway 按版本顺序执行，V16 永远轮不到——V5 里那句 `diagnosis_json CLOB` 在 PostgreSQL 上
第一秒就报 `type "clob" does not exist`。V16 只能修"已经成功跑过 V1–V15 的库"，而
PostgreSQL 上这样的库根本不存在。

也就是说 V16 不是修复，是把"新装库跑不起来"这件事原样留着，同时多一份"看起来修过了"的
假象。真正要修的是**已发布文件本身**，那就必须正面处理 checksum 代价，不能绕。

## 为什么是 repair，而不是别的

- **不关 `validate-on-migrate`**：关掉校验等于让所有 checksum 漂移永久隐身，代价远大于本次收益；
  契约与 `application.yml` 都保持 `true`。
- **不清空 `flyway_schema_history`**：清空后 Flyway 会从 V1 重放，而 V1–V15 里既有
  `CREATE TABLE IF NOT EXISTS`（幂等）也有 `ALTER TABLE ... ADD COLUMN`（幂等）——看起来能过，
  但任何一处非幂等 DDL 都会在真实数据上炸，且清空历史本身就销毁了"这库是哪一版"的事实。
- **不让应用吞 checksum 错误**：那会把一次性的、可见的升级动作变成永久的、隐形的漂移。

`repair` 的语义恰好是这件事需要的：**只重写 `flyway_schema_history` 里已应用迁移的 checksum，
不重跑 DDL、不动业务数据**。升级后旧库的列类型**仍然是 CLOB**（H2 的 `CHARACTER LARGE OBJECT`），
应用侧不受影响——`JdbcTemplate` 读 CLOB 列拿到的一直是 `String`，Java 映射一行没改。

## 升级路径（管理员视角）

已有 H2 库（V1–V15 已应用，V5/V7/V14/V15 是旧 checksum）：

```bash
# 1. 先备份（账号库是唯一不可再生数据）
bash scripts/backup.sh

# 2. 停网关（H2 文件锁，见 OPS.md §1）

# 3. 对既有库重算已应用迁移的 checksum（用仓库内新迁移文件）
mvn -P db-repair flyway:repair \
  -Dflyway.url="jdbc:h2:file:./data/users" \
  -Dflyway.user="$H2_DB_USER" -Dflyway.password="$H2_DB_PASSWORD"

# 4. 确认无冲突、无 pending
mvn -P db-repair flyway:validate \
  -Dflyway.url="jdbc:h2:file:./data/users" \
  -Dflyway.user="$H2_DB_USER" -Dflyway.password="$H2_DB_PASSWORD"

# 5. 起网关，正常启动
```

新装库（空库或全新 PostgreSQL）：**什么都不用做**，迁移集本身就是 TEXT，直接 `migrate`。

`repair` 是幂等的：第二次跑会说 `not necessary` / 无冲突可修，退出码 0。

## 后果

- **好处**：同一套迁移在 H2 与 PostgreSQL 16 上都成立；OS-B 全量迁移 IT 可以开工。
  PostgreSQL 16.16 上实测 V1–V15 顺序执行全部成功，11 张表齐全，6 个列均为 `text`。
- **代价 1（已写进 OPS.md）**：已上线 H2 库必须显式跑一次 `repair`，否则启动即失败。
  这是**一次性的、有明确错误信息**的失败，不是静默损坏。
- **代价 2**：`V5/V7/V14/V15` 的 checksum 从此与 4150d94 不同。任何仍按旧 checksum
  对账的外部记录（备份清单、审计快照）需要重新取一次。
- **代价 3**：旧库的列类型仍是 CLOB，与新装库的 TEXT 存在**存储类型不一致**。
  这是有意接受的：强制迁移列类型要 `ALTER COLUMN TYPE`，在 H2 上是重写表的操作，
  收益（类型统一）小于风险（大表重写 + 回滚复杂），且应用层看不到差异。
- 旧库若将来整体迁到 PostgreSQL，走的是 OS-B 的导出/导入路径，不是本次 repair。

## 回滚

`repair` 只改历史表，因此回滚分两种：

1. **回到改动前的代码版本**（`4150d94`）：把 `flyway_schema_history` 里 V5/V7/V14/V15 的
   checksum 改回旧值即可——但**不要手改**，正确做法是从升级前的备份恢复（备份里历史表是旧
   checksum）。数据本身没被 repair 动过，所以只要历史表回退，旧代码能正常启动。
2. **撤销本次提交**：`git revert` 后，旧迁移文件恢复 CLOB，同样需要历史表回到旧 checksum
   （即从备份恢复）。若库是新装的 TEXT 库，revert 后它会在 V5 上撞 checksum——此时库是新建的，
   直接删库重建即可。

两种回滚都**不涉及业务数据丢失**：repair 不动数据，CLOB/TEXT 的读回值一致。

## 否决项

- **新增 V16 做 ALTER**：旧版本仍在 V5 失败，见上。
- **关闭 `validate-on-migrate`**：让 checksum 漂移永久隐身，代价远大于收益。
- **清空 `flyway_schema_history` 重放**：销毁版本事实，且依赖"所有 DDL 都幂等"这个未证明的前提。
- **让应用捕获并忽略 checksum 异常**：把可见的一次性升级变成永久隐形漂移。
- **同时把旧库的列 ALTER 成 TEXT**：H2 上是大表重写，应用层无收益，风险不对称。
- **只改 V5 不改 V7/V14/V15**：PostgreSQL 上仍会在 V7 就失败，等于没修。
