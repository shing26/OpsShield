# 契约 — OpsShield 有界排障能力检测（P1，冻结 v1.0）

## 基线
仓库 shing26/OpsShield，base = main `1fbdf2b`（2026-12-06 核实）。
事实：
- `src/main/java/com/opspilot/agent/AgentRunLauncher.java:62` `orchestrator-enabled` 默认 true；`:87-90` 脚本不是普通文件即 `throw new IOException("编排器脚本不存在: " + scriptPath)`；`resolvePython()` 解析 Python。
- Docker 运行镜像（Dockerfile:13-24）只有 JRE 与语料，没有 Python 与 `offline/agent_upstream_demo.py`。
- `src/main/resources/static/index.html:3590` POST 成功后无条件 `toast('已启动有界排障','ok')`；`:2951-2953` 按钮只按 `canArchive` 显示。
- 数字门闩：`doc_numbers` 的 `java_test_declarations` 抓 `src/test/**/*.java` 的 `@Test` 声明数，当前 **746**；README 三处（`:17` 徽章 `Java_Tests-746_Passed` 与 `Java Tests: 746 passed`、`:397`「Java 746 单测」）与 `docs/repo-map.md:28` 引用该数字。**新增 @Test 后必须同步这四处**。

## Allowed paths
- `src/main/java/com/opspilot/agent/AgentRunLauncher.java`
- `src/main/java/com/opspilot/agent/AgentRunController.java`
- `src/main/resources/static/index.html`
- `src/test/java/com/opspilot/agent/AgentRunCapabilityTest.java`（新增）
- `README.md`（只允许同步 Java 测试数 746→747 的三处）
- `docs/repo-map.md`（只允许同步同一数字）
- `plans/design-o6-capability.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 能力探测**：新增只读接口（建议 `GET /api/v1/copilot/agent-runs/capability`），返回 `{supported: bool, reason: string}`：
  - orchestrator 被显式关闭 → `supported=false, reason="disabled"`；
  - 脚本路径不是文件 → `false, "script-missing"`；
  - Python 解析不到 → `false, "python-missing"`；
  - 三者都满足 → `true, ""`。无副作用，不拉进程、不写库。
- **AC2 界面不撒谎**：能力为 false 时**不渲染**「启动有界排障」按钮，改为一条说明（写明原因档位的人话）；能力为 true 时行为不变。前端只在会话内取一次能力，失败时按「不可用」处理并在控制台留痕。
- **AC3 成功提示以真实状态为准**：`startAgentRun` 必须检查 POST 返回的 `status`；非成功态（如 `failed`）弹错误提示并带上后端原因，绝不弹「已启动有界排障」。
- **AC4 测试**：新增 `AgentRunCapabilityTest`（1 条 @Test）覆盖上述四种判定（可用真实临时文件 + 伪造 python 路径/不存在的脚本）；Java 测试数 746→747，README 三处与 repo-map 一处同步为 747。
- **AC5 门禁全绿**：
  ```
  node scripts/static-ui-check.mjs
  mvn -q -DskipTests package
  mvn -q test -Dtest=StaticUiContractTest
  mvn -q test -Dtest=AgentRunCapabilityTest
  python offline/doc_numbers.py --show
  ```
- **AC6 范围**：diff 只允许上述文件；不改 Dockerfile/compose/`offline/**`；不改 `enabled=false`「留在 running 等外部接管」的语义；宿主机形态能力不变。

## Forbidden
- 为容器形态把 orchestrator 默认关掉、或改 enabled=false 的运行语义；改 Dockerfile/compose；改 doc_numbers 基线；合并、关闭 PR。

## 实施记录（实现方填写）

### 分支与基线
- 分支：`shing26/os-capability`，独立 worktree `D:\orca\workspaces\OpsPilot — AIOps\os-capability`。
- 基线：`1fbdf2bc26fa9a80eb17d94426263e11cc64678a`（main，2026-12-06，与 `git rev-parse main` 一致）。
- 动手前 `git status --short`：空（干净）；开始时 `git rev-parse HEAD` 同上。

### 改动
1. `AgentRunLauncher`
   - 新增 `public record Capability(boolean supported, String reason)`。
   - 新增 `public Capability capability()`：判定顺序固定 **disabled → script-missing → python-missing → supported=true**。
     - `enabled=false` 直接返回 `(false, "disabled")`，不改 `launch()` 既有的「留在 running 等外部接管」语义；
     - 脚本按 `Path.of(script).toAbsolutePath().normalize()` + `Files.isRegularFile` 判定；
     - Python 与 `resolvePython()` 同口径：带路径的按普通文件判定，裸命令名（`python`）只在 `PATH` 里查同名文件（Windows 叠加 `PATHEXT`），**不执行、不拉进程、不写库**。
2. `AgentRunController`
   - 新增只读 `GET /api/v1/copilot/agent-runs/capability`（JWT 守卫内，与既有读路径同身份闸），返回 `{supported, reason}`。
   - 构造器按 `JwtService` 的既有先例拆成「Spring 双参 + 单测便捷单参」，既有 `AgentRunEndpointTest` 未改一行仍可编译。
3. `index.html`
   - 新增会话级状态 `S.agentCap / S.agentCapLoading`，登录与 `dropToken` 时复位；`renderWorkspace()` 渲染前调用一次 `ensureAgentCapability()`（成功/失败都只探测一次）。
   - `incidentHeader` 的按钮槽改为 `agentStartControl()`：能力 `true` 才渲染原按钮；`false` 改渲染一条人话说明（`disabled` / `script-missing` / `python-missing` 分别对应运维关闭 / 缺脚本 / 缺 Python）；探测中显示「正在检测…」，不先摆一个会消失的按钮。
   - 探测失败：`console.warn` 留痕并按「不可用」缓存（`reason: probe-failed`），不再重试。
   - `startAgentRun` 检查 POST 返回的 `status`：非 `running` 时从最后一条步骤取后端 `detail` 弹错误，绝不弹「已启动有界排障」。
4. 新增 `AgentRunCapabilityTest`：1 条 `@Test` 覆盖四档（真实临时脚本/解释器文件 + 不存在的脚本/解释器路径），断言 `Capability` record 相等。
5. 数字同步：`java_test_declarations` 746→747，README 三处（`:17` 徽章 URL、`:17` 徽章 alt、`:397`「Java 747 单测」）与 `docs/repo-map.md:28` 一处。

### 门禁结果（本地实跑）
```
node scripts/static-ui-check.mjs
OK · 24 通过 / 0 失败

mvn -q -DskipTests package
EXIT:0

mvn -q test -Dtest=StaticUiContractTest
EXIT:0

mvn -q test -Dtest=AgentRunCapabilityTest
EXIT:0

python offline/doc_numbers.py --show
java_test_declarations = 747
  ok README.md:397 / docs/repo-map.md:28 / README.md:17（两处）全部 = 747
python offline/doc_numbers.py --check
OK 34 条文档数字与产物一致（53 处引用全部命中且相符）
```

附带回归（不在契约门禁内，主动补跑）：
```
mvn -q test -Dtest='AgentRunEndpointTest,AgentRunBoundaryTest'
EXIT:0
```

### diff 清单（`git diff --name-only 1fbdf2b...HEAD`）
```
README.md
docs/repo-map.md
plans/design-o6-capability.md
src/main/java/com/opspilot/agent/AgentRunController.java
src/main/java/com/opspilot/agent/AgentRunLauncher.java
src/main/resources/static/index.html
src/test/java/com/opspilot/agent/AgentRunCapabilityTest.java
```

### 未做（按契约 Forbidden）
未改 Dockerfile / compose / `offline/**` / `doc_numbers` 基线；未改 `enabled=false` 的运行语义；未合并、未关闭 PR。

