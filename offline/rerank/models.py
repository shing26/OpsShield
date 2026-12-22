"""BGE 模型适配（可选依赖；权重只进外部缓存，不进仓库）。"""
from __future__ import annotations

import os
from collections.abc import Sequence


class ModelUnavailable(RuntimeError):
    """依赖或权重不可用；调用方必须明确失败/降级，不能伪装成功。"""


def _require_ml():
    try:
        import torch  # noqa: F401
        import transformers  # noqa: F401
    except Exception as exc:  # pragma: no cover - optional dependency boundary
        raise ModelUnavailable(
            "BGE 依赖缺失：先执行 python -m pip install -r offline/rerank/requirements-bge.txt"
        ) from exc


def _device(torch, requested: str | None):
    if requested:
        return torch.device(requested)
    return torch.device("cuda" if torch.cuda.is_available() else "cpu")


class BgeEmbedder:
    """BAAI/bge-*-zh-v1.5 句向量编码器（CLS pooling + L2 normalize）。"""

    QUERY_INSTRUCTION = "为这个句子生成表示以用于检索相关文章："

    def __init__(
        self,
        model_name: str = "BAAI/bge-large-zh-v1.5",
        *,
        cache_dir: str | None = None,
        device: str | None = None,
        batch_size: int = 16,
        max_length: int = 512,
    ):
        self.model_name = model_name
        self.cache_dir = cache_dir or os.environ.get("HF_HOME")
        self.requested_device = device
        self.batch_size = batch_size
        self.max_length = max_length
        self._torch = None
        self._tokenizer = None
        self._model = None
        self._device = None

    def _load(self):
        if self._model is not None:
            return
        _require_ml()
        try:
            import torch
            from transformers import AutoModel, AutoTokenizer

            kwargs = {}
            if self.cache_dir:
                kwargs["cache_dir"] = self.cache_dir
            self._device = _device(torch, self.requested_device)
            self._tokenizer = AutoTokenizer.from_pretrained(self.model_name, **kwargs)
            self._model = AutoModel.from_pretrained(self.model_name, **kwargs)
            self._model.to(self._device)
            self._model.eval()
            self._torch = torch
        except Exception as exc:  # pragma: no cover - external model/cache
            raise ModelUnavailable(f"无法加载 BGE embedding 模型 {self.model_name}: {exc}") from exc

    @property
    def loaded(self) -> bool:
        return self._model is not None

    def encode(
        self,
        texts: Sequence[str],
        *,
        is_query: bool = False,
        batch_size: int | None = None,
    ) -> list[list[float]]:
        self._load()
        torch = self._torch
        inputs = [self.QUERY_INSTRUCTION + t if is_query else t for t in texts]
        size = batch_size or self.batch_size
        out: list[list[float]] = []
        for start in range(0, len(inputs), size):
            batch = inputs[start:start + size]
            encoded = self._tokenizer(
                batch,
                padding=True,
                truncation=True,
                max_length=self.max_length,
                return_tensors="pt",
            )
            encoded = {k: v.to(self._device) for k, v in encoded.items()}
            with torch.inference_mode():
                hidden = self._model(**encoded)[0][:, 0]
                vectors = torch.nn.functional.normalize(hidden, p=2, dim=1)
            out.extend(vectors.detach().cpu().float().tolist())
        return out


class BgeReranker:
    """BAAI/bge-reranker-base 交叉编码器；输出 sigmoid 相关性分。"""

    def __init__(
        self,
        model_name: str = "BAAI/bge-reranker-base",
        *,
        cache_dir: str | None = None,
        device: str | None = None,
        batch_size: int = 16,
        max_length: int = 512,
    ):
        self.model_name = model_name
        self.cache_dir = cache_dir or os.environ.get("HF_HOME")
        self.requested_device = device
        self.batch_size = batch_size
        self.max_length = max_length
        self._torch = None
        self._tokenizer = None
        self._model = None
        self._device = None

    def _load(self):
        if self._model is not None:
            return
        _require_ml()
        try:
            import torch
            from transformers import AutoModelForSequenceClassification, AutoTokenizer

            kwargs = {}
            if self.cache_dir:
                kwargs["cache_dir"] = self.cache_dir
            self._device = _device(torch, self.requested_device)
            self._tokenizer = AutoTokenizer.from_pretrained(self.model_name, **kwargs)
            self._model = AutoModelForSequenceClassification.from_pretrained(
                self.model_name, **kwargs
            )
            self._model.to(self._device)
            self._model.eval()
            self._torch = torch
        except Exception as exc:  # pragma: no cover - external model/cache
            raise ModelUnavailable(f"无法加载 BGE reranker 模型 {self.model_name}: {exc}") from exc

    @property
    def loaded(self) -> bool:
        return self._model is not None

    def score_pairs(
        self,
        pairs: Sequence[tuple[str, str]],
        *,
        batch_size: int | None = None,
    ) -> list[float]:
        self._load()
        torch = self._torch
        size = batch_size or self.batch_size
        out: list[float] = []
        for start in range(0, len(pairs), size):
            batch = pairs[start:start + size]
            queries = [p[0] for p in batch]
            docs = [p[1] for p in batch]
            encoded = self._tokenizer(
                queries,
                docs,
                padding=True,
                truncation=True,
                max_length=self.max_length,
                return_tensors="pt",
            )
            encoded = {k: v.to(self._device) for k, v in encoded.items()}
            with torch.inference_mode():
                logits = self._model(**encoded).logits.reshape(-1)
                scores = torch.sigmoid(logits)
            out.extend(scores.detach().cpu().float().tolist())
        return out

    def score_query(self, query: str, documents: Sequence[str]) -> list[float]:
        return self.score_pairs([(query, doc) for doc in documents])


def bge_available() -> tuple[bool, str]:
    """不加载模型，仅检查可选依赖。"""
    try:
        _require_ml()
        return True, "torch+transformers available"
    except ModelUnavailable as exc:
        return False, str(exc)
