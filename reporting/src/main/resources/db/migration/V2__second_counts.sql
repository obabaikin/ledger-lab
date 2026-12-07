-- The numbers of a second, kept apart per Kafka partition: each partition has one consumer, so consumers of different
-- partitions never wait for each other's row of the same second. Replace second_stats and second_rejections, which
-- are still read until they are dropped.
CREATE TABLE second_counts (
    second              timestamptz NOT NULL,
    topic               text        NOT NULL,
    kafka_partition     int         NOT NULL,
    accepted            bigint      NOT NULL,
    commands_seen       bigint      NOT NULL,
    posted              bigint      NOT NULL,
    rejected            bigint      NOT NULL,
    posted_amount_cents bigint      NOT NULL,
    PRIMARY KEY (second, topic, kafka_partition)
);

CREATE TABLE second_reject_counts (
    second          timestamptz NOT NULL,
    topic           text        NOT NULL,
    kafka_partition int         NOT NULL,
    reject_reason   text        NOT NULL,
    rejected        bigint      NOT NULL,
    PRIMARY KEY (second, topic, kafka_partition, reject_reason)
);
