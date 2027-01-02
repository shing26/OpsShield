package com.opspilot.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * opspilot.* 配置聚合，全部不可变 record。
 *
 * <p>P2（2026-09-19 外部评审核实采纳）：非法值必须在<b>启动期拒绝</b>，不得静默生效。
 * 此前全 record 零校验，实测锐边：{@code inflight-threshold=-1} 会让降级状态机的
 * {@code inflight >= threshold} 恒真 = <b>永久 L1（向量腿永远被摘）且无任何告警</b>；
 * {@code llm-timeout-seconds=0} 等于每次调用立即超时→熔断常开。约束只挡"会让系统静默走错"
 * 的值；边界值（如 min-relevance=0 表示关闭拒答门控）是合法语义，不挡。
 * 验收：{@code OpsPilotPropertiesValidationTest}（ApplicationContextRunner 断言启动失败
 * 且报错含字段名；正例用全量合法值）＋ 活体启动复验（打包 jar 带
 * {@code --opspilot.degrade.inflight-threshold=-1} → exit=1 且报错点名该字段；
 * 真实 yml 合法值启动零校验告警、推进到 Tomcat/H2 才因本机未起 Redis 中止）。
 *
 * <p>B3（2026-09-21 补）：{@code connect-timeout-ms} / {@code read-timeout-ms} 是
 * <b>socket 层的最后一道</b>。此前只有 LLM 一路有显式超时（{@code LlmClient} 自己
 * connect 5s + 请求级 {@code llm-timeout-seconds}），而精排、embedding、ES 三路全靠
 * 底层客户端默认值——那些默认值多数是"无限等"，一个卡住的连接会一直占着线程。
 * <p>取值口径：<b>socket 超时必须比业务级预算松</b>。检索腿的业务预算是
 * {@code retrieval.leg-timeout-ms}（4500ms，取 embedding 观测 P99 3.7s + 余量），
 * 若 socket 读超时也压到同一量级，两者会赛跑，最后抛出的是原始 socket 异常而不是
 * 业务降级——降级状态机就收不到它该收的信号。所以这里是"兜底"不是"SLO"。
 */
@Validated
@ConfigurationProperties(prefix = "opspilot")
public record OpsPilotProperties(
        @Valid DashScope dashscope,
        @Valid Storage storage,
        @Valid Es es,
        @Valid Qdrant qdrant,
        @Valid Jwt jwt,
        @Valid Cache cache,
        @Valid Storm storm,
        @Valid Retrieval retrieval,
        @Valid Degrade degrade,
        @Valid Alert alert,
        @Valid Citation citation
) {

    /**
     * 规范构造（九参，含 {@code storage}）上显式标注 {@code @ConstructorBinding}。
     *
     * <p>为什么必须显式：本 record 另有一个八参便捷构造（见下），于是 Spring 无法自行判定
     * 该用哪个——实测表现为启动期 {@code No default constructor found}，
     * 连带 {@code OpsPilotPropertiesValidationTest} 全红。标注之后绑定面是确定的：
     * 配置绑定只走九参规范构造，八参那个纯给单测用。
     */
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public OpsPilotProperties {
    }

    /**
     * 八参便捷构造：**存储模式缺省为 live**。
     *
     * <p>为什么留这个口：本 record 被大量单测按位置构造，而"这次跑的是哪个存储后端"在那些用例里
     * 从不关心（它们只验领域逻辑）。让它们全部补一个 {@code new Storage("live")} 参数，
     * 只会把一次装配变更摊成几十处与断言无关的噪音。缺省值与 {@code application.yml} 的
     * {@code ${STORAGE_MODE:live}} 和装配侧 {@code matchIfMissing=true} 三处一致——
     * 这三个"默认 live"必须同口径，否则"没配就是 live"会在不同路径上给出不同答案。
     */
    public OpsPilotProperties(DashScope dashscope, Es es, Qdrant qdrant, Jwt jwt, Cache cache,
                              Storm storm, Retrieval retrieval, Degrade degrade) {
        this(dashscope, new Storage("live"), es, qdrant, jwt, cache, storm, retrieval, degrade, null, null);
    }

    /** 九参兼容构造（ADR-0035 之前的位置参数调用点）：alert 段缺省。 */
    public OpsPilotProperties(DashScope dashscope, Storage storage, Es es, Qdrant qdrant, Jwt jwt,
                              Cache cache, Storm storm, Retrieval retrieval, Degrade degrade) {
        this(dashscope, storage, es, qdrant, jwt, cache, storm, retrieval, degrade, null, null);
    }

    /**
     * {@code alert} 的**空值兜底**：整个 {@code opspilot.alert.*} 缺失时 Spring 会把嵌套 record
     * 绑成 {@code null}。默认值与 {@code application.yml} 的 30 天 / 每租户 500 条同口径；
     * 真实部署以配置为准（契约 AC6：阈值不得写死）。
     */
    @Override
    public Alert alert() {
        return alert == null ? new Alert(null, null, null) : alert;
    }

    /** {@code citation} 的空值兜底：整段缺失时按 180 天 / 0.90 / 0.97 判定（与 application.yml 同口径）。 */
    @Override
    public Citation citation() {
        return citation == null ? new Citation(null, null, null) : citation;
    }

    /**
     * 存储后端开关（ADR-0022）：{@code live}=真中间件（ES/Qdrant/Redis，缺则启动失败），
     * {@code memory}=内存实现，零外部依赖。
     *
     * <p><b>为什么不是 {@code auto}</b>：key 的有无是**配置期事实**（一次定死），中间件可达性是
     * **运行期事实**（会抖）。把 auto 套到会抖的信号上，会出现"同一台机器、同一份代码、两次启动
     * 跑在不同后端"，而页面与审计里的数字长得一模一样——这正是本仓库反复在防的那类假绿。
     *
     * <p>写错值在**启动期**拒绝（与 {@code dashscope.mode} 同范式）：静默按 live 处理会让
     * "我以为跑的是内存模式"变成一条查不出来的错觉。
     */
    public record Storage(
            @Pattern(regexp = "live|memory", flags = Pattern.Flag.CASE_INSENSITIVE,
                    message = "storage.mode 只接受 live|memory（不区分大小写）")
            String mode) {
        /** 空值归一到 live：让 {@code new Storage(null)} 与"没配"表现一致。 */
        public Storage {
            if (mode == null || mode.isBlank()) mode = "live";
        }

        public boolean inMemory() {
            return "memory".equalsIgnoreCase(mode);
        }
    }

    /**
     * {@code storage} 的**空值兜底**：整个 {@code opspilot.storage.*} 缺失时，Spring 会把嵌套
     * record 绑成 {@code null}（不是绑成"字段全空"的实例），于是任何 {@code props.storage().inMemory()}
     * 都会 NPE。
     *
     * <p>这不是理论风险——2026-10-19 落地时被 {@code storageDefaultsToLiveWhenUnset} 当场抓到。
     * 修法选在访问器而不是每个调用点：默认值只该有一处，否则"没配就是 live"这件事会随着调用点
     * 增加而漏掉。与 {@code application.yml} 的 {@code ${STORAGE_MODE:live}}、装配侧
     * {@code matchIfMissing=true} 三处同口径。
     */
    @Override
    public Storage storage() {
        return storage == null ? new Storage("live") : storage;
    }

    public record DashScope(String baseUrl, String apiKey, String embeddingModel,
                            @Min(1) int embeddingDim, String rerankModel, String llmModel,
                            @Min(1) int llmTimeoutSeconds,
                            @Min(1) int connectTimeoutMs, @Min(1) int readTimeoutMs,
                            @Pattern(regexp = "auto|live|mock", flags = Pattern.Flag.CASE_INSENSITIVE,
                                    message = "dashscope.mode 只接受 auto|live|mock（不区分大小写）；" +
                                            "写错会静默退回按 key 判定，故启动期拒绝")
                            String mode) {
        /** auto: 有 Key 走 live，否则 mock（机制验证用，词法向量非神经语义）。 */
        public boolean live() {
            if ("live".equalsIgnoreCase(mode)) return true;
            if ("mock".equalsIgnoreCase(mode)) return false;
            return apiKey != null && !apiKey.isBlank();
        }
    }

    public record Es(String uri, String index, String username, String password,
                     @Min(1) int connectTimeoutMs, @Min(1) int readTimeoutMs,
                     @Min(1) int poolMaxTotal, @Min(1) int poolMaxPerRoute) {}

    public record Qdrant(String host, @Min(1) @Max(65535) int grpcPort, String collection,
                         String cacheCollection, String apiKey) {}

    public record Jwt(String secret, @Min(1) long ttlSeconds) {}

    public record Cache(@Min(1) int l1TtlHours, @Min(0) @Max(1) double l2Threshold) {}

    public record Storm(@Min(1) int windowSeconds, @Min(1) int alertWindowSeconds) {}

    public record Retrieval(@Min(1) int esTopK, @Min(1) int qdrantTopK, @Min(1) int rrfK,
                            @Min(1) int rerankTopK, @Min(1) int finalTopK,
                            @Min(1) int legTimeoutMs, @Min(0) @Max(1) double minRelevance,
                            Boolean bgeRerankEnabled,
                            @DecimalMin("0.0") @DecimalMax("1.0") Double bgeRerankAlpha,
                            @Min(1) Integer bgeRerankTopK,
                            String bgeRerankUrl,
                            @Min(1) Integer bgeRerankTimeoutMs) {
        /** 旧 7 参兼容：新字段按“关闭 + 实验默认值”归一，关闭路径保持旧行为。 */
        public Retrieval(int esTopK, int qdrantTopK, int rrfK, int rerankTopK, int finalTopK,
                         int legTimeoutMs, double minRelevance) {
            this(esTopK, qdrantTopK, rrfK, rerankTopK, finalTopK, legTimeoutMs, minRelevance,
                    false, 0.7, 50, "http://127.0.0.1:8077", 800);
        }

        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Retrieval {
            if (bgeRerankEnabled == null) bgeRerankEnabled = false;
            if (bgeRerankAlpha == null) bgeRerankAlpha = 0.7;
            if (!Double.isFinite(bgeRerankAlpha) || bgeRerankAlpha < 0.0 || bgeRerankAlpha > 1.0) {
                throw new IllegalArgumentException(
                        "retrieval.bge-rerank-alpha 必须在 [0,1] 区间，实际=" + bgeRerankAlpha);
            }
            if (bgeRerankTopK == null) bgeRerankTopK = 50;
            if (bgeRerankUrl == null || bgeRerankUrl.isBlank()) {
                bgeRerankUrl = "http://127.0.0.1:8077";
            }
            if (bgeRerankTimeoutMs == null) bgeRerankTimeoutMs = 800;
        }

        public boolean bgeRerankActive() {
            return Boolean.TRUE.equals(bgeRerankEnabled);
        }
    }

    public record Degrade(@Min(1) int inflightThreshold, @Min(1) int llmFailureThreshold,
                          @Min(1) int llmOpenSeconds) {}

    /**
     * 告警台账保留窗口（ADR-0035 / 契约 AC6）：默认 30 天、每租户 500 条。
     *
     * <p>字段用 {@code Integer} 而不是 {@code int}：整个 {@code opspilot.alert} 段缺失时
     * Spring 绑定得到 null，而 {@code int} 会变 0 并撞 {@code @Min(1)}，把"没配"变成启动失败。
     * null 在紧凑构造器里归一到同一组默认值——与 {@code application.yml} 两处同口径。
     */
    public record Alert(@Min(1) Integer retentionDays, @Min(1) Integer maxPerTenant,
                        @Valid Webhook webhook) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Alert {
            if (retentionDays == null) retentionDays = 30;
            if (maxPerTenant == null) maxPerTenant = 500;
        }

        /** 旧两参兼容构造：webhook 段缺省 = 未启用（token/tenant 均空）。 */
        public Alert(Integer retentionDays, Integer maxPerTenant) {
            this(retentionDays, maxPerTenant, null);
        }

        public Webhook webhook() {
            return webhook == null ? new Webhook(null, null, null, null) : webhook;
        }

        /**
         * Alertmanager 原生 webhook 入口配置（ADR-0058）：token 与 tenant 任一为空即未启用，
         * 端点 404 且零写入（安全默认关闭）。tenant 只来自这里，绝不信任 payload。
         */
        public record Webhook(
                @Size(max = 256, message = "alert.webhook.token 超长（上限 256 字符）") String token,
                @Size(max = 64, message = "alert.webhook.tenant 必须 ≤64 字符（与 JWT tenant 同口径）")
                String tenant,
                @Size(max = 64, message = "alert.webhook.subject 超长（上限 64 字符）") String subject,
                @Min(1) @Max(3) Integer authLevel) {

            public Webhook {
                if (subject == null || subject.isBlank()) subject = "alertmanager";
                if (authLevel == null) authLevel = 1;
            }

            /** 启用判据只有一处：缺 token 或缺 tenant 都视为未配置，不做未鉴权/无租户写入。 */
            public boolean active() {
                return token != null && !token.isBlank() && tenant != null && !tenant.isBlank();
            }
        }
    }

    /**
     * 引用时效阈值（ADR-0039）：审查日期距今超过该天数判 stale。默认 180 天。
     *
     * <p>字段用 {@code Integer} 而非 {@code int}：整段缺失时 Spring 绑定为 null，
     * {@code int} 会变 0 并撞 {@code @Min(1)}，把"没配"变成启动失败。
     */
    public record Citation(@Min(1) Integer staleAfterDays,
                           Double staleRankFactor,
                           Double unknownRankFactor) {
        public Citation {
            if (staleAfterDays == null) staleAfterDays = 180;
            if (staleRankFactor == null) staleRankFactor = 0.90;
            if (unknownRankFactor == null) unknownRankFactor = 0.97;
            if (!Double.isFinite(staleRankFactor) || staleRankFactor <= 0.0 || staleRankFactor > 1.0) {
                throw new IllegalArgumentException(
                        "citation.stale-rank-factor 必须在 (0,1] 区间，实际=" + staleRankFactor);
            }
            if (!Double.isFinite(unknownRankFactor) || unknownRankFactor <= 0.0 || unknownRankFactor > 1.0) {
                throw new IllegalArgumentException(
                        "citation.unknown-rank-factor 必须在 (0,1] 区间，实际=" + unknownRankFactor);
            }
            if (staleRankFactor > unknownRankFactor) {
                throw new IllegalArgumentException(
                        "citation.stale-rank-factor (" + staleRankFactor
                                + ") 不得大于 citation.unknown-rank-factor (" + unknownRankFactor + ")");
            }
        }
    }
}
