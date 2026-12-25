"""End-to-end smoke example for the DAMS Python SDK.

Start local infrastructure and services first (see README at the repository root):

    docker compose up -d
    ./gradlew :gateway:bootRun   # plus the other services in separate shells

Then run:

    python sdk/python/example.py

Optional environment variables:
    DAMS_URL       gateway URL (default http://localhost:8080)
    DAMS_EMAIL     email for a fresh account (default demo+<timestamp>@example.com)
    DAMS_PASSWORD  password (default s3cret-pass-123)
"""

from __future__ import annotations

import os
import time

from dams_client import DamsApiError, DamsClient


def main() -> None:
    base_url = os.environ.get("DAMS_URL", "http://localhost:8080")
    email = os.environ.get("DAMS_EMAIL", f"demo+{int(time.time())}@example.com")
    password = os.environ.get("DAMS_PASSWORD", "s3cret-pass-123")

    client = DamsClient(base_url)

    try:
        auth = client.register(
            tenant_name=f"Demo Workspace {int(time.time())}",
            email=email,
            password=password,
            display_name="Demo User",
        )
    except DamsApiError as err:
        if err.status == 409 and err.error_code == "EMAIL_ALREADY_EXISTS":
            auth = client.login(email, password)
        else:
            raise

    print("Signed in:", auth["user"]["email"], "tenant:", auth["tenant"]["name"])

    me = client.me()
    print("Profile:", me["displayName"], "roles:", me["roles"])

    created = client.create_memory(
        "I live in Seattle and prefer tea over coffee. My favorite cafe is near Pike Place."
    )
    memory_id = created["memoryId"]
    print("Created memory:", memory_id)

    # A second memory for summarization / pruning demos.
    second = client.create_memory(
        "I am allergic to peanuts and usually order almond milk in my tea.",
        memory_type="EPISODIC",
    )

    print("Waiting for async embedding/indexing...")
    indexed = client.wait_until_indexed(memory_id, timeout=20.0)
    if indexed:
        print("Embedded with model:", indexed.get("embeddingModelVersion"),
              "dimension:", indexed.get("embeddingDimension"))
        # Retrieval needs the vector to be indexed in Weaviate/OpenSearch; allow a short
        # propagation window after the model version is stamped.
        time.sleep(1.5)

    try:
        retrieval = client.retrieve("Where do I live and what do I like to drink?")
        print("Retrieved", retrieval.get("count"), "memories")
        for hit in retrieval.get("memories", [])[:3]:
            print(f"  - [{hit['score']:.3f}] {hit['content'][:90]}")
    except DamsApiError as err:
        print("Retrieval unavailable:", err.message)

    try:
        answer = client.converse("What do you remember about my preferences?")
        print("\nAgent answer:\n", answer.get("response"))
    except DamsApiError as err:
        print("Agent unavailable:", err.message)

    print("\nCurrent embedding model:", client.current_embedding_model())
    print("Pruning status:", client.pruning_status())

    # Summarize the two memories into a persisted SEMANTIC memory (sources kept).
    try:
        summary = client.summarize_memories(
            [memory_id, second["memoryId"]], prune_sources=False)
        print("Summary memory:", summary)
        print("Waiting for summary embedding...")
        client.wait_until_indexed(summary["memoryId"], timeout=20.0)
    except DamsApiError as err:
        print("Summarize unavailable:", err.message)

    # Soft-delete the second memory through the pruning engine.
    try:
        print("Soft-delete:", client.soft_delete_memory(second["memoryId"]))
    except DamsApiError as err:
        print("Soft-delete unavailable:", err.message)

    print("\nMemory list:")
    for memory in client.list_memories(limit=10):
        print(f"  {memory['memoryId']}  {memory['memoryType']}  {memory['content'][:60]}")

    client.logout()
    print("\nLogged out.")


if __name__ == "__main__":
    main()
