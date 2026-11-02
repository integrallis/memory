"""Starts mem0's own OSS server (memory-benchmarks docker/mem0/main.py at the pinned commit) with the
local TEI embedder registered beside its SageMaker one. Nothing in their server is changed; this file
only adds a provider name and runs uvicorn as their Dockerfile does (one worker)."""
import os
import sys

sys.path.insert(0, os.environ["MEM0_SERVER_DIR"])  # their docker/mem0 directory
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # tei_embedder

import main  # noqa: E402  their server; builds its config from MEM0_CONFIG_PATH at import
from mem0.utils.factory import EmbedderFactory  # noqa: E402

EmbedderFactory.provider_to_class["tei"] = "tei_embedder.TeiEmbedding"

if __name__ == "__main__":
    import uvicorn
    uvicorn.run(main.app, host="127.0.0.1", port=int(os.environ.get("MEM0_PORT", "8888")), workers=1)
