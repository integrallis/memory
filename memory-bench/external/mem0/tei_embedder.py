# Derived from mem0ai/memory-benchmarks docker/mem0/sagemaker_embedder.py (identical at edcd6f1 and
# 4b61c5d; Copyright mem0ai, Apache License 2.0 since f75666d; see NOTICE in this directory).
# Change: the same TEI request and the same Matryoshka truncation, sent to a local
# text-embeddings-inference container over HTTP instead of a SageMaker endpoint (deviation D1).
"""Local TEI embedding provider for the mem0 OSS server, behaviour-identical to the SageMaker one."""

import json
import logging
import os
import urllib.request
from typing import Literal, Optional

from mem0.configs.embeddings.base import BaseEmbedderConfig
from mem0.embeddings.base import EmbeddingBase

logger = logging.getLogger(__name__)


class TeiEmbedding(EmbeddingBase):

    def __init__(self, config: Optional[BaseEmbedderConfig] = None):
        super().__init__(config)
        self.url = os.getenv("TEI_URL", "http://localhost:8081").rstrip("/") + "/embed"
        self.dims = self.config.embedding_dims or 768
        logger.info("TEI embedder: url=%s, dims=%d", self.url, self.dims)

    def _post(self, texts):
        # an explicit agent: a proxied GPU endpoint (RunPod) answers 403 to urllib's default one
        req = urllib.request.Request(self.url, data=json.dumps({"inputs": texts}).encode("utf-8"),
                                     headers={"Content-Type": "application/json", "User-Agent": "memory-bench-tei/1"}, method="POST")
        with urllib.request.urlopen(req, timeout=120) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def embed(self, text: str, memory_action: Optional[Literal["add", "search", "update"]] = None) -> list[float]:
        text = text.replace("\n", " ")
        return self._post([text])[0][: self.dims]

    def embed_batch(self, texts: list[str], memory_action: str = "add") -> list[list[float]]:
        texts = [t.replace("\n", " ") for t in texts]
        out = []
        for i in range(0, len(texts), 32):  # TEI's default max client batch size is 32
            out.extend(vec[: self.dims] for vec in self._post(texts[i:i + 32]))
        return out
