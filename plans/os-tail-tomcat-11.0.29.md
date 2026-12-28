# OpsShield 尾巴收口：Tomcat 11.0.29 修 CVE-2026-118028 实现契约 v1.0（冻结 2026-12-28）

> 状态：已冻结 v1.0（2026-12-28）。
> Task ID：`os-tail-tomcat-11.0.29`
> 基线：`main` @ `cc007546e64fcbdff51bb30e4822cab476d6da40`（PR #178 合并后）。
> 判定：**必须走验收链路**——生产依赖版本变更（CVE 修复）。

## 背景（证据）

- `main` CI run 52168629851（2026-12-27，HEAD cc007546）仅 `security` job 失败；Trivy SBOM artifact 唯一 HIGH/CRITICAL 为 `CVE-2026-118028`（CRITICAL）：`org.apache.tomcat.embed:tomcat-embed-core` 11.0.25，修复版本 11.0.29。
- 同因（Tomcat 11.0.25）导致 open Dependabot PR #176/#177 的 `security` 失败；#177 另有 `static-gate` 失败（README 未命中 Spring_Boot-4.2.1），属另一 PR，不在本契约范围。

## Allowed paths（仅这 3 个文件）

1. `pom.xml` — `<tomcat.version>11.0.25</tomcat.version>` → `<tomcat.version>11.0.29</tomcat.version>`；同步该属性上方注释中的 Tomcat 版本/CVE 说明（同主版本补丁，不改其他属性/依赖）。
2. `docs/ops/sca-findings.md` — 追加 CVE-2026-118028 修复记录（严重度、组件、11.0.25→11.0.29、处置、数据源 run 52168629851 artifact）。
3. `plans/os-tail-tomcat-11.0.29.md` — 本契约副本。

## Acceptance criteria

- `pom.xml` 的 `<tomcat.version>` 为 `11.0.29`；`spring-boot-starter-parent` 仍为 4.2.0，其余依赖不变。
- 生成的 SBOM 中 `org.apache.tomcat.embed:tomcat-embed-core` 为 `11.0.29`，无 11.0.25 的 Tomcat 组件残留。
- `mvn -B test` 全量通过；不改/不弱化/不跳过断言；不改 `.trivyignore`。
- GitHub Actions PR CI 12 项全 SUCCESS（尤其 `security`；`static-gate` 仍以 Boot 4.2.0 的 README 匹配为准）。
- diff 只在 Allowed paths：`git diff --name-only origin/main...HEAD` 恰为上述 3 文件。

## Verification commands（独立 Verifier 亲跑）

- `git status --short` 与 `git rev-parse HEAD`
- `git diff --name-only origin/main...HEAD`
- `mvn -B test`
- `mvn -B -q org.cyclonedx:cyclonedx-maven-plugin:2.8.2:makeAggregateBom -DoutputFormat=json -DoutputName=bom` → 断言 `target/bom.json` 中 `tomcat-embed-core` = `11.0.29`
- `gh pr view <n> --json state,headRefOid,mergeable,statusCheckRollup` / `gh pr checks <n>`：HEAD = PR 头、12/12 SUCCESS

## Forbidden

- 不改 Boot 版本、其他依赖、其他文件、既有断言；不动 `.trivyignore`；不改 PR #176/#177 的 Dependabot 分支。
- 不部署、不发布、不打 tag、不删分支。
- 未获 Shing 批准（落 item）前不合并。
- 不读取/外泄 `.env` 凭据；不启动 Docker 栈。

## 流程

冻结契约（先提交）→ 实现 → 全量测试 + SBOM 校验 → 开 PR（base main，不合并）→ 独立 Codex Verifier 新会话亲跑 → 证据 + 人审四问呈 owner → Shing 批准落 item 后合并 → 回读 main CI。

## 人审四问（证据先填）

1. 改什么：`pom.xml` tomcat.version 11.0.25→11.0.29（+注释）、`docs/ops/sca-findings.md` 记录、`plans/os-tail-tomcat-11.0.29.md` 契约副本；共 3 文件。
2. 为何：修 CVE-2026-118028（CRITICAL，Tomcat 11.0.25；修 11.0.29），让 main CI `security` 转绿。
3. 影响：同主版本补丁，无 API/行为变更；全量测试与 12 项 CI 绿。
4. 回退：revert 合并 commit 即可回到 11.0.25（但 CVE 复现）。
