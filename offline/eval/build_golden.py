"""生成 Golden Dataset：34 组精确错误码 + 34 组口语化语义（2026-10-07 起共 68 组）。

精确样本的 ground truth 从 chunks.jsonl 自动派生（含该错误码的文档集合），
语义样本为手工构造的口语化描述 → 期望文档。与合成语料同源，保证可对齐。

2026-09-16：精确码 25 → 34（新增 51103 与 51201-51208，自举告警源配套语料）。
2026-10-07：语义 27 → 34（本机辖区真实事故系列 rb-101~105 + 旧系列 rb-111/113）。
扩语料会改变 BM25 文档频率、纯词法腿指标会漂移，故同批重跑 evaluate.py 并刷新
offline/eval/reports/ 与 README 数字（E1 教训：数字必须与随附产物同代）。

运行目录：offline/。所有路径经 resolve 校验，禁止 .. 且限定在本目录内。
"""
from __future__ import annotations

import json
from collections import defaultdict
from pathlib import Path

ROOT = Path.cwd().resolve()


def _within_root(rel: str) -> Path:
    """解析相对路径并强制其落在当前工作目录内，拒绝任何 .. 越界。"""
    if ".." in Path(rel).parts:
        raise ValueError(f"路径含 .. 越界: {rel}")
    p = (ROOT / rel).resolve()
    if ROOT not in p.parents and p != ROOT:
        raise ValueError(f"路径越出允许目录: {rel}")
    return p


# 34 个精确错误码（与 offline/tests/test_chunkers.py 的 ERROR_REGISTRY 一致）
EXACT_CODES = [
    "50012_DB_TIMEOUT", "50013_DB_DEADLOCK", "50021_REDIS_TIMEOUT", "50022_REDIS_CONN_REFUSED",
    "50031_MQ_CONSUME_LAG", "50032_MQ_SEND_FAILED", "50041_PAY_GATEWAY_502", "50042_PAY_SIGN_INVALID",
    "40901_ORDER_STATE_CONFLICT", "40902_INVENTORY_INSUFFICIENT", "42901_RATE_LIMIT_EXCEEDED",
    "50051_ES_INDEX_MISSING", "50061_OSS_UPLOAD_DENIED", "50071_CONFIG_CENTER_UNREACHABLE",
    "50081_K8S_POD_OOMKILLED", "50082_K8S_NODE_NOT_READY", "50091_JVM_GC_PAUSE",
    "50092_THREAD_POOL_EXHAUSTED", "50101_SLOW_SQL_DETECTED", "50111_CERT_EXPIRING",
    "50121_DNS_RESOLUTION_FAILED", "50131_NTP_DRIFT", "50141_CONNECTION_POOL_EXHAUSTED",
    "50151_FEIGN_TIMEOUT", "50161_SENTINEL_BLOCKED",
    # 51xxx = 项目自身/环境类事故码（1xx/2xx 自举语料）
    "51103_H2_CONCURRENT_WRITE_CORRUPTION",
    "51201_CIRCUIT_BREAKER_NO_SELFHEAL", "51202_CACHE_EVICTED_EARLY",
    "51203_CONTAINER_MEM_BUDGET", "51204_BACKUP_LAYER_MISSING",
    "51205_SINGLEFLIGHT_TENANT_GAP", "51206_CLIENT_ERROR_LAYERING",
    "51207_HOSTPORT_PROXY_LATENCY", "51208_DEPENDENCY_DOWN",
]

# 25 个口语化语义查询 → 期望文档（与语料主题词重叠，mock 词法向量可召回）
SEMANTIC = [
    ("下单一直超时页面转圈，数据库是不是扛不住了", ["rb-001", "pm-001"]),
    ("连接池被占满，获取连接等待超时", ["rb-001", "pm-001", "rb-012"]),
    ("库存扣减的时候事务互相卡住回滚了", ["rb-002", "pm-002"]),
    ("购物车加载不出来，缓存服务响应太慢", ["rb-003", "pm-003"]),
    ("登录失败，连不上会话存储的 Redis", ["rb-003", "pm-004"]),
    ("支付回调处理特别慢，消息堆积了几十万", ["rb-004", "pm-005"]),
    ("订单事件发不出去，消息队列投递失败", ["rb-004", "pm-006"]),
    ("第三方支付渠道挂了，下单付款全部报错", ["rb-005", "pm-007"]),
    ("回调签名验证不通过，密钥版本对不上", ["rb-005", "pm-008"]),
    ("订单取消和支付撞车了，状态机报错", ["rb-006", "pm-009"]),
    ("明明显示有货，提交订单却说库存不足", ["rb-007", "pm-002"]),
    ("大促流量太大，接口被限流拒绝请求", ["rb-008", "pm-015"]),
    ("搜索商品报错，说索引不存在", ["rb-013"]),
    ("用户头像上传失败，对象存储拒绝访问", ["rb-013"]),
    ("配置中心连不上，服务拉不到最新配置", ["pm-015", "pm-004", "pm-014"]),
    ("发券服务容器被杀掉了，反复重启", ["rb-009", "pm-010"]),
    ("K8s 节点掉线了，Pod 调度不上去", ["rb-010", "pm-011"]),
    ("接口每隔几秒卡一下，像是垃圾回收停顿", ["rb-011", "pm-012"]),
    ("异步任务全部排队，线程池满了拒绝执行", ["rb-012", "pm-013"]),
    ("内部域名解析不了，服务之间调不通", ["pm-014"]),
    ("机器时间不准，签名被判定为未来时间", ["rb-010", "pm-011"]),
    ("数据库连接泄漏，池子耗尽要重启", ["rb-001", "pm-001"]),
    ("调用下游服务超时，Feign 读超时", ["rb-005", "pm-007", "pm-013"]),
    ("HTTPS 握手失败，证书快要过期了", ["rb-014"]),
    ("热点商品加购被熔断保护挡住了", ["rb-008", "pm-003"]),
    # 口语极值（2026-10-03，live QA F-3）：两种措辞曾被置信度门控误拒（live 实测 top rerank
    # 0.1948 / 0.1524，阈值 0.2），但语料内确有对应复盘——纳入评测集盯住"能答的别拒"。
    # 阈值本身不动（ADR-0012：改动须以 live 分布置标定为准，误拒是静默的）。
    ("订单创建一直转圈最后失败了", ["pm-001"]),
    ("订单一直转圈圈是什么问题", ["pm-001"]),
    # 本机辖区真实事故系列（2026-10-07）：作者本机会真问的问题——真实告警源
    # （watchdog_alerts.py）的日常流量也是这类措辞。doc_id 由文件名前缀派生，
    # 旧 1xx 系列已让位重编号为 rb-111~115（撞号事故见 build_chunks 的唯一性断言），
    # 顺带补两篇旧系列的语义样本（模型欠费 / WSL bash 是本机高频真实场景）。
    ("这台机器的端口都被谁占着，8091 上跑的是谁的服务", ["rb-101"]),
    ("容器莫名其妙退出了，退出码 137，中间件也连不上", ["rb-102"]),
    ("起服务报端口被占用，查出来是别的项目把端口占了", ["rb-103", "rb-114"]),
    ("面板改版后浏览器显示的还是旧版，刷新也没用", ["rb-104"]),
    ("重新打包后 jar 体积不对，只有 217KB，起的是错的东西", ["rb-105"]),
    ("模型 API 欠费了，流式对话没有输出但搜索还能用", ["rb-111"]),
    ("Python 里调 bash 报错，手动跑却正常，像是解析到 WSL", ["rb-113"]),
]


def build_samples(chunks_path: Path) -> list[dict]:
    """从 chunks.jsonl 派生 golden 样本集（纯函数，不写盘）。

    抽出来的原因（2026-09-18）：`offline/provenance.py` 需要**不落盘地复算**同一份样本，
    以判定「已入库的 golden 是否仍能从当前语料逐字节复现」——这是"报告与语料同代"的机器判据。
    样本表只有这一处来源；复算方若自己抄一份表，就等于新开了一个漂移面。
    """
    code2docs = defaultdict(set)
    with chunks_path.open(encoding="utf-8") as fh:
        for line in fh:
            c = json.loads(line)
            # 归档文档不参与评测：它不是"漏召回"，而是被显式关闭的知识。
            if (c["metadata"].get("doc_status") or "active") == "archived":
                continue
            for code in c["metadata"]["error_codes"]:
                code2docs[code].add(c["doc_id"])

    samples = []
    for code in EXACT_CODES:
        docs = sorted(code2docs.get(code, []))
        assert docs, f"错误码无对应文档: {code}"
        samples.append({"id": f"exact-{code}", "type": "exact", "query": code,
                        "expected_docs": docs, "auth_level": 3})
    for i, (q, docs) in enumerate(SEMANTIC):
        samples.append({"id": f"sem-{i+1:02d}", "type": "semantic", "query": q,
                        "expected_docs": docs, "auth_level": 3})
    return samples


def archived_doc_ids(chunks_path: Path) -> set[str]:
    """chunks.jsonl 里所有 archived 的 doc_id（缺失状态视为 active）。"""
    out: set[str] = set()
    with chunks_path.open(encoding="utf-8") as fh:
        for line in fh:
            c = json.loads(line)
            if (c["metadata"].get("doc_status") or "active") == "archived":
                out.add(c["doc_id"])
    return out


def validate_expected_docs(samples: list[dict], archived: set[str]) -> None:
    """golden 门闩：任一 expected_docs 指向归档文档 → ValueError 并点名 doc_id。

    为什么必须失败而不是静默过滤：expected_docs 是召回真值；把它改小会让评测
    "看起来全绿"，而真正发生的是评测集在替归档文档继续背书。
    """
    bad: list[str] = []
    for s in samples:
        for doc_id in s.get("expected_docs", []):
            if doc_id in archived and doc_id not in bad:
                bad.append(doc_id)
    if bad:
        raise ValueError(f"golden expected_docs 指向归档文档: {bad}")


def render_jsonl(samples: list[dict]) -> str:
    """样本集的落盘形态（唯一渲染点；复算方比对同一函数的产出）。"""
    return "".join(json.dumps(s, ensure_ascii=False) + "\n" for s in samples)


def main() -> int:
    chunks_path = _within_root("corpus/chunks.jsonl")
    golden_path = _within_root("eval/golden_dataset.jsonl")
    archived = archived_doc_ids(chunks_path)
    # 覆盖前先校验**已提交的** golden：它可能还指着刚归档的文档。
    if golden_path.exists():
        existing = [json.loads(line) for line in golden_path.open(encoding="utf-8") if line.strip()]
        validate_expected_docs(existing, archived)
    samples = build_samples(chunks_path)
    validate_expected_docs(samples, archived)
    with golden_path.open("w", encoding="utf-8", newline="\n") as fh:
        fh.write(render_jsonl(samples))
    print(f"OK golden={len(samples)} (exact={len(EXACT_CODES)} semantic={len(SEMANTIC)})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
