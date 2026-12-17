"""Seed synthetic benchmark users (tb_user rows + Redis login-token hashes).

Usage: python3 seed_users.py [count] [csv_path]
All data is synthetic (1991xxxxxxx phone range); never run against production.
The token-hash shape mirrors LoginInterceptor exactly; route-A real login
equivalence was verified separately during the benchmark (see report).
"""
import os, sys
import benchlib as B

count = int(sys.argv[1]) if len(sys.argv) > 1 else 120000
csv_path = sys.argv[2] if len(sys.argv) > 2 else os.path.join(B.BENCH, "data", "users.csv")
os.makedirs(os.path.dirname(csv_path), exist_ok=True)
B.ensure_store_and_owner()
users = B.seed_users(count)
B.write_users_csv(users, csv_path)
print(f"seeded {len(users)} users -> {csv_path}")
