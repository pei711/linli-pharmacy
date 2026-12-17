"""Reset benchmark state between phases: truncate activity/order/outbox tables,
delete Redis seckill keys, delete Kafka topics + consumer group. App must be stopped."""
import subprocess, os
import benchlib as B

def reset():
    conn = B.db(); cur = conn.cursor()
    cur.execute("SET FOREIGN_KEY_CHECKS=0")
    for t in ["order_batch_reservation", "pharmacy_order", "seckill_request", "outbox_event",
              "dead_letter_event", "seckill_activity_batch", "seckill_activity",
              "stock_movement", "inventory_batch"]:
        cur.execute(f"TRUNCATE TABLE {t}")
    cur.execute("SET FOREIGN_KEY_CHECKS=1")
    conn.close()
    r = B.rds()
    keys = r.keys("pharmacy:seckill:*")
    if keys: r.delete(*keys)
    env = dict(os.environ, KAFKA_OPTS="-Djava.net.preferIPv4Stack=true")
    kafka_topics = os.environ.get("KAFKA_TOPICS_BIN", "kafka-topics.sh")
    kafka_bootstrap = os.environ.get("BENCH_KAFKA_BOOTSTRAP", "127.0.0.1:19092")
    for topic in ["pharmacy-seckill-requested", "pharmacy-seckill-requested.DLT",
                  "pharmacy-order-events", "pharmacy-order-events.DLT"]:
        subprocess.run([kafka_topics, "--bootstrap-server", kafka_bootstrap,
                        "--delete", "--topic", topic], env=env, capture_output=True)
    subprocess.run([os.environ.get("KAFKA_CONSUMER_GROUPS_BIN", "kafka-consumer-groups.sh"), "--bootstrap-server", kafka_bootstrap,
                    "--delete", "--group", "pharmacy-order-writer"], env=env, capture_output=True)
    print(f"reset done, redis keys deleted={len(keys)}")

if __name__ == "__main__":
    reset()
