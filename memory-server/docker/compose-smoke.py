#!/usr/bin/env python3
"""Qualify the shipped Compose profile: authenticated recall survives container replacement."""
import argparse
import http.client
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", nargs="?", default="memory-server:local")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    project = "memory-compose-smoke-" + uuid.uuid4().hex[:12]
    cache = os.environ.get("SMOKE_CACHE_VOLUME", "memory-server-smoke-modeljars")
    env = dict(os.environ, MEMORY_IMAGE=args.image)
    base = ["docker", "compose", "--project-name", project, "--file", str(root / "docker-compose.yml")]

    def command(*arguments):
        return subprocess.check_output(arguments, env=env, text=True).strip()

    config = json.loads(command(*base, "config", "--format", "json"))
    service = config["services"]["memory"]
    expected = {"MEMORY_BIND": "0.0.0.0", "MEMORY_DATA_DIR": "/var/lib/memory",
                "MEMORY_EMBEDDER": "gemma", "MEMORY_FACTS": "false",
                "MEMORY_RERANK": "false", "MEMORY_SUMMARIZER": "false"}
    for key, value in expected.items():
        if service.get("environment", {}).get(key) != value:
            raise ValueError("Compose does not configure " + key + " correctly")
    if service.get("image") != args.image:
        raise ValueError("Compose does not select the requested, already qualified image")
    commit = command("docker", "image", "inspect", args.image, "--format",
                     '{{index .Config.Labels "org.opencontainers.image.revision"}}')
    if not commit or commit == "<no value>":
        raise ValueError("image is missing its build revision")
    command("docker", "volume", "create", cache)

    with tempfile.TemporaryDirectory(prefix=project) as temporary:
        override = Path(temporary) / "override.yml"
        override.write_text("services:\n  memory:\n    ports: !override\n      - '127.0.0.1::8080'\n"
                            "    restart: 'no'\nvolumes:\n  memory-modeljars:\n    external: true\n"
                            "    name: " + json.dumps(cache) + "\n")
        compose = base + ["--file", str(override)]
        container = None
        try:
            def start():
                nonlocal container
                command(*compose, "up", "--detach", "--no-build", "--pull", "never", "--force-recreate")
                container = command(*compose, "ps", "--quiet", "memory")
                address = command(*compose, "port", "memory", "8080")
                url = "http://" + address
                deadline = time.monotonic() + int(os.environ.get("SMOKE_READY_TIMEOUT", "1200"))
                while time.monotonic() < deadline:
                    if command("docker", "inspect", "--format", "{{.State.Running}}", container) != "true":
                        raise ValueError("Compose server exited before readiness")
                    try:
                        with urllib.request.urlopen(url + "/actuator/health/readiness", timeout=5) as response:
                            if response.status == 200:
                                return url
                    except (urllib.error.URLError, TimeoutError, ConnectionError, http.client.HTTPException):
                        pass
                    time.sleep(2)
                raise ValueError("Compose readiness deadline exceeded")

            def request(url, path, token=None, payload=None):
                headers = {"Content-Type": "application/json"}
                if token:
                    headers["Authorization"] = "Bearer " + token
                data = json.dumps(payload).encode() if payload is not None else None
                with urllib.request.urlopen(urllib.request.Request(url + path, data=data, headers=headers), timeout=120) as response:
                    return json.load(response)

            url = start()
            token_path = "/var/lib/memory/token"
            token = command("docker", "exec", container, "cat", token_path)
            if not token or command("docker", "exec", container, "stat", "-c", "%a %U", token_path) != "600 memory":
                raise ValueError("persistent token is missing or has unsafe ownership/mode")
            data = request(url, "/api/v1/config", token)["data"]
            for key, expected_value in {"persistence": "/var/lib/memory", "embedder": "gemma", "facts": "false", "buildCommit": commit}.items():
                if data.get(key) != expected_value:
                    raise ValueError("running Compose config mismatch: " + key)
            try:
                request(url, "/api/v1/config")
            except urllib.error.HTTPError as error:
                status = error.code
                error.close()
                if status != 401:
                    raise ValueError("unauthenticated config request was not refused with 401") from None
            else:
                raise ValueError("unauthenticated config request succeeded")
            text = "Compose persistence sentinel: Ada keeps the Copper Lantern lighthouse."
            request(url, "/api/v1/memories", token, {"text": text, "memoryType": "semantic", "userId": "compose-smoke", "authority": "HUMAN"})
            first_container = container
            command(*compose, "stop", "--timeout", "30", "memory")
            url = start()
            if container == first_container:
                raise ValueError("smoke test did not replace the container")
            if command("docker", "exec", container, "cat", token_path) != token:
                raise ValueError("API token changed across container replacement")
            hits = request(url, "/api/v1/memories/search", token,
                           {"query": "Who keeps the Copper Lantern lighthouse?", "userId": "compose-smoke", "limit": 5})["data"]
            if not any((hit.get("text") or hit.get("content")) == text for hit in hits):
                raise ValueError("stored memory was lost across container replacement")
            print(json.dumps({"image": args.image, "buildCommit": commit, "recreated": True,
                              "tokenPreserved": True, "recallPreserved": True, "status": "passed"}))
        finally:
            # Only this unique project's containers/data are removed; the external model cache stays.
            subprocess.run(compose + ["down", "--volumes", "--timeout", "30"], env=env, check=True, capture_output=True)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        # Never print token-bearing responses or command arguments used inside the container.
        raise SystemExit("Compose smoke failed: " + (str(error) if isinstance(error, ValueError) else type(error).__name__)) from None
