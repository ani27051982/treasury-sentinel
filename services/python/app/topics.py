# Author: Animesh Kumar Dubey
"""Makes the Kafka topics that are missing. Runs once before the services start.

Three partitions let as many workers share the work. KAFKA_TOPIC_COPIES is 3 on a cluster of brokers.
"""

from __future__ import annotations

import os

from confluent_kafka.admin import AdminClient, NewTopic

from app.kafka import client_config

TOPICS = (
    "feed.payments",
    "feed.balances",
    "feed.market",
    "payments",
    "positions",
    "screenings",
    "cases",
    "recommendations",
    "dead-letter",
)
PARTITIONS = 3


def main() -> list[str]:
    admin = AdminClient(client_config())
    admin.poll(1)  # Lets the client fetch its cloud token, where one is needed.
    # Look first: where Terraform made the topics, this account may not make any.
    there = admin.list_topics(timeout=30).topics
    missing = [f"treasury.{name}" for name in TOPICS if f"treasury.{name}" not in there]
    copies = int(os.getenv("KAFKA_TOPIC_COPIES", "1"))
    if missing:
        for answer in admin.create_topics([NewTopic(name, PARTITIONS, copies) for name in missing]).values():
            answer.result(60)
    print(f"{len(missing)} topics made, {len(TOPICS) - len(missing)} were there")
    return missing


if __name__ == "__main__":
    main()
