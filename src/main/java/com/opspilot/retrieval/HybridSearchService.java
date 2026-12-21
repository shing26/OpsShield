package com.opspilot.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import com.opspilot.action.ReadOnlyActionExtractor;
import com.opspilot.config.OpsPilotProperties;
import com.opspilot.domain.DomainPack;
import com.opspilot.llm.BgeRerankClient;
import com.opspilot.llm.RerankClient;
import com.opspilot.metrics.OpsMetrics;

/**
 * 双路并行召回编排：CompletableFuture（虚拟线程）+ 单路超时隔离 + RRF + Rerank。
 * mode: hybrid | es_only | vector_only（评测对比开关，A3-3 验收依据）。
 * tenant+authLevel 恒透传两路引擎做硬过滤（权限第一/二道闸，见各 SearchService）。
 *
 * <p><b>2026-10-19（ADR-0022）：两条腿是 {@link RetrievalLeg}，不再是 ES/Qdrant 这两个具体类。</b>
 * 按 {@code lexicalLeg} / {@code vectorLeg} 两个 bean 名注入，于是 memory 模式下同一段编排
 * 原样跑在内存索引的两种打分上——RRF、超时隔离、降级判定都不用改。协议面上的
 * {@code es_only} / {@code vector_only} 模式名**保持原样**：它们是给评测对比用的对外口径，
 * 换成"词法腿/向量腿"会让历史评测报告与基线不可比。
 */
@Service
public class HybridSearchService {

    private final RetrievalLeg lexicalLeg;
    private final RetrievalLeg vectorLeg;
    private final RerankClient rerank;
    private final BgeRerankClient bgeRerank;
    private final OpsMetrics metrics;
    private final ExecutorService vt;
    private final OpsPilotProperties props;
    private final DomainPack domain;

    /** 生产构造器：领域包由 DomainRegistry 注入，段名判据与行动契约抽取共用同一份。 */
    @Autowired
    public HybridSearchService(@Qualifier("lexicalLeg") RetrievalLeg lexicalLeg,
                               @Qualifier("vectorLeg") RetrievalLeg vectorLeg,
                               RerankClient rerank,
                               OpsMetrics metrics, ExecutorService virtualThreadExecutor,
                               OpsPilotProperties props, DomainPack domain) {
        this(lexicalLeg, vectorLeg, rerank, new BgeRerankClient(props), metrics,
                virtualThreadExecutor, props, domain);
    }

    /** 包内构造：供 OS-RERANK-1 测试注入 BGE 客户端；生产仍走上面的 Spring 构造器。 */
    HybridSearchService(RetrievalLeg lexicalLeg, RetrievalLeg vectorLeg, RerankClient rerank,
                        BgeRerankClient bgeRerank, OpsMetrics metrics,
                        ExecutorService virtualThreadExecutor, OpsPilotProperties props,
                        DomainPack domain) {
        this.lexicalLeg = lexicalLeg;
        this.vectorLeg = vectorLeg;
        this.rerank = rerank;
        this.bgeRerank = bgeRerank;
        this.metrics = metrics;
        this.vt = virtualThreadExecutor;
        this.props = props;
        this.domain = domain;
    }

    /** test-only / 兼容构造器：段名判据显式取 SRE 领域包，生产 bean 走上面的注入构造器。 */
    public HybridSearchService(RetrievalLeg lexicalLeg, RetrievalLeg vectorLeg,
                               RerankClient rerank, OpsMetrics metrics,
                               ExecutorService virtualThreadExecutor, OpsPilotProperties props) {
        this(lexicalLeg, vectorLeg, rerank, metrics, virtualThreadExecutor, props, DomainPack.sre());
    }

    public SearchOutcome search(String query, String tenant, int authLevel, String mode) {
        return search(query, tenant, authLevel, mode, LocalDate.now(ZoneOffset.UTC));
    }

    /**
     * 包内重载：测试注入固定日期，避免排序语义只能靠真实时钟验证（ADR-0054）。
     * 生产入口固定用 UTC——与 {@code ChatOrchestrator} 生成 {@code Ref.staleness} 的日期来源同口径。
     */
    SearchOutcome search(String query, String tenant, int authLevel, String mode, LocalDate today) {
        long t0 = System.nanoTime();
        var cfg = props.retrieval();
        var citation = props.citation();
        boolean useEs = !mode.equals("vector_only");
        boolean useVector = mode.equals("hybrid") || mode.equals("vector_only");

        // 分腿耗时必须在**腿内**测：两腿并行发起，围在 joinSafe 外面测到的是"等待时间"，
        // 会把慢腿的耗时重复计入两条腿（G2 分段耗时）。
        AtomicLong esMs = new AtomicLong();
        AtomicLong vecMs = new AtomicLong();
        CompletableFuture<List<ScoredChunk>> esF = useEs
                ? supply(() -> lexicalLeg.search(query, tenant, authLevel, cfg.esTopK()), esMs)
                : CompletableFuture.completedFuture(List.of());
        CompletableFuture<List<ScoredChunk>> vecF = useVector
                ? supply(() -> vectorLeg.search(query, tenant, authLevel, cfg.qdrantTopK()), vecMs)
                : CompletableFuture.completedFuture(List.of());

        List<ScoredChunk> esRes = joinSafe(esF, cfg.legTimeoutMs());
        List<ScoredChunk> vecRes = joinSafe(vecF, cfg.legTimeoutMs());
        boolean degraded = (useEs && esRes == null) || (useVector && vecRes == null);
        if (esRes == null) esRes = List.of();
        if (vecRes == null) vecRes = List.of();
        if (degraded) metrics.retrievalTimeout();

        // 快路径：查询含精确错误码且 ES Top-1 命中该码 → 跳过 Rerank
        List<String> codes = EsSearchService.extractErrorCodes(query);
        boolean fastPath = !codes.isEmpty() && !esRes.isEmpty()
                && esRes.get(0).errorCodes().contains(codes.get(0));

        long rrfStart = System.nanoTime();
        List<ScoredChunk> fused = RrfFuser.apply(esRes, vecRes, cfg.rrfK());
        long rrfMs = (System.nanoTime() - rrfStart) / 1_000_000;

        // L1 降级 = es_only（手动锁定或向量路超时后仅存 ES），按 spec 摘除 Rerank。
        // 变量按真实语义命名：命中即"本次不调 Rerank"，而非字面"只有 ES"。
        boolean noRerank = mode.equals("es_only") || (degraded && vecRes.isEmpty());
        List<ScoredChunk> top;
        List<ScoredChunk> candidatePool;
        double topRelevance;
        long rerankMs;
        if (fastPath || noRerank) {
            candidatePool = fused;   // 快路径：候选池即 fused 池
            List<ScoredChunk> decayed = applyDecay(fused, false, today, citation);
            top = new ArrayList<>(decayed.subList(0, Math.min(cfg.finalTopK(), decayed.size())));
            if (fastPath) {
                // AC6：降权可以把 stale 精确命中挤出 Top-K，但精确命中不能被丢掉。
                // 若 Top-K 内已无任何该错误码的命中，用降权序里最靠前的精确命中替换最后一槽；
                // 只保位、不强制它回到第一，fresh 仍可在有空间时排前面。
                top = keepExactHit(top, decayed, codes.get(0));
            }
            topRelevance = 1.0;   // 快路径精确命中 / 降级纯 ES：best-effort 不做 rerank 门控
            rerankMs = 0;         // 0 = **未调用**，不是"很快"（口径见 LegTimings）
        } else {
            long rrStart = System.nanoTime();
            RerankResult rr = rerankStage(query, fused, cfg);
            rerankMs = (System.nanoTime() - rrStart) / 1_000_000;
            candidatePool = rr.candidates();   // rerank 路径：候选池是进 rerank 的前 20
            List<ScoredChunk> decayed = applyDecay(
                    rr.chunks(), rr.applied(), rr.fusionApplied(), today, citation);
            top = decayed.subList(0, Math.min(cfg.finalTopK(), decayed.size()));
            // rerank 不可用时不门控（避免误杀），置 1.0；正常则用 Top-1 相关度
            topRelevance = rr.applied() && !top.isEmpty() ? top.get(0).rerankScore() : 1.0;
        }
        top = preserveTop1DiagnosticLeaf(top, candidatePool);
        long tookMs = (System.nanoTime() - t0) / 1_000_000;
        String effectiveMode = degraded ? (esRes.isEmpty() ? "vector_only" : "es_only") : mode;
        if (degraded && !esRes.isEmpty()) metrics.esOnly();
        LegTimings legs = new LegTimings((int) esMs.get(), (int) vecMs.get(), (int) rrfMs, (int) rerankMs);
        return new SearchOutcome(top, effectiveMode, fastPath, degraded, topRelevance, tookMs, legs);
    }

    private record RerankResult(List<ScoredChunk> chunks, List<ScoredChunk> candidates,
                                boolean applied, boolean fusionApplied) {}

    private record Decayed(ScoredChunk chunk, double base, double penalized) {}

    /**
     * ADR-0054：在基础分产生之后、Top-K 截断之前，对每条结果**恰好乘一次**时效因子。
     * 排序键：penalized desc → base desc → chunkId asc（同一输入稳定）。
     *
     * <p>rerank 已应用 → base=rerank；否则（快路径 / es_only / 降级 / rerank 失败）→ base=RRF。
     * 调用方保证每个 chunk 只进入本方法一次，禁止二次调用造成重复降权。
     */
    static List<ScoredChunk> applyDecay(List<ScoredChunk> chunks, boolean rerankApplied,
                                        LocalDate today, OpsPilotProperties.Citation citation) {
        return applyDecay(chunks, rerankApplied, false, today, citation);
    }

    static List<ScoredChunk> applyDecay(List<ScoredChunk> chunks, boolean rerankApplied,
                                        boolean fusionApplied, LocalDate today,
                                        OpsPilotProperties.Citation citation) {
        List<Decayed> ranked = new ArrayList<>(chunks.size());
        for (ScoredChunk c : chunks) {
            double base = fusionApplied ? c.fusionScore()
                    : rerankApplied ? c.rerankScore() : c.rrfScore();
            double factor = CitationFreshness.rankFactor(c.reviewedAt(), today,
                    citation.staleAfterDays(), citation.staleRankFactor(), citation.unknownRankFactor());
            ranked.add(new Decayed(c, base, base * factor));
        }
        ranked.sort(Comparator.comparingDouble(Decayed::penalized).reversed()
                .thenComparing(Comparator.comparingDouble(Decayed::base).reversed())
                .thenComparing(d -> d.chunk().chunkId()));
        return ranked.stream().map(Decayed::chunk).toList();
    }

    /**
     * AC6：精确错误码快路径不得因降权截断而丢失命中。
     *
     * <p>只替换 Top-K 的最后一槽，因此 fresh 文档仍可在前面；若 Top-K 已含任一
     * 同码命中则不重复插入。该规则只作用于 fastPath，不改变普通 es_only 的取数。
     */
    private static List<ScoredChunk> keepExactHit(List<ScoredChunk> top, List<ScoredChunk> decayed,
                                                  String code) {
        boolean alreadyKept = top.stream()
                .anyMatch(c -> c.errorCodes() != null && c.errorCodes().contains(code));
        if (alreadyKept) {
            return top;
        }
        ScoredChunk exact = decayed.stream()
                .filter(c -> c.errorCodes() != null && c.errorCodes().contains(code))
                .findFirst()
                .orElse(null);
        if (exact == null) {
            return top;
        }
        if (top.isEmpty()) {
            return List.of(exact);
        }
        List<ScoredChunk> out = new ArrayList<>(top);
        out.set(out.size() - 1, exact);
        return List.copyOf(out);
    }

    private RerankResult rerankStage(String query, List<ScoredChunk> fused,
                                     OpsPilotProperties.Retrieval cfg) {
        int depth = cfg.bgeRerankActive() ? cfg.bgeRerankTopK() : cfg.rerankTopK();
        List<ScoredChunk> candidates = fused.subList(0, Math.min(depth, fused.size()));
        if (candidates.isEmpty()) return new RerankResult(candidates, candidates, false, false);
        List<String> docs = candidates.stream().map(ScoredChunk::text).toList();
        boolean bgeFailed = false;
        if (cfg.bgeRerankActive()) {
            try {
                List<RerankClient.Ranked> ranked =
                        bgeRerank.rerank(query, docs, candidates.size());
                return fuseBge(candidates, ranked, cfg.bgeRerankAlpha());
            } catch (Exception e) {
                // OS-RERANK-1：二阶段服务不可用不改变可用性，回退改造前精排路径。
                bgeFailed = true;
                metrics.rerankFailed();
            }
        }
        try {
            // 请求候选池大小（不是 finalTopK）：先拿完整精排，再降权、再截断。
            List<RerankClient.Ranked> ranked = rerank.rerank(query, docs, candidates.size());
            List<ScoredChunk> out = new ArrayList<>();
            for (RerankClient.Ranked r : ranked) {
                out.add(candidates.get(r.index()).withRerank(r.score()));
            }
            return new RerankResult(out, candidates, true, false);
        } catch (Exception e) {
            // Rerank 失败不致命：回退 RRF 顺序，标记未应用（不触发置信度门控）。
            // G1：必须计数——否则"门控被静默关闭"这件事在指标上不可见（ADR-0012 未登记这条代价）。
            if (!bgeFailed) metrics.rerankFailed();
            // 失败时按 fused 的 RRF 分降权排序后再截断（不能先截断，否则新鲜文档无法反超）。
            return new RerankResult(fused, candidates, false, false);
        }
    }

    private RerankResult fuseBge(List<ScoredChunk> candidates,
                                 List<RerankClient.Ranked> ranked, double alpha) {
        if (ranked.size() != candidates.size()) {
            throw new IllegalStateException("BGE 候选分数不完整");
        }
        double[] rerank = new double[candidates.size()];
        double[] base = new double[candidates.size()];
        boolean[] seen = new boolean[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            base[i] = candidates.get(i).rrfScore();
        }
        for (RerankClient.Ranked r : ranked) {
            if (r.index() < 0 || r.index() >= candidates.size() || seen[r.index()]
                    || !Double.isFinite(r.score())) {
                throw new IllegalStateException("BGE 候选分数非法: index=" + r.index());
            }
            seen[r.index()] = true;
            rerank[r.index()] = r.score();
        }
        for (boolean ok : seen) {
            if (!ok) throw new IllegalStateException("BGE 候选分数不完整");
        }
        double[] rrfNorm = minMax(base);
        double[] rerankNorm = minMax(rerank);
        List<ScoredChunk> out = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            double fused = alpha * rerankNorm[i] + (1.0 - alpha) * rrfNorm[i];
            out.add(candidates.get(i).withRerank(rerank[i]).withFusion(fused));
        }
        out.sort(Comparator.comparingDouble(ScoredChunk::fusionScore).reversed()
                .thenComparing(Comparator.comparingDouble(ScoredChunk::rrfScore).reversed())
                .thenComparing(Comparator.comparingDouble(ScoredChunk::rerankScore).reversed())
                .thenComparing(ScoredChunk::chunkId));
        return new RerankResult(out, candidates, true, true);
    }

    private static double[] minMax(double[] values) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double v : values) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        double[] out = new double[values.length];
        double span = max - min;
        if (span <= 1e-12) {
            return out;
        }
        for (int i = 0; i < values.length; i++) {
            out[i] = (values[i] - min) / span;
        }
        return out;
    }

    /**
     * command-yield-accept AC-2：Top-3 选出后，若 Top-1 文档的引用槽里没有任何诊断叶，
     * 就用**同一文档候选池里**的一个诊断叶替换一个低信息槽（标题/段头优先，最多 1 个）。
     * 引用数、其余槽位、Top-1 文档都不变；跨文档候选一律不参与。
     */
    private List<ScoredChunk> preserveTop1DiagnosticLeaf(List<ScoredChunk> top,
                                                         List<ScoredChunk> candidatePool) {
        if (top.isEmpty() || candidatePool == null || candidatePool.isEmpty()) {
            return top;
        }
        String topDoc = top.get(0).docId();
        // (2) Top 中该文档已有诊断叶（诊断段 + 可抽取的只读命令）→ 不动。
        // AC-3 用的是"诊断叶"，与 AC-2(3) 的候选叶判据同源：只有标题/段头而没有
        // 围栏命令的诊断段槽不算叶——否则 rb-115 的「排查步骤」段头会把保位规则挡死。
        for (ScoredChunk c : top) {
            if (topDoc.equals(c.docId())
                    && ReadOnlyActionExtractor.isDiagnosticActionLeaf(c, domain)) {
                return top;
            }
        }
        // (3) 候选叶：同文档、诊断段、围栏块内至少一条命令过 L0；确定性排序 rerank→rrf→chunk_id
        ScoredChunk leaf = candidatePool.stream()
                .filter(c -> topDoc.equals(c.docId()))
                .filter(c -> isDiagnosticSection(c.breadcrumb()))
                .filter(c -> ReadOnlyActionExtractor.isDiagnosticActionLeaf(c, domain))
                .sorted(Comparator
                        .comparingDouble(ScoredChunk::rerankScore).reversed()
                        .thenComparing(Comparator.comparingDouble(ScoredChunk::rrfScore).reversed())
                        .thenComparing(ScoredChunk::chunkId))
                .findFirst().orElse(null);
        if (leaf == null) {
            return top;
        }
        List<ScoredChunk> out = new ArrayList<>(top);
        // 两轮：先找面包屑 < 3 段的标题/段头槽，没有再退到非诊断段槽；
        // 每轮取**排名最低**（top 里靠后）的那个，保持被替换槽位的原下标。
        for (boolean requireLowInfo : new boolean[]{true, false}) {
            int victim = -1;
            for (int i = 0; i < out.size(); i++) {
                ScoredChunk c = out.get(i);
                if (!topDoc.equals(c.docId())) {
                    continue;
                }
                int segments = c.breadcrumb() == null ? 0 : c.breadcrumb().split(" > ", -1).length;
                boolean lowInfo = segments < 3;
                boolean nonDiagnostic = !isDiagnosticSection(c.breadcrumb());
                if ((requireLowInfo ? lowInfo : nonDiagnostic) && (victim < 0 || i > victim)) {
                    victim = i;
                }
            }
            if (victim >= 0) {
                out.set(victim, leaf);
                metrics.diagnosticLeafSwap();
                return List.copyOf(out);
            }
        }
        return top;
    }

    /** 面包屑第二段是否属诊断段（与 DomainPack 段名的匹配口径同源，不含排除词）。 */
    private boolean isDiagnosticSection(String breadcrumb) {
        if (breadcrumb == null) {
            return false;
        }
        String[] parts = breadcrumb.split(" > ", -1);
        if (parts.length < 2) {
            return false;
        }
        String section = parts[1].trim();
        return domain.diagnosticMarkers().stream().anyMatch(section::contains)
                && domain.diagnosticExcludes().stream().noneMatch(section::contains);
    }

    /** 腿内计时：finally 里记耗时，异常路径也留数（超时腿的耗时正是最该看到的）。 */
    private CompletableFuture<List<ScoredChunk>> supply(LegCall call, AtomicLong elapsedMs) {
        return CompletableFuture.supplyAsync(() -> {
            long t = System.nanoTime();
            try {
                return call.get();
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                elapsedMs.set((System.nanoTime() - t) / 1_000_000);
            }
        }, vt);
    }

    private List<ScoredChunk> joinSafe(CompletableFuture<List<ScoredChunk>> f, int timeoutMs) {
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    @FunctionalInterface
    private interface LegCall {
        List<ScoredChunk> get() throws Exception;
    }

    /** 供 Prompt 组装：把 Top-K chunk 拼成带引用的上下文块。 */
    public static String renderContext(List<ScoredChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            ScoredChunk c = chunks.get(i);
            sb.append("[参考").append(i + 1).append("] ")
              .append(c.breadcrumb()).append('\n')
              .append(c.text()).append("\n\n");
        }
        return sb.toString();
    }
}
